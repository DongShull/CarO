package org.caro.receiver.projection

import org.caro.receiver.CaroApp
import org.caro.receiver.diagnostics.DiagnosticDecisionLog
import org.caro.receiver.input.MediaKeys
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.vehicleui.VehicleUiPlugins
import org.caro.receiver.projection.api.ProjectionBackend
import org.caro.receiver.projection.api.ProjectionBackendState
import org.caro.receiver.projection.api.ProjectionCoordinator
import org.caro.receiver.projection.api.ProjectionExtensionProvider
import org.caro.receiver.projection.api.ProjectionLogProfile
import org.caro.receiver.projection.api.ProjectionModeOption
import org.caro.receiver.projection.api.ProjectionProtocol
import org.caro.receiver.projection.api.ProjectionToggleOption
import org.caro.receiver.projection.api.ProjectionTransport
import org.caro.receiver.vehicle.VehicleUi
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
    private val _extensions = MutableStateFlow<List<ExtensionUiSnapshot>>(emptyList())
    private val extensionKeyTargets = LinkedHashMap<String, MediaKeys.Target>()
    @Volatile
    private var lastExtensionActive = false

    /** 全部已编入的扩展协议实时快照（供首页切换栏、扩展控制卡与设置页熔断开关订阅）。 */
    val extensions: StateFlow<List<ExtensionUiSnapshot>> = _extensions.asStateFlow()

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
            .firstOrNull { it.state.isActive }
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
        DiagnosticDecisionLog.decision("扩展协议激活决策：protocol=$protocolId，结果=$result")
        refreshSnapshots()
        return result
    }

    fun stopExtension(protocolId: String) {
        DiagnosticDecisionLog.decision("扩展协议停止请求：protocol=$protocolId")
        runCatching { coordinator.backend(protocolId)?.stop() }
            .onFailure { Log.w(TAG, "停止扩展协议 $protocolId 异常：${it.message}") }
        refreshSnapshots()
    }

    /** 停止全部活跃的扩展协议（例如华为 HiCar 接管或插线启动时确保扩展彻底让出）。 */
    fun stopAllExtensions() {
        for (protocol in coordinator.extensionProtocols()) {
            val ext = coordinator.backend(protocol.id) ?: continue
            if (ext.state.isActive) {
                Log.i(TAG, "华为 HiCar 活跃，自动停止扩展协议 ${protocol.id} 以让出车机资源")
                runCatching { ext.stop() }
                    .onFailure { Log.w(TAG, "停止扩展协议 ${protocol.id} 异常：${it.message}") }
            }
        }
        refreshSnapshots()
    }

    fun setExtensionEnabled(protocolId: String, enabled: Boolean) {
        val ext = coordinator.backend(protocolId) ?: return
        DiagnosticDecisionLog.decision("扩展协议开关变更：protocol=$protocolId，enabled=$enabled")
        runCatching { ext.setEnabled(enabled) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 开关异常：${it.message}") }
        refreshSnapshots()
    }

    fun selectExtensionMode(protocolId: String, modeId: String) {
        val ext = coordinator.backend(protocolId) ?: return
        DiagnosticDecisionLog.decision("扩展协议模式变更：protocol=$protocolId，mode=$modeId")
        runCatching { ext.selectMode(modeId) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 模式异常：${it.message}") }
        refreshSnapshots()
    }

    fun setExtensionFeatureToggle(protocolId: String, toggleId: String, enabled: Boolean) {
        DiagnosticDecisionLog.decision("扩展协议功能开关变更：protocol=$protocolId，toggle=$toggleId，enabled=$enabled")
        val plugin = VehicleUiPlugins.activePlugin()
        val handled = plugin != null && runCatching {
            plugin.handleExtensionToggle(protocolId, toggleId, enabled, VehicleUi.host(app))
        }.onFailure { Log.w(TAG, "车型扩展开关 $toggleId 处理异常：${it.message}") }.getOrDefault(false)
        if (!handled) {
            val ext = coordinator.backend(protocolId) ?: return
            runCatching { ext.setFeatureToggle(toggleId, enabled) }
                .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 功能开关 $toggleId 异常：${it.message}") }
        }
        refreshSnapshots()
    }

    /** 手动切换车型后立即刷新扩展设置页里由车型插件贡献的开关。 */
    fun refreshForVehicleChange() {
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
        val plugin = VehicleUiPlugins.activePlugin()
        val host by lazy { VehicleUi.host(app) }
        val list = coordinator.extensionProtocols().mapNotNull { proto ->
            val ext = coordinator.backend(proto.id) ?: return@mapNotNull null
            syncExtensionMediaKeys(proto, ext)
            val backendToggles = runCatching { ext.featureToggles() }.getOrDefault(emptyList())
            val vehicleToggles = plugin?.let { p ->
                runCatching { p.extensionToggles(proto.id, host) }.getOrDefault(emptyList())
            }.orEmpty()
            ExtensionUiSnapshot(
                protocol = proto,
                enabled = ext.enabled,
                credentialsReady = ext.credentialsReady,
                credentialsSummary = ext.credentialsSummary,
                selectedModeId = ext.selectedModeId,
                state = ext.state,
                modes = ext.availableModes(),
                toggles = backendToggles + vehicleToggles,
            )
        }
        _extensions.value = list
        val extActive = list.any { it.state.isActive }
        if (extActive != lastExtensionActive) {
            lastExtensionActive = extActive
            DiagnosticDecisionLog.stateIfChanged(
                "ext_active",
                "扩展协议活跃状态变更：active=$extActive（协议=${activeExtensionProtocol()?.displayName ?: "无"}）",
            )
            if (extActive) {
                ExtensionSessionService.start(app)
            } else {
                ExtensionSessionService.stop(app)
            }
            app.wirelessIfCreated?.onOtherProtocolChanged()
        }
    }

    /** 扩展协议（如 CarPlay）进入/离开投屏态时自动接入/退出进程级统一 [MediaKeys]，并联动车机高德避让与还原。 */
    private fun syncExtensionMediaKeys(proto: ProjectionProtocol, ext: ProjectionBackend) {
        val state = ext.state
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
            org.caro.receiver.vehicle.VehicleBridge.appYieldAuthenticated(app, proto.displayName)
        } else if (leftProjection) {
            org.caro.receiver.vehicle.VehicleBridge.appYieldEnded(app, proto.displayName) { app.hasAnyProjectionActive() }
        }
    }

    private fun discoverExtensions(app: CaroApp) {
        val loaded = mutableListOf<String>()
        val loader = ServiceLoader.load(ProjectionExtensionProvider::class.java, app.classLoader)
        val iterator = loader.iterator()
        while (true) {
            val hasNext = try {
                iterator.hasNext()
            } catch (e: Throwable) {
                Log.w(TAG, "枚举扩展协议列表异常，停止继续发现：${e.javaClass.simpleName}：${e.message}")
                break
            }
            if (!hasNext) break
            val provider = try {
                iterator.next()
            } catch (e: Throwable) {
                Log.w(TAG, "发现扩展协议失败，已跳过：${e.javaClass.simpleName}：${e.message}")
                continue
            }
            val protocol = provider.protocol
            if (protocol.builtIn || protocol.id == HiCarProjectionBackend.PROTOCOL.id) {
                Log.w(TAG, "忽略非法扩展协议注册（不能冒充内置协议）：${protocol.id}")
                continue
            }
            try {
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id})"
            } catch (e: Throwable) {
                Log.w(TAG, "加载扩展协议 ${protocol.id} 失败，已隔离跳过：${e.javaClass.simpleName}：${e.message}")
            }
        }
        val extSummary = if (loaded.isEmpty()) "无（纯净 HiCar 核心）" else loaded.joinToString("、")
        Log.i(TAG, "投屏协议已就绪：核心=${HiCarProjectionBackend.PROTOCOL.displayName}；扩展=$extSummary")
    }

    private companion object {
        const val TAG = "CarO-Projection"
    }
}
