package io.github.dongshull.caro.projection.api

/**
 * 多协议投屏协调器（纯 JVM，线程安全）：
 * 统一管理内置核心协议（华为 HiCar）与可选扩展协议的注册、移除及互斥切换，
 * 确保同一时刻至多只有一个协议独占车机屏幕、蓝牙、热点与音频焦点。
 */
class ProjectionCoordinator {

    /** 尝试激活某个协议的结果。 */
    sealed class ActivateResult {
        /** 已允许启动，且已通知其他处于空闲/等待中的协议让出。 */
        object Started : ActivateResult()

        /** 找不到对应协议（可能未被编译进包或已切割移除）。 */
        data class NotFound(val protocolId: String) : ActivateResult()

        /** 该扩展协议已在运行时熔断关闭。 */
        data class Disabled(val protocol: ProjectionProtocol) : ActivateResult()

        /** 另一个协议正在投屏中且未指定强制切换，拒绝打断当前画面。 */
        data class Busy(val activeProtocol: ProjectionProtocol) : ActivateResult()
    }

    private val lock = Any()
    // 后端方法可同步回调监听器，预留期间不持锁调用它们。
    private var transitioning: ProjectionProtocol? = null
    private val backends = LinkedHashMap<String, ProjectionBackend>()
    private val backendListeners = LinkedHashMap<String, (ProjectionBackendState) -> Unit>()
    private val hostListeners = LinkedHashSet<() -> Unit>()

    /**
     * 注册一个协议后端：
     * - 重复 id 抛 [IllegalArgumentException]；
     * - 正在切换/停止/注销中，或待注册后端已处于活动态且当前另有活动协议时抛 [IllegalStateException]，防止绕过互斥。
     */
    fun register(backend: ProjectionBackend) {
        val id = backend.protocol.id
        val stateListener: (ProjectionBackendState) -> Unit = {
            val registered = synchronized(lock) { backends[id] === backend }
            if (registered) notifyHostListeners()
        }
        synchronized(lock) {
            require(id !in backends) { "投屏协议已注册：$id" }
            val currentTransition = transitioning
            if (currentTransition != null) {
                throw IllegalStateException("投屏协议正在切换或停止（${currentTransition.id}），不能注册：$id")
            }
            transitioning = backend.protocol
        }
        try {
            try {
                backend.addStateListener(stateListener)
                synchronized(lock) {
                    if (backend.state.isActive) {
                        val active = backends.values.firstOrNull { it.state.isActive }
                        check(active == null) {
                            "已有活动中的投屏协议 ${active?.protocol?.id}，不能注册已活动的协议：$id"
                        }
                    }
                    backends[id] = backend
                    backendListeners[id] = stateListener
                }
            } catch (t: Throwable) {
                try {
                    backend.removeStateListener(stateListener)
                } catch (cleanup: Throwable) {
                    if (cleanup !== t) t.addSuppressed(cleanup)
                }
                throw t
            }
        } finally {
            synchronized(lock) { transitioning = null }
        }
        notifyHostListeners()
    }

    /** 注销并停止后端。切换进行中或后端仍在异步停止时返回 false，保留登记以便之后重试。 */
    fun unregister(protocolId: String): Boolean {
        val backend: ProjectionBackend
        val stateListener: ((ProjectionBackendState) -> Unit)?
        synchronized(lock) {
            if (transitioning != null) return false
            backend = backends[protocolId] ?: return false
            transitioning = backend.protocol
            stateListener = backendListeners[protocolId]
        }
        try {
            if (backend.state.isActive) {
                backend.stop()
                if (backend.state.isActive) return false
            }
            if (stateListener != null) backend.removeStateListener(stateListener)
            synchronized(lock) {
                backends.remove(protocolId)
                backendListeners.remove(protocolId)
            }
        } finally {
            synchronized(lock) { transitioning = null }
        }
        notifyHostListeners()
        return true
    }

    /** 按注册顺序返回全部可用协议（核心协议在前，扩展协议在后）。 */
    fun protocols(): List<ProjectionProtocol> = synchronized(lock) {
        backends.values.map { it.protocol }
    }

    /** 仅返回可选扩展协议（不含内置核心协议）。 */
    fun extensionProtocols(): List<ProjectionProtocol> = synchronized(lock) {
        backends.values.map { it.protocol }.filter { !it.builtIn }
    }

    /** 当前是否加载了任何扩展协议。 */
    val hasExtensions: Boolean get() = synchronized(lock) {
        backends.values.any { !it.protocol.builtIn }
    }

    fun backend(protocolId: String): ProjectionBackend? = synchronized(lock) {
        backends[protocolId]
    }

    /** 当前正在投屏的协议后端；没有协议在投屏时为 null。 */
    fun projectingBackend(): ProjectionBackend? = synchronized(lock) {
        backends.values.firstOrNull { it.state.isProjecting }
    }

    /** 当前处于活动状态（等待/连接/投屏中）的协议 id，优先返回正在投屏的协议。 */
    fun activeProtocolId(): String? = synchronized(lock) {
        backends.values.firstOrNull { it.state.isProjecting }?.protocol?.id
            ?: backends.values.firstOrNull { it.state.isActive }?.protocol?.id
    }

    /**
     * 激活指定协议，并协调其他协议互斥让出：
     * - 其他协议若正在连接或投屏且 [forceSwitch] 为 false，返回 [ActivateResult.Busy] 不打断；
     * - 其他协议处于等待/准备/连接中（或 [forceSwitch] 为 true），先调用其让出/停止方法，再在目标未活动时启动目标协议；
     * - 即使目标已活动，也会处理其他活动协议。后端需要异步让出时返回 Busy，可在状态变更后重试。
     */
    fun activate(protocolId: String, forceSwitch: Boolean = false): ActivateResult {
        val target: ProjectionBackend
        val toStop: List<ProjectionBackend>
        val needStart: Boolean
        synchronized(lock) {
            target = backends[protocolId] ?: return ActivateResult.NotFound(protocolId)
            if (!target.enabled) return ActivateResult.Disabled(target.protocol)
            transitioning?.let { return ActivateResult.Busy(it) }
            val others = backends.values.filter { it.protocol.id != protocolId && it.state.isActive }
            if (!forceSwitch) {
                // 另一协议正在连接或投屏时严禁自动打断，必须等待对方停止或用户显式强制切换。
                val busy = others.firstOrNull {
                    it.state.phase == ProjectionPhase.PROJECTING || it.state.phase == ProjectionPhase.CONNECTING
                }
                if (busy != null) return ActivateResult.Busy(busy.protocol)
            }
            needStart = !target.state.isActive
            if (!needStart && others.isEmpty()) return ActivateResult.Started
            toStop = others
            transitioning = target.protocol
        }
        try {
            for (other in toStop) {
                if (forceSwitch) other.stop() else other.yieldToOtherProtocol()
            }
            val remaining = synchronized(lock) {
                backends.values.firstOrNull { it !== target && it.state.isActive }
            }
            if (remaining != null) return ActivateResult.Busy(remaining.protocol)
            if (!target.enabled) return ActivateResult.Disabled(target.protocol)
            if (!target.state.isActive) target.start()
            return ActivateResult.Started
        } finally {
            synchronized(lock) { transitioning = null }
        }
    }

    /** 停止全部处于活动状态的协议。有切换、停止或注销操作在进行时返回 false，否则停止完成返回 true。 */
    fun stopAll(): Boolean {
        val active = synchronized(lock) {
            if (transitioning != null) return false
            val snapshot = backends.values.filter { it.state.isActive }
            transitioning = snapshot.firstOrNull()?.protocol ?: return true
            snapshot
        }
        var firstError: Throwable? = null
        try {
            for (backend in active) {
                try {
                    backend.stop()
                } catch (t: Throwable) {
                    if (firstError == null) firstError = t else firstError.addSuppressed(t)
                }
            }
        } finally {
            synchronized(lock) { transitioning = null }
        }
        if (firstError != null) throw firstError
        return true
    }

    fun addListener(listener: () -> Unit) {
        synchronized(lock) { hostListeners += listener }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(lock) { hostListeners -= listener }
    }

    private fun notifyHostListeners() {
        val snapshot = synchronized(lock) { hostListeners.toList() }
        for (listener in snapshot) listener()
    }
}
