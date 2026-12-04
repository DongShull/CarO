package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionBackendState
import io.github.gcbond.openhc.projection.api.ProjectionCoordinator
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import io.github.gcbond.openhc.projection.api.ProjectionLogProfile
import io.github.gcbond.openhc.projection.api.ProjectionModeOption
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import io.github.gcbond.openhc.projection.api.ProjectionTransport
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
internal class ProjectionRegistry(app: OpenHcApp) {
    private val hiCarBackend = HiCarProjectionBackend(app)
    val coordinator = ProjectionCoordinator()
    private val _extensions = MutableStateFlow<List<ExtensionUiSnapshot>>(emptyList())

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

    fun backend(protocolId: String): ProjectionBackend? = coordinator.backend(protocolId)

    fun activateExtension(protocolId: String): ProjectionCoordinator.ActivateResult {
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

    fun onHiCarChanged() {
        hiCarBackend.notifyChanged()
        if (hiCarBackend.state.isActive) {
            stopAllExtensions()
        }
    }

    private fun refreshSnapshots() {
        val list = coordinator.extensionProtocols().mapNotNull { proto ->
            val ext = coordinator.backend(proto.id) ?: return@mapNotNull null
            ExtensionUiSnapshot(
                protocol = proto,
                enabled = ext.enabled,
                credentialsReady = ext.credentialsReady,
                credentialsSummary = ext.credentialsSummary,
                selectedModeId = ext.selectedModeId,
                state = ext.state,
                modes = ext.availableModes(),
            )
        }
        _extensions.value = list
    }

    private fun discoverExtensions(app: OpenHcApp) {
        val loaded = mutableListOf<String>()
        val registeredIds = HashSet<String>()

        // 1. 优先挂载本地已通过看门狗校验的热更扩展补丁（若某热更模块异常则隔离跳过，自动回退到下方壳内置版）。
        runCatching { app.hotPatchManager.initializeAtStartup() }
            .onFailure { Log.w(TAG, "热更模块冷启动初始化异常（已自动回退内置兜底）：${it.message}") }
        val hotProviders = runCatching { app.hotPatchManager.loadedExtensionProviders() }.getOrElse { emptyList() }
        for (provider in hotProviders) {
            val protocol = runCatching { provider.protocol }.getOrNull() ?: continue
            if (protocol.id == HiCarProjectionBackend.PROTOCOL.id) {
                // 允许已通过 Ed25519 验签的 hicar 独立补丁包完成协议层预热并挂载校验，核心调度仍由主壳保底防变砖。
                runCatching { provider.createBackend(app) }
                    .onSuccess { backend ->
                        Log.i(TAG, "华为 HiCar 独立热更补丁已激活：${backend.state.statusDetail ?: protocol.summary}")
                    }
                    .onFailure { e ->
                        Log.w(TAG, "华为 HiCar 热更补丁初始化失败，已自动回退主壳内置兜底：${e.javaClass.simpleName}：${e.message}")
                    }
                continue
            }
            if (protocol.builtIn) {
                Log.w(TAG, "忽略非法热更扩展注册（不能冒充内置协议）：${protocol.id}")
                continue
            }
            if (!registeredIds.add(protocol.id)) continue
            try {
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id},热更)"
            } catch (e: Throwable) {
                registeredIds.remove(protocol.id)
                Log.w(TAG, "热更扩展协议 ${protocol.id} 创建失败，将回退壳内置版本：${e.javaClass.simpleName}：${e.message}")
            }
        }

        // 2. 兜底通过 ServiceLoader 发现主壳内置的可选扩展协议（已被热更接管的协议自动跳过旧版）。
        val loader = ServiceLoader.load(ProjectionExtensionProvider::class.java, app.classLoader)
        val iterator = loader.iterator()
        while (true) {
            val provider = try {
                if (!iterator.hasNext()) break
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
            if (!registeredIds.add(protocol.id)) {
                Log.i(TAG, "扩展协议 ${protocol.id} 已由热更补丁接管，跳过主壳内置旧版")
                continue
            }
            try {
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id})"
            } catch (e: Throwable) {
                registeredIds.remove(protocol.id)
                Log.w(TAG, "加载扩展协议 ${protocol.id} 失败，已隔离跳过：${e.javaClass.simpleName}：${e.message}")
            }
        }
        val extSummary = if (loaded.isEmpty()) "无（纯净 HiCar 核心）" else loaded.joinToString("、")
        Log.i(TAG, "投屏协议已就绪：核心=${HiCarProjectionBackend.PROTOCOL.displayName}；扩展=$extSummary")
    }

    private companion object {
        const val TAG = "OpenHC-Projection"
    }
}
