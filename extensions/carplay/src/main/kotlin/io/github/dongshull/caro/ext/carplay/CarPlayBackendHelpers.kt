package io.github.dongshull.caro.ext.carplay

import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import kotlin.math.roundToInt

/**
 * CarPlay 后端纯 JVM 辅助逻辑（分辨率协商、错误中文化、无线退避策略），便于直接编写 JVM 单元测试。
 */
internal object CarPlayBackendHelpers {
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
    const val MAX_AUTO_RETRIES = 5
    const val STABLE_SESSION_RESET_MS = 15_000L

    /**
     * 协商 CarPlay 视频画布分辨率：
     * - 横屏：宽 `800..2560`，高 `480..1600`；
     * - 竖屏（如比亚迪旋转屏 1080×1920）：宽 `480..1600`，高 `800..2560`，保持原生宽高比不截断；
     * - 宽高按 16 像素向下对齐以兼容全部车机 H.264/HEVC 硬解。
     */
    fun negotiatedSize(opts: ProjectionSessionOptions): Pair<Int, Int> {
        val w = opts.widthPx.coerceAtLeast(1)
        val h = opts.heightPx.coerceAtLeast(1)
        val portrait = h > w
        val clampedW: Int
        val clampedH: Int
        if (portrait) {
            clampedW = w.coerceIn(480, 1600)
            clampedH = h.coerceIn(800, 2560)
        } else {
            clampedW = w.coerceIn(800, 2560)
            clampedH = h.coerceIn(480, 1600)
        }
        return (clampedW and 0x7FFFFFF0) to (clampedH and 0x7FFFFFF0)
    }

    /** 根据协商分辨率与车机 DPI 计算物理毫米尺寸（横竖屏统一适用）。 */
    fun physicalMm(videoW: Int, videoH: Int, dpi: Int): Pair<Int, Int> {
        val safeDpi = dpi.coerceIn(100, 480)
        val widthMm = (videoW * 25.4 / safeDpi).roundToInt().coerceIn(60, 600)
        val heightMm = (videoH * 25.4 / safeDpi).roundToInt().coerceIn(60, 600)
        return widthMm to heightMm
    }

    /** 计算第 [attemptIndex]（从 0 开始）次无线自动重连的退避延迟；超出上限返回 null。 */
    fun retryDelayMillis(attemptIndex: Int): Long? {
        if (attemptIndex < 0 || attemptIndex >= MAX_AUTO_RETRIES) return null
        return RETRY_DELAYS_MS[attemptIndex.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
    }

    /** 将底层英文错误统一翻译为面向车主的中文提示，彻底消除 `"DiPlay"` 残留。 */
    fun localizeError(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "CarPlay 连接中断，请重试"
        val lower = text.lowercase()
        return when {
            "allow precise location" in lower || "location permission" in lower || "location" in lower && "denied" in lower ->
                "缺少精确定位权限，请在车机应用权限中允许 CarO 获取精确位置后重试"
            "nearby" in lower && "permission" in lower ->
                "缺少「附近的 Wi-Fi 设备」或蓝牙权限，请在车机应用权限中允许后重试"
            "bluetooth" in lower && ("disabled" in lower || "turned off" in lower || "not enabled" in lower) ->
                "车机蓝牙未打开，请先打开车机蓝牙"
            "iphone_not_chosen" in lower || "choose" in lower && "iphone" in lower || "multiple" in lower && "iphone" in lower ->
                "车机已配对多台 iPhone，请在「设置 → 多手机优先级」中添加并指定目标 iPhone"
            "no paired" in lower && "iphone" in lower || "pair your iphone" in lower ->
                "未发现已配对的 iPhone，请先在车机系统蓝牙中与 iPhone 完成配对"
            "wifi_p2p" in lower || "wi-fi direct" in lower || "p2p" in lower ->
                "车机 Wi-Fi 直连热点建立失败，可重试或在「设置 → 扩展协议」切换为「车机热点 5GHz」或「本地热点」"
            "local-only hotspot" in lower || "local_only_hotspot" in lower || "cannot read the ap channel" in lower ->
                "车机本地热点建立失败（部分老系统不支持读取信道），请在「设置 → 扩展协议」切换为「Wi-Fi 直连」或「车机热点 5GHz」"
            "car hotspot" in lower || "manual hotspot" in lower || "tethering" in lower ->
                "车机 5GHz 热点未就绪，请先在车机系统设置中打开 5GHz 个人热点，或切回「Wi-Fi 直连」模式"
            "existing wi-fi" in lower || "existing_wifi" in lower ->
                "未检测到车机当前连接的 Wi-Fi 网络，请确保车机与 iPhone 连在同一 5GHz Wi-Fi 下"
            "vpn" in lower ->
                "未获得有线 CarPlay 虚拟网卡授权，请在车机弹窗中点击「允许」"
            "usb" in lower && ("permission" in lower || "denied" in lower) ->
                "未获得 iPhone USB 访问授权，请重新插拔数据线并在弹窗中点击「允许」"
            "trust" in lower || "pair" in lower && "lock" in lower ->
                "请在 iPhone 上解锁屏幕并点击「信任此电脑」"
            "timeout" in lower || "timed out" in lower ->
                "等待 iPhone 响应超时，请确认手机蓝牙与 Wi-Fi 均已开启"
            "rfcomm" in lower || "bluetooth" in lower ->
                "与 iPhone 蓝牙控制通道连接失败，请确认 iPhone 已连上本车机蓝牙"
            else -> text
                .replace("DiPlay", "CarO", ignoreCase = true)
                .replace("xcertplay", "CarO", ignoreCase = true)
        }
    }

    /** 判断某条失败原因是否适合做自动退避重连（权限缺失或用户明确拒绝类不盲目死循环）。 */
    fun isRecoverableFailure(raw: String?): Boolean {
        val lower = raw?.lowercase().orEmpty()
        if (lower.isEmpty()) return true
        val fatalKeywords = listOf(
            "allow precise location",
            "permission",
            "iphone_not_chosen",
            "vpn",
            "bluetooth is off",
            "bluetooth disabled",
            "not enabled",
        )
        return fatalKeywords.none { it in lower }
    }
}
