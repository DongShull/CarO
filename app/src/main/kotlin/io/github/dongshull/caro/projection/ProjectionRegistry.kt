package io.github.dongshull.caro.projection

import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionBackendState
import io.github.dongshull.caro.projection.api.ProjectionCoordinator
import io.github.dongshull.caro.projection.api.ProjectionExtensionProvider
import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionProtocol
import io.github.dongshull.caro.projection.api.ProjectionToggleOption
import io.github.dongshull.caro.projection.api.ProjectionTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ServiceLoader

/** 供 Compose 界面订阅的扩展协议只读快照（与具体扩展类型零耦合）。 */
internal data class ExtensionUiSnapshot(
    val protocol: ProjectionProtocol,
    val enabled: Boolean,
    val credentialsReady: Boolean,
    val credentialsSummary: String?,
    val selectedModeId: String?,
    val state: ProjectionBackendState,
    val modes: List<ProjectionModeOption> = emptyList(),
    val toggles: List<ProjectionToggleOption> = emptyList(),
) {
    val selectedMode: ProjectionModeOption?
        get() = modes.firstOrNull { it.id == selectedModeId } ?: modes.firstOrNull()

    val isWiredMode: Boolean
        get() = selectedMode?.transport == ProjectionTransport.WIRED ||
            (selectedMode == null && protocol.transports == setOf(ProjectionTransport.WIRED))
}

/**
 * 进程级投屏协议注册中心：
 * - 固定注册内置核心协议（华为 HiCar）；
 * - 通过 [ServiceLoader] 自动发现编入安装包的可选扩展协议（`extensions/<名称>`）；
 * - 任何单个扩展加载或运行异常都会隔离记日志，绝不影响核心 HiCar 正常启动与投屏。
 */
internal class ProjectionRegistry(private val app: CaroApp) {
    private val hiCarBackend = HiCarProjectionBackend(app)
    val coordinator = ProjectionCoordinator()
    private val snapshotRefresher = ExtensionSnapshotRefresher()
    private val extensionKeyTargets = LinkedHashMap<String, MediaKeys.Target>()

    /** 全部已编入的扩展协议实时快照（供首页切换栏、扩展控制卡与设置页熔断开关订阅）。 */
    val extensions: StateFlow<List<ExtensionUiSnapshot>> = snapshotRefresher.extensions

    init {
        coordinator.register(hiCarBackend)
        discoverExtensions(app)
        coordinator.addListener { refreshSnapshots() }
        refreshSnapshots()
    }

    fun protocols(): List<ProjectionProtocol> = coordinator.protocols()

    fun extensionProtocols(): List<ProjectionProtocol> = coordinator.extensionProtocols()

    /** 返回全部已注册协议（内置 HiCar + 已编入扩展如 CarPlay / 未来的 CarLink）的日志通道配置。 */
    fun logProfiles(): List<ProjectionLogProfile> =
        coordinator.protocols().map { it.effectiveLogProfile() }

    /** 尝试让归属该日志的协议后端做专属中文语义解析；未命中返回 null。 */
    fun translateProtocolLog(channelId: String, tag: String, message: String): String? {
        val backend = coordinator.backend(channelId) ?: return null
        return runCatching { backend.formatDiagnosticLine(tag, message) }.getOrNull()
    }

    val hasExtensions: Boolean get() = coordinator.hasExtensions

    /** 当前正在工作（准备/等待/连接/投屏/收尾）的扩展协议；没有时为 null。 */
    fun activeExtensionProtocol(): ProjectionProtocol? =
        coordinator.extensionProtocols()
            .mapNotNull { coordinator.backend(it.id) }
            .firstOrNull { ext -> runCatching { ext.state.isActive }.getOrDefault(false) }
            ?.protocol

    /** 是否有任意扩展协议（如 CarPlay）正在工作。 */
    fun hasActiveExtension(): Boolean = activeExtensionProtocol() != null

    /** 内置华为 HiCar 是否正在工作（有线活跃，或无线处于非纯后台自动回连待机的连接/扫码/投屏中）。 */
    fun hasActiveHiCar(): Boolean {
        val wiredActive = app.connectionIfCreated?.state?.value?.active == true
        val wirelessState = app.wirelessIfCreated?.state?.value
        val wirelessActive = wirelessState != null && wirelessState.active && !wirelessState.waitingForReconnect
        return wiredActive || wirelessActive
    }

    fun backend(protocolId: String): ProjectionBackend? = coordinator.backend(protocolId)

    fun activateExtension(protocolId: String): ProjectionCoordinator.ActivateResult {
        // 双向互斥闭环：只要 HiCar 正在连接/扫码/投屏中，严禁启动 CarPlay 等扩展协议踢掉 HiCar。
        if (hasActiveHiCar()) {
            Log.i(TAG, "华为 HiCar 正在运行，拒绝启动扩展协议 $protocolId")
            return ProjectionCoordinator.ActivateResult.Busy(hiCarBackend.protocol)
        }
        val result = coordinator.activate(protocolId, forceSwitch = false)
        refreshSnapshots()
        return result
    }

    fun stopExtension(protocolId: String) {
        runCatching { coordinator.backend(protocolId)?.stop() }
            .onFailure { Log.w(TAG, "停止扩展协议 $protocolId 异常：${it.message}") }
        refreshSnapshots()
    }

    /** 停止全部活跃的扩展协议（例如华为 HiCar 接管或插线启动时确保扩展彻底让出）。 */
    fun stopAllExtensions() {
        for (protocol in coordinator.extensionProtocols()) {
            val ext = coordinator.backend(protocol.id) ?: continue
            val isActive = runCatching { ext.state.isActive }.onFailure {
                Log.w(TAG, "读取扩展协议 ${protocol.id} 状态异常：${it.message}")
            }.getOrDefault(false)
            if (isActive) {
                Log.i(TAG, "华为 HiCar 活跃，自动停止扩展协议 ${protocol.id} 以让出车机资源")
                runCatching { ext.stop() }
                    .onFailure { Log.w(TAG, "停止扩展协议 ${protocol.id} 异常：${it.message}") }
            }
        }
        refreshSnapshots()
    }

    fun setExtensionEnabled(protocolId: String, enabled: Boolean) {
        val ext = coordinator.backend(protocolId) ?: return
        runCatching { ext.setEnabled(enabled) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 开关异常：${it.message}") }
        refreshSnapshots()
    }

    fun selectExtensionMode(protocolId: String, modeId: String) {
        val ext = coordinator.backend(protocolId) ?: return
        runCatching { ext.selectMode(modeId) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 模式异常：${it.message}") }
        refreshSnapshots()
    }

    fun setExtensionFeatureToggle(protocolId: String, toggleId: String, enabled: Boolean) {
        val ext = coordinator.backend(protocolId) ?: return
        runCatching { ext.setFeatureToggle(toggleId, enabled) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 功能开关 $toggleId 异常：${it.message}") }
        refreshSnapshots()
    }

    /** 将车机当前昼夜状态实时同步到全部已注册协议（内置 HiCar + CarPlay 等扩展协议）。 */
    fun setNightMode(night: Boolean) {
        for (protocol in coordinator.protocols()) {
            val backend = coordinator.backend(protocol.id) ?: continue
            runCatching { backend.setNightMode(night) }
                .onFailure { Log.w(TAG, "同步昼夜模式到协议 ${protocol.id} 异常：${it.message}") }
        }
    }

    /** 应用冷启动时通知所有已发现的扩展协议恢复上次异常退出遗留的系统开关（如 Wi-Fi 扫描暂停租约）。 */
    fun recoverExtensionsOnStartup() {
        for (protocol in coordinator.extensionProtocols()) {
            val ext = coordinator.backend(protocol.id) ?: continue
            runCatching { ext.recoverOnAppStart() }
                .onFailure { Log.w(TAG, "扩展协议 ${protocol.id} 启动恢复异常：${it.message}") }
        }
    }

    /** 应用从最近任务被划掉前同步回调所有扩展协议，第一时间清理车机 HUD / 仪表导航卡片。 */
    fun onTaskRemoved() {
        for (protocol in coordinator.extensionProtocols()) {
            val ext = coordinator.backend(protocol.id) ?: continue
            runCatching { ext.onTaskRemoved() }
                .onFailure { Log.w(TAG, "扩展协议 ${protocol.id} 任务划掉清理异常：${it.message}") }
        }
    }

    /** 车机屏幕旋转或窗口尺寸变化时通知所有已注册扩展协议。 */
    fun onDisplayConfigurationChanged(widthPx: Int, heightPx: Int) {
        for (protocol in coordinator.extensionProtocols()) {
            val ext = coordinator.backend(protocol.id) ?: continue
            runCatching { ext.onDisplayConfigurationChanged(widthPx, heightPx) }
                .onFailure { Log.w(TAG, "通知扩展协议 ${protocol.id} 屏幕尺寸变化异常：${it.message}") }
        }
    }

    fun onHiCarChanged() {
        hiCarBackend.notifyChanged()
    }

    private fun refreshSnapshots() {
        snapshotRefresher.refresh(
            coordinator = coordinator,
            onSyncExtension = { proto, ext, state -> syncExtensionMediaKeys(proto, ext, state) },
            onSnapshotUpdated = { io.github.dongshull.caro.widget.CaroWidgetUpdater.updateAll(app) },
            onActiveChanged = { extActive ->
                if (extActive) {
                    ExtensionSessionService.start(app)
                } else {
                    ExtensionSessionService.stop(app)
                }
                app.wirelessIfCreated?.onOtherProtocolChanged()
            },
            onExtensionError = { proto, err ->
                Log.w(TAG, "刷新扩展协议 ${proto.id} 快照异常，已隔离跳过：${err.javaClass.simpleName}：${err.message}")
            },
        )
    }

    /** 扩展协议（如 CarPlay）进入/离开投屏态时自动接入/退出进程级统一 [MediaKeys]，并联动车机高德避让与还原。 */
    private fun syncExtensionMediaKeys(
        proto: ProjectionProtocol,
        ext: ProjectionBackend,
        state: ProjectionBackendState,
    ) {
        var enteredProjection = false
        var leftProjection = false
        synchronized(extensionKeyTargets) {
            val current = extensionKeyTargets[proto.id]
            if (state.isProjecting) {
                val target = current ?: MediaKeys.Target.forProjection(proto.displayName) { key ->
                    ext.sendInput(key)
                }.also {
                    extensionKeyTargets[proto.id] = it
                    MediaKeys.ready(app, it)
                    enteredProjection = true
                }
                MediaKeys.mediaFocus(target, state.mediaAudioActive)
            } else if (current != null) {
                extensionKeyTargets.remove(proto.id)
                MediaKeys.gone(current)
                leftProjection = true
            }
        }
        if (enteredProjection) {
            app.bydAppYield.onProjectionAuthenticated(proto.displayName)
            app.localAdbManager.onProjectionAuthenticated(proto.displayName)
        } else if (leftProjection && (app.bydAppYieldIfCreated != null || io.github.dongshull.caro.byd.BydAppYieldController.hasPendingRestore(app))) {
            app.bydAppYield.onProjectionEnded(proto.displayName) { app.hasAnyProjectionActive() }
        }
    }

    private fun discoverExtensions(app: CaroApp) {
        val loaded = mutableListOf<String>()
        val loader = ServiceLoader.load(ProjectionExtensionProvider::class.java, app.classLoader)
        loadExtensionProviders(
            iterator = loader.iterator(),
            builtInProtocolId = HiCarProjectionBackend.PROTOCOL.id,
            registerProvider = { provider, protocol ->
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id})"
            },
            onEnumerationError = { e ->
                Log.w(TAG, "枚举扩展协议列表异常，停止继续发现：${e.javaClass.simpleName}：${e.message}")
            },
            onProviderError = { e ->
                Log.w(TAG, "发现扩展协议失败，已跳过：${e.javaClass.simpleName}：${e.message}")
            },
            onBuiltInIgnored = { protocol ->
                Log.w(TAG, "忽略非法扩展协议注册（不能冒充内置协议）：${protocol.id}")
            },
            onLoadError = { protocolId, e ->
                val label = protocolId ?: "未知"
                Log.w(TAG, "加载扩展协议 $label 失败，已隔离跳过：${e.javaClass.simpleName}：${e.message}")
            },
        )
        val extSummary = if (loaded.isEmpty()) "无（纯净 HiCar 核心）" else loaded.joinToString("、")
        Log.i(TAG, "投屏协议已就绪：核心=${HiCarProjectionBackend.PROTOCOL.displayName}；扩展=$extSummary")
    }

    private companion object {
        const val TAG = "CarO-Projection"
    }
}

/**
 * 线程安全且异常隔离的扩展快照刷新器：
 * - 用专用锁串行化多线程并发刷新，保证 `_extensions` 快照不被旧值覆盖、`lastExtensionActive` 前台服务启停不竞态；
 * - 每个扩展的属性读取与状态同步均包在 `runCatching` 中，单个坏扩展抛异常只跳过该扩展，不影响核心与其他扩展。
 */
internal class ExtensionSnapshotRefresher {
    private val refreshLock = Any()
    private val _extensions = MutableStateFlow<List<ExtensionUiSnapshot>>(emptyList())
    private var lastExtensionActive = false

    val extensions: StateFlow<List<ExtensionUiSnapshot>> = _extensions.asStateFlow()

    fun refresh(
        coordinator: ProjectionCoordinator,
        onSyncExtension: (ProjectionProtocol, ProjectionBackend, ProjectionBackendState) -> Unit = { _, _, _ -> },
        onSnapshotUpdated: () -> Unit = {},
        onActiveChanged: (Boolean) -> Unit = {},
        onExtensionError: (ProjectionProtocol, Throwable) -> Unit = { _, _ -> },
    ) {
        synchronized(refreshLock) {
            val list = coordinator.extensionProtocols().mapNotNull { proto ->
                val ext = coordinator.backend(proto.id) ?: return@mapNotNull null
                runCatching {
                    val state = ext.state
                    onSyncExtension(proto, ext, state)
                    ExtensionUiSnapshot(
                        protocol = proto,
                        enabled = ext.enabled,
                        credentialsReady = ext.credentialsReady,
                        credentialsSummary = ext.credentialsSummary,
                        selectedModeId = ext.selectedModeId,
                        state = state,
                        modes = ext.availableModes(),
                        toggles = runCatching { ext.featureToggles() }.getOrDefault(emptyList()),
                    )
                }.onFailure { err ->
                    onExtensionError(proto, err)
                }.getOrNull()
            }
            _extensions.value = list
            runCatching { onSnapshotUpdated() }
            val extActive = list.any { it.state.isActive }
            if (extActive != lastExtensionActive) {
                lastExtensionActive = extActive
                runCatching { onActiveChanged(extActive) }
            }
        }
    }
}

/**
 * 隔离加载通过 [ServiceLoader] 发现的扩展提供者：包括 `hasNext()`、`next()`、`provider.protocol` 与 `createBackend()`
 * 任一环节抛异常都只跳过故障扩展，绝不打崩启动线程。
 */
internal fun loadExtensionProviders(
    iterator: Iterator<ProjectionExtensionProvider>,
    builtInProtocolId: String,
    registerProvider: (ProjectionExtensionProvider, ProjectionProtocol) -> Unit,
    onEnumerationError: (Throwable) -> Unit = {},
    onProviderError: (Throwable) -> Unit = {},
    onBuiltInIgnored: (ProjectionProtocol) -> Unit = {},
    onLoadError: (protocolId: String?, Throwable) -> Unit = { _, _ -> },
) {
    while (true) {
        val hasNext = try {
            iterator.hasNext()
        } catch (e: Throwable) {
            onEnumerationError(e)
            break
        }
        if (!hasNext) break
        val provider = try {
            iterator.next()
        } catch (e: Throwable) {
            onProviderError(e)
            continue
        }
        var protocolId: String? = null
        try {
            val protocol = provider.protocol
            protocolId = protocol.id
            if (protocol.builtIn || protocol.id == builtInProtocolId) {
                onBuiltInIgnored(protocol)
                continue
            }
            registerProvider(provider, protocol)
        } catch (e: Throwable) {
            onLoadError(protocolId, e)
        }
    }
}
