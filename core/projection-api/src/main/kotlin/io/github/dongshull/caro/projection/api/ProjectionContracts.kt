package io.github.dongshull.caro.projection.api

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

    /**
     * 运行时熔断开关：关闭后阻止启动、立即断开现有扩展连接并在首页隐藏入口，
     * 保证扩展协议出问题时可一键熔断且零影响核心 HiCar。内置核心恒为 true。
     */
    val enabled: Boolean get() = true

    fun setEnabled(enabled: Boolean) {}

    /** 运行前置组件是否就绪。 */
    val credentialsReady: Boolean get() = true

    /** 凭据或前置条件的中文提示文案。 */
    val credentialsSummary: String? get() = null

    /** 可选连接模式列表（空列表表示不展示模式切换）。 */
    fun availableModes(): List<ProjectionModeOption> = emptyList()

    /** 当前选中的连接模式 id。 */
    val selectedModeId: String? get() = null

    fun selectMode(modeId: String) {}

    /**
     * 启动前需要宿主申请的安卓运行时权限列表（如蓝牙、定位、录音）。
     * 保持纯字符串声明，不让 `:core:projection-api` 依赖 Android SDK。
     */
    fun requiredPermissions(): List<String> = emptyList()

    /** 当前设置下会在投屏期间转发车机的位置。 */
    val forwardsVehicleLocation: Boolean get() = false

    /**
     * 启动前需要宿主弹窗确认的系统授权意图（例如有线模式 `VpnService.prepare(context)` 返回的 `Intent`）。
     * 返回 null 表示无需额外授权，可直接启动。
     */
    fun prepareConsentIntent(hostContext: Any): Any? = null

    /** 宿主投屏视图将输出 Surface（以 `Any?` 传递）交给扩展后端渲染；传 null 表示 Surface 已销毁。 */
    fun attachSurface(surface: Any?) {}

    /** 通知后端车机可用画面区域像素尺寸（供连接前协商最佳分辨率）。 */
    fun updateDisplaySize(widthPx: Int, heightPx: Int) {}

    /** 下发宿主通用画面、音频与按键设置（所有协议共用一套设置）。默认回退到 [updateDisplaySize]。 */
    fun updateSessionOptions(options: ProjectionSessionOptions) {
        updateDisplaySize(options.widthPx, options.heightPx)
    }

    /** 实时同步车机昼夜模式到正在进行的投屏会话（例如通知 CarPlay 切换深浅色地图与界面）。 */
    fun setNightMode(night: Boolean) {}

    /** 可选：协议专属的附加功能开关列表（例如 CarPlay 的比亚迪 HUD/仪表联动开关），宿主设置页按通用开关渲染。 */
    fun featureToggles(): List<ProjectionToggleOption> = emptyList()

    /** 切换 [featureToggles] 中声明的某个扩展开关。 */
    fun setFeatureToggle(toggleId: String, enabled: Boolean) {}

    /** 注册状态监听，注册后由后端按协议状态变更推送新快照。 */
    fun addStateListener(listener: (ProjectionBackendState) -> Unit)

    fun removeStateListener(listener: (ProjectionBackendState) -> Unit)

    /** 启动等待/连接流程。 */
    fun start()

    /** 停止当前等待或断开投屏，释放协议独占资源（Wi-Fi/蓝牙/USB/音频焦点）。 */
    fun stop()

    /**
     * 为另一协议让出后台待机资源（不记作用户主动停止，避免破坏对方退出后的自动回连）。
     * 默认实现直接调用 [stop]。
     */
    fun yieldToOtherProtocol() {
        stop()
    }

    /** 应用冷启动时调用，用于恢复上次异常退出残留的外部系统开关（如 Wi-Fi 扫描暂停租约）。 */
    fun recoverOnAppStart() {}

    /** 应用从最近任务被划掉前同步回调，供扩展协议紧急清理车机 HUD / 仪表导航卡片。 */
    fun onTaskRemoved() {}

    /** 车机屏幕旋转或窗口尺寸变化时通知正在运行或待机的协议后端。 */
    fun onDisplayConfigurationChanged(widthPx: Int, heightPx: Int) {
        updateDisplaySize(widthPx, heightPx)
    }

    /** 转发触摸、方向盘按键或文本输入到当前已连接的手机。 */
    fun sendInput(input: ProjectionInput)

    /**
     * 可选：将本协议底层英文日志解析为易读的中文说明（解析不了返回 null，宿主回退通用中文解析或保留英文原文）。
     * 为 CarPlay、后续 ICCOA CarLink 等扩展协议预留专属日志语义解析钩子，无需修改宿主诊断模块。
     */
    fun formatDiagnosticLine(tag: String, message: String): String? = null
}

/**
 * 可拔插扩展协议的发现入口（通过 `java.util.ServiceLoader` 自动发现）。
 *
 * 扩展模块只需在 `extensions/<名称>/src/main/resources/META-INF/services/
 * io.github.dongshull.caro.projection.api.ProjectionExtensionProvider` 中声明实现类即可被宿主自动加载；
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
