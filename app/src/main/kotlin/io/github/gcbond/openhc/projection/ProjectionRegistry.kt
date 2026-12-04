package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.host.ExtensionUiSnapshot
import io.github.gcbond.openhc.host.HiCarProtocolSpec
import io.github.gcbond.openhc.host.ProjectionHostBridge
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionBackend
import io.github.gcbond.openhc.projection.api.ProjectionCoordinator
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import io.github.gcbond.openhc.projection.api.ProjectionLogProfile
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ServiceLoader

/**
 * 进程级多协议投屏注册中心（纯动态模块化，零静态协议耦合）：
 * - 按需挂载已下载的 `hicar` 独立热更运行时后端；
 * - 按需挂载已下载的 `carplay` / 未来 `carlink` 等独立热更扩展协议；
 * - 任一协议未下载或初始化异常均隔离跳过，绝不影响其余协议与超轻主壳正常运行。
 */
internal class ProjectionRegistry(private val app: OpenHcApp) : ProjectionHostBridge {
    override val coordinator = ProjectionCoordinator()
    private val _extensions = MutableStateFlow<List<ExtensionUiSnapshot>>(emptyList())
    override val extensions: StateFlow<List<ExtensionUiSnapshot>> = _extensions.asStateFlow()

    init {
        discoverAllBackends()
        coordinator.addListener { refreshSnapshots() }
        refreshSnapshots()
    }

    override fun protocols(): List<ProjectionProtocol> = coordinator.protocols()

    override fun extensionProtocols(): List<ProjectionProtocol> = coordinator.extensionProtocols()

    override fun logProfiles(): List<ProjectionLogProfile> {
        val registered = coordinator.protocols().map { it.effectiveLogProfile() }
        return if (registered.any { it.channelId == HiCarProtocolSpec.PROTOCOL_ID }) {
            registered
        } else {
            listOf(HiCarProtocolSpec.LOG_PROFILE) + registered
        }
    }

    override fun translateProtocolLog(channelId: String, tag: String, message: String): String? {
        val backend = coordinator.backend(channelId) ?: return null
        return runCatching { backend.formatDiagnosticLine(tag, message) }.getOrNull()
    }

    override val hasExtensions: Boolean get() = coordinator.hasExtensions

    override fun backend(protocolId: String): ProjectionBackend? = coordinator.backend(protocolId)

    override fun activateExtension(protocolId: String): ProjectionCoordinator.ActivateResult {
        val result = coordinator.activate(protocolId, forceSwitch = false)
        refreshSnapshots()
        return result
    }

    override fun stopExtension(protocolId: String) {
        runCatching { coordinator.backend(protocolId)?.stop() }
            .onFailure { Log.w(TAG, "停止扩展协议 $protocolId 异常：${it.message}") }
        refreshSnapshots()
    }

    override fun stopAllExtensions() {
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

    override fun setExtensionEnabled(protocolId: String, enabled: Boolean) {
        val ext = coordinator.backend(protocolId) ?: return
        runCatching { ext.setEnabled(enabled) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 开关异常：${it.message}") }
        refreshSnapshots()
    }

    override fun selectExtensionMode(protocolId: String, modeId: String) {
        val ext = coordinator.backend(protocolId) ?: return
        runCatching { ext.selectMode(modeId) }
            .onFailure { Log.w(TAG, "切换扩展协议 $protocolId 模式异常：${it.message}") }
        refreshSnapshots()
    }

    override fun onHiCarChanged() {
        val hiCarBackend = coordinator.backend(HiCarProtocolSpec.PROTOCOL_ID)
        if (hiCarBackend != null && hiCarBackend.state.isActive) {
            stopAllExtensions()
        }
        refreshSnapshots()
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

    private fun discoverAllBackends() {
        val loaded = mutableListOf<String>()
        val registeredIds = HashSet<String>()

        runCatching { app.hotPatchManager.initializeAtStartup() }
            .onFailure { Log.w(TAG, "热更模块初始化异常：${it.message}") }

        // 1. 挂载独立热更的华为 HiCar 协议运行时后端（若用户已下载 hicar-v*.hcp）。
        app.hiCarRuntime?.let { hiCar ->
            runCatching {
                coordinator.register(hiCar.backend)
                registeredIds.add(hiCar.backend.protocol.id)
                loaded += "${hiCar.backend.protocol.displayName}(hicar,热更)"
            }.onFailure { e ->
                Log.w(TAG, "注册华为 HiCar 独立热更后端失败：${e.javaClass.simpleName}：${e.message}")
            }
        }

        // 2. 挂载独立热更的可选扩展协议（如 CarPlay / 未来的 ICCOA CarLink）。
        val hotProviders = runCatching { app.hotPatchManager.loadedExtensionProviders() }.getOrElse { emptyList() }
        for (provider in hotProviders) {
            val protocol = runCatching { provider.protocol }.getOrNull() ?: continue
            if (protocol.builtIn || protocol.id == HiCarProtocolSpec.PROTOCOL_ID) continue
            if (!registeredIds.add(protocol.id)) continue
            try {
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id},热更)"
            } catch (e: Throwable) {
                registeredIds.remove(protocol.id)
                Log.w(TAG, "热更扩展协议 ${protocol.id} 创建失败：${e.javaClass.simpleName}：${e.message}")
            }
        }

        // 3. 兼容可选静态编译进来的扩展协议（默认构建为空，仅当手动传 -Popenhc.extensions 时生效）。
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
            if (protocol.builtIn || protocol.id == HiCarProtocolSpec.PROTOCOL_ID) continue
            if (!registeredIds.add(protocol.id)) continue
            try {
                val backend = provider.createBackend(app)
                coordinator.register(backend)
                loaded += "${protocol.displayName}(${protocol.id})"
            } catch (e: Throwable) {
                registeredIds.remove(protocol.id)
                Log.w(TAG, "加载扩展协议 ${protocol.id} 失败，已隔离跳过：${e.javaClass.simpleName}：${e.message}")
            }
        }
        val summary = if (loaded.isEmpty()) "无（等待按需下载协议补丁包）" else loaded.joinToString("、")
        Log.i(TAG, "多协议投屏中心已就绪：已加载=$summary")
    }

    private companion object {
        const val TAG = "OpenHC-Projection"
    }
}
