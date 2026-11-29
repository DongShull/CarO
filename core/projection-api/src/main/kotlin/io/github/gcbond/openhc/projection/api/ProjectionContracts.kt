package io.github.gcbond.openhc.projection.api

/**
 * 与协议无关的视频码流接收口（Annex-B H.264 访问单元）。
 *
 * `platform` 层的 `VideoDecoder` 实现本接口，使任意扩展协议模块都可以直接复用车机硬解、
 * 后台防黑屏帧缓存、VSYNC 上屏节拍与 MTK/展锐/瑞芯微低延迟策略，而无需依赖华为 HiSight 模块。
 */
fun interface ProjectionVideoSink {
    fun queueVideoUnit(
        data: ByteArray,
        offset: Int,
        length: Int,
        streamPtsUs: Long,
        afterGap: Boolean,
    ): Boolean
}

/**
 * 单个投屏协议后端对宿主暴露的统一契约（核心 HiCar 与所有可选扩展协议均实现本接口）。
 */
interface ProjectionBackend {
    val protocol: ProjectionProtocol

    /** 当前最新状态快照（任意线程可读）。 */
    val state: ProjectionBackendState

    /** 注册状态监听，注册后由后端按协议状态变更推送新快照。 */
    fun addStateListener(listener: (ProjectionBackendState) -> Unit)

    fun removeStateListener(listener: (ProjectionBackendState) -> Unit)

    /** 启动等待/连接流程。 */
    fun start()

    /** 停止当前等待或断开投屏，释放协议独占资源（Wi-Fi/蓝牙/USB/音频焦点）。 */
    fun stop()

    /** 转发触摸、方向盘按键或文本输入到当前已连接的手机。 */
    fun sendInput(input: ProjectionInput)
}

/**
 * 可拔插扩展协议的发现入口（通过 `java.util.ServiceLoader` 自动发现）。
 *
 * 扩展模块只需在 `extensions/<名称>/src/main/resources/META-INF/services/
 * io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider` 中声明实现类即可被宿主自动加载；
 * 关闭构建参数或删除扩展目录后，宿主代码无需任何修改即可彻底切割。
 */
interface ProjectionExtensionProvider {
    val protocol: ProjectionProtocol

    /**
     * 创建协议后端实例。[hostContext] 为宿主传入的安卓 `Application` 上下文（以 `Any` 传递，
     * 保持 `:core:projection-api` 100% 纯 JVM 无安卓依赖）。
     */
    fun createBackend(hostContext: Any): ProjectionBackend
}
