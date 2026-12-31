package org.caro.receiver.projection.api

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

    /**
     * 串行化整个「互斥检查 → 让位 → 启动」流程：两个协议并发激活时，后到者必须在先到者 start() 返回
     * 之后才做检查和让位，否则可能出现「互相都以为对方空闲、双双 start」的竞态（忙检查读的是异步上报的
     * 状态快照，start() 返回时新状态还没推送）。
     */
    private val activationLock = Any()

    /** 已下达 start() 但后端状态还没离开 IDLE 上报的协议。占用期间其他协议激活时会先把它让位停掉。 */
    private val starting = HashSet<String>()

    private val backends = LinkedHashMap<String, ProjectionBackend>()
    private val backendListeners = LinkedHashMap<String, (ProjectionBackendState) -> Unit>()
    private val hostListeners = LinkedHashSet<() -> Unit>()

    /** 注册一个协议后端；重复 id 抛异常。 */
    fun register(backend: ProjectionBackend) {
        val id = backend.protocol.id
        val stateListener: (ProjectionBackendState) -> Unit = { _ ->
            synchronized(lock) { starting.remove(id) }
            notifyHostListeners()
        }
        synchronized(lock) {
            require(id !in backends) { "投屏协议已注册：$id" }
            backends[id] = backend
            backendListeners[id] = stateListener
        }
        backend.addStateListener(stateListener)
        notifyHostListeners()
    }

    /** 注销并停止某个协议后端（用于运行时卸载或测试切割）。返回是否确实移除了该协议。 */
    fun unregister(protocolId: String): Boolean {
        val removed: ProjectionBackend
        val stateListener: ((ProjectionBackendState) -> Unit)?
        synchronized(lock) {
            removed = backends.remove(protocolId) ?: return false
            stateListener = backendListeners.remove(protocolId)
            starting.remove(protocolId)
        }
        if (stateListener != null) removed.removeStateListener(stateListener)
        if (removed.state.isActive) removed.stop()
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
     * - 其他协议若正在投屏且 [forceSwitch] 为 false，返回 [ActivateResult.Busy] 不打断；
     * - 其他协议处于等待/准备/连接中（或 [forceSwitch] 为 true），先调用其 `stop()` 让出资源，再启动目标协议。
     */
    fun activate(protocolId: String, forceSwitch: Boolean = false): ActivateResult {
        val target: ProjectionBackend
        val toStop: List<ProjectionBackend>
        // 整个检查→让位→启动串行化（activationLock）：保证先到者的 start() 返回之后，后到者才检查并让位。
        synchronized(activationLock) {
            synchronized(lock) {
                target = backends[protocolId] ?: return ActivateResult.NotFound(protocolId)
                if (!target.enabled) return ActivateResult.Disabled(target.protocol)
                starting.remove(protocolId)
                // 除了状态上已活跃的协议，「start 已下达、状态还没上报」的占位协议也算其他协议：
                // 它们的状态快照仍是 IDLE，漏掉会退回双双启动的竞态。占位语义上等同「等待中」，让位不打断。
                val others = backends.values.filter {
                    it.protocol.id != protocolId && (it.state.isActive || starting.contains(it.protocol.id))
                }
                if (!forceSwitch) {
                    // 另一协议正在连接或投屏时严禁自动打断，必须等待对方停止或用户显式强制切换。
                    val busy = others.firstOrNull {
                        it.state.phase == ProjectionPhase.PROJECTING || it.state.phase == ProjectionPhase.CONNECTING
                    }
                    if (busy != null) return ActivateResult.Busy(busy.protocol)
                }
                toStop = others
                starting.add(protocolId)
            }
            for (other in toStop) {
                if (forceSwitch) other.stop() else other.yieldToOtherProtocol()
            }
            try {
                target.start()
            } catch (t: Throwable) {
                synchronized(lock) { starting.remove(protocolId) }
                throw t
            }
        }
        return ActivateResult.Started
    }

    /** 停止全部处于活动状态的协议。 */
    fun stopAll() {
        val active = synchronized(lock) { backends.values.filter { it.state.isActive } }
        for (backend in active) backend.stop()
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
