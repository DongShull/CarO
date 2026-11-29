package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionCoordinator
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import io.github.gcbond.openhc.projection.api.ProjectionProtocol
import java.util.ServiceLoader

/**
 * 进程级投屏协议注册中心：
 * - 固定注册内置核心协议（华为 HiCar）；
 * - 通过 [ServiceLoader] 自动发现编入安装包的可选扩展协议（`extensions/<名称>`）；
 * - 任何单个扩展加载失败都会隔离记日志，绝不影响核心 HiCar 正常启动与投屏。
 */
internal class ProjectionRegistry(app: OpenHcApp) {
    private val hiCarBackend = HiCarProjectionBackend(app)
    val coordinator = ProjectionCoordinator()

    init {
        coordinator.register(hiCarBackend)
        discoverExtensions(app)
    }

    fun protocols(): List<ProjectionProtocol> = coordinator.protocols()

    fun extensionProtocols(): List<ProjectionProtocol> = coordinator.extensionProtocols()

    val hasExtensions: Boolean get() = coordinator.hasExtensions

    fun onHiCarChanged() {
        hiCarBackend.notifyChanged()
    }

    private fun discoverExtensions(app: OpenHcApp) {
        val loaded = mutableListOf<String>()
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
        const val TAG = "OpenHC-Projection"
    }
}
