package org.caro.receiver.protocolhost

import android.os.SystemClock
import org.caro.receiver.core.session.DesktopSession
import org.caro.receiver.core.session.DisplaySettings
import org.caro.receiver.core.session.MirrorMessage
import org.caro.receiver.projection.api.MirrorSize
import org.caro.receiver.core.session.MirrorWindow
import org.caro.receiver.core.session.SessionAction
import org.caro.receiver.core.session.SessionOutput
import org.caro.receiver.platform.media.VideoStats
import kotlinx.coroutines.flow.MutableStateFlow
import org.caro.receiver.platform.display.MirrorBoundsComputation
import org.caro.receiver.platform.display.MirrorFrameGeometry
import org.caro.receiver.platform.display.MirrorFrameInsets
import org.caro.receiver.platform.display.MirrorSurfaceBridge
import org.caro.receiver.platform.display.MirrorSurfaceSizing
import org.caro.receiver.vehicle.api.DefaultMirrorFrameSpec

data class MirrorPresentation(
    val attempt: Int,
    val display: MirrorSize,
    val fullscreen: Boolean,
    val canToggle: Boolean,
    val secure: Boolean,
    val needsResolution: Boolean,
    val targetSurface: MirrorSize = display,
)

/** 每次连接独立创建，在连接调度线程处理状态，发送时在协议线程再次检查插头。 */
class MirrorController(
    private val attempt: Int,
    private val desktop: DesktopSession?,
    display: DisplaySettings,
    private val trace: (String) -> Unit,
    private val presentation: MutableStateFlow<MirrorPresentation?>,
    private val schedule: (Long, Runnable) -> Unit = { _, _ -> },
    private val renderedNanos: () -> Long = { 0L },
    private val frameInsets: () -> MirrorFrameInsets = { MirrorFrameInsets() },
    private val boundsComputation: MirrorBoundsComputation = MirrorFrameGeometry.calcSmallWindowBounds(
        spec = DefaultMirrorFrameSpec,
        screenWidthPx = display.width,
        screenHeightPx = display.height,
        statusBarPx = 0,
        navBarPx = 0,
    ),
    private val applySurface: (MirrorSize?, String) -> Boolean = MirrorSurfaceBridge::applySync,
    private val enqueue: (String) -> Unit,
) {
    private val screen = MirrorSize(display.width, display.height)
    private val bounds = boundsComputation.bounds
    private val window by lazy {
        val insets = frameInsets()
        trace(
            "镜像窗口尺寸公式：${boundsComputation.summary} " +
                "insets=(L=${insets.leftPx},T=${insets.topPx},R=${insets.rightPx},B=${insets.bottomPx})",
        )
        MirrorWindow(screen, bounds, desktop?.resolution)
    }

    private var currentSurfaceSize: MirrorSize = screen
    private var decodedWidth: Int = 0
    private var decodedHeight: Int = 0
    private var lastStatsLogAtMs: Long = 0L
    private var localToggleAtMs: Long = 0L
    private var localToggleTargetFullscreen: Boolean? = null
    private var pendingResizeToken: Int = 0
    private var pendingResizeAtMs: Long = 0L
    private var pendingResizeBaselineNanos: Long = 0L
    private var pendingResizeFromSize: MirrorSize = screen
    private var pendingResizeToSize: MirrorSize = screen
    private var pendingResizeSource: String = ""

    fun show() {
        if (desktop?.mirrorActive != true || !ProtocolCapabilityRegistry.isPlugged(546)) return
        val targetSurface = MirrorSurfaceSizing.targetSurfaceSize(
            fullscreen = window.fullscreen,
            fullScreenCanvas = screen,
            smallWindowSize = window.display,
            insets = frameInsets(),
        )
        presentation.value = MirrorPresentation(
            attempt, window.display, window.fullscreen,
            if (window.fullscreen) window.allowExit else window.allowEnter,
            window.secure, window.waiting,
            targetSurface = targetSurface,
        )
    }

    fun clear() {
        pendingResizeToken++
        if (currentSurfaceSize != screen) {
            val prev = currentSurfaceSize
            currentSurfaceSize = screen
            applySurface(null, "mirror_clear")
            trace("546 Surface恢复：旧=$prev -> 新=$screen 触发=mirror_clear")
        }
        MirrorSurfaceBridge.clearDesired()
    }

    fun plugChanged(plugged: Boolean) {
        if (plugged) {
            show()
        } else {
            // 拔出时冻结已收到的安全蒙层，避免重新露出受保护内容。
            presentation.value = presentation.value?.takeIf { it.secure }
        }
    }

    fun receive(bytes: ByteArray) {
        val raw = bytes.toString(Charsets.UTF_8)
        trace("RECV 546 raw=$raw")
        if (!ProtocolCapabilityRegistry.isPlugged(546)) {
            trace("546 插头断开 translated=跳过解析 send=无 ack=无")
            return
        }
        val message = runCatching { MirrorMessage.parse(raw) }.getOrElse {
            trace("546 解析失败 ${it.message} send=无")
            return
        }
        val translated = "stateCode=${message.code} stateData=${message.data ?: "无数据"}"
        if (desktop?.mirrorActive != true) {
            trace("546 translated=$translated 非镜像桌面，仅记录 send=无 ack=无")
            return
        }
        val response = window.receive(message)
        // 记录本地先切全屏/小窗与手机 546 确认之间的时间差。
        val pendingLocal = localToggleTargetFullscreen
        if (pendingLocal != null && message.code in listOf(1, 2, 3, 6)) {
            val confirmedFull = message.code == 2
            if (confirmedFull == pendingLocal) {
                val delta = (SystemClock.elapsedRealtime() - localToggleAtMs).coerceAtLeast(0L)
                trace("546 本地切换与手机确认时间差=${delta}ms（本地目标全屏=$pendingLocal，手机确认 stateCode=${message.code}）")
                localToggleTargetFullscreen = null
            }
        }
        if (message.code == 11) {
            trace("546 安全蒙层通知 stateCode=11 show=${window.secure}（当前解码=${decodedWidth}x${decodedHeight}，延迟/冻结仅记日志）")
        }
        // 先同步 Surface 尺寸，再发 546 回包（照原厂先改 Surface 后回报文顺序）。
        if (message.code == 10) {
            syncSurfaceSize(
                fullscreen = true,
                smallWindowSize = screen,
                trigger = "stateCode=10(断开/退出小窗)",
            )
            presentation.value = null
        } else if (message.code in listOf(1, 2, 3, 6)) {
            syncSurfaceSize(
                fullscreen = window.fullscreen,
                smallWindowSize = window.display,
                trigger = "stateCode=${message.code}",
            )
            show()
        } else {
            show()
        }
        val decision = when {
            response != null -> "待发送 $response"
            window.waiting -> "等待手机原始分辨率，不使用视频尺寸代替"
            else -> "无回包"
        }
        val detail = "$translated screen=$screen bounds=$bounds phone=${window.resolution} src=${window.source} " +
            "displaySize=${window.display} surfaceSize=$currentSurfaceSize decoded=${decodedWidth}x${decodedHeight} " +
            "fullscreen=${window.fullscreen} secure=${window.secure}"
        trace("546 translated=$detail send=$decision ack=无独立确认")
        ProtocolCapabilityRegistry.update(
            546, ProtocolCapabilityRegistry.Availability.AVAILABLE, "收到小窗状态",
            missingSignal = if (window.waiting) "缺手机原始分辨率" else "已收到 546",
            stepRaw = raw, stepTranslated = detail, stepSend = decision, stepAck = "无独立确认",
        )
        if (response != null) {
            trace("546 发送顺序确认[2/2]：Surface 已先同步至 $currentSurfaceSize，现入队回包 $response")
            enqueue(response)
        }
    }

    fun userAction(id: Int, resolution: MirrorSize?) {
        if (id != attempt || desktop?.mirrorActive != true || !ProtocolCapabilityRegistry.isPlugged(546)) return
        val response = when {
            window.secure -> return
            resolution != null && window.waiting -> window.supplyResolution(resolution)
            resolution != null -> return
            window.fullscreen && window.allowExit -> {
                val size = window.source ?: screen
                window.receive(MirrorMessage.parse(MirrorMessage.reply(3, size)))
            }
            !window.fullscreen && window.allowEnter -> window.receive(MirrorMessage(2, null))
            else -> return
        }
        localToggleAtMs = SystemClock.elapsedRealtime()
        localToggleTargetFullscreen = window.fullscreen
        syncSurfaceSize(
            fullscreen = window.fullscreen,
            smallWindowSize = window.display,
            trigger = if (window.fullscreen) "localAction->stateCode=2(切全屏)" else "localAction->stateCode=3(切小窗)",
        )
        trace("546 本地操作 手填分辨率=$resolution screen=$screen bounds=$bounds displaySize=${window.display} surfaceSize=$currentSurfaceSize send=$response")
        show()
        if (response != null) {
            trace("546 发送顺序确认[2/2]：Surface 已先同步至 $currentSurfaceSize，现入队本地回包 $response")
            enqueue(response)
        }
    }

    /** 解码器实际输出尺寸变化回调（用于核验进小窗后手机是否真正降流）。 */
    fun onDecoderVideoSizeChanged(width: Int, height: Int) {
        if (desktop?.mirrorActive != true) return
        val prevW = decodedWidth
        val prevH = decodedHeight
        decodedWidth = width
        decodedHeight = height
        val resizeMs = if (pendingResizeAtMs > 0L) (SystemClock.elapsedRealtime() - pendingResizeAtMs).coerceAtLeast(0L) else -1L
        val downscaled = !window.fullscreen && (width < screen.width || height < screen.height)
        trace(
            "镜像解码器输出尺寸变更：旧=${prevW}x${prevH} -> 新=${width}x${height} " +
                "目标Surface=$currentSurfaceSize 小窗态=${!window.fullscreen} 疑似降流=$downscaled" +
                if (resizeMs >= 0L) " 距Surface变更=${resizeMs}ms" else "",
        )
    }

    /** 每秒解码统计回调：监测重配后首帧到达耗时，并按 5 秒周期输出当前解码尺寸。 */
    fun onDecoderStats(stats: VideoStats) {
        if (desktop?.mirrorActive != true) return
        val now = SystemClock.elapsedRealtime()
        val rendered = renderedNanos()
        if (pendingResizeAtMs > 0L && rendered > pendingResizeBaselineNanos) {
            val firstFrameMs = (now - pendingResizeAtMs).coerceAtLeast(0L)
            trace(
                "546 Surface重配后首帧到达：耗时=${firstFrameMs}ms 触发=$pendingResizeSource " +
                    "Surface=$currentSurfaceSize 实际解码=${decodedWidth}x${decodedHeight}",
            )
            pendingResizeAtMs = 0L
            pendingResizeToken++
        }
        if (lastStatsLogAtMs == 0L || now - lastStatsLogAtMs >= STATS_LOG_INTERVAL_MS) {
            lastStatsLogAtMs = now
            trace(
                "镜像解码尺寸统计(5s)：当前解码=${decodedWidth}x${decodedHeight} 目标Surface=$currentSurfaceSize " +
                    "小窗态=${!window.fullscreen} 窗口=${window.display} fps=${stats.inputFps}",
            )
        }
    }

    private fun syncSurfaceSize(fullscreen: Boolean, smallWindowSize: MirrorSize, trigger: String) {
        val next = MirrorSurfaceSizing.targetSurfaceSize(
            fullscreen = fullscreen,
            fullScreenCanvas = screen,
            smallWindowSize = smallWindowSize,
            insets = frameInsets(),
        )
        val prev = currentSurfaceSize
        if (next == prev) {
            trace("546 Surface同步[1/2]：尺寸未变化($next) 触发=$trigger 当前解码=${decodedWidth}x${decodedHeight}")
            return
        }
        currentSurfaceSize = next
        val fixedArg = if (fullscreen) null else next
        val applied = applySurface(fixedArg, trigger)
        val token = ++pendingResizeToken
        pendingResizeAtMs = SystemClock.elapsedRealtime()
        pendingResizeBaselineNanos = renderedNanos()
        pendingResizeFromSize = prev
        pendingResizeToSize = next
        pendingResizeSource = trigger
        trace(
            "546 Surface同步[1/2]：旧=$prev -> 新=$next 触发=$trigger " +
                "视图已挂载=$applied 当前解码=${decodedWidth}x${decodedHeight}",
        )
        schedule(
            RECONFIG_TIMEOUT_MS,
            Runnable {
                if (token != pendingResizeToken || pendingResizeAtMs == 0L) return@Runnable
                val currentRendered = renderedNanos()
                if (currentRendered > pendingResizeBaselineNanos) {
                    val elapsed = (SystemClock.elapsedRealtime() - pendingResizeAtMs).coerceAtLeast(0L)
                    trace(
                        "546 Surface重配后首帧到达(超时检查确认)：耗时=${elapsed}ms Surface=$currentSurfaceSize " +
                            "实际解码=${decodedWidth}x${decodedHeight}",
                    )
                    pendingResizeAtMs = 0L
                    return@Runnable
                }
                val fallback = pendingResizeFromSize
                trace(
                    "546 Surface重配超时(${RECONFIG_TIMEOUT_MS}ms未出新帧)：目标=$pendingResizeToSize 回退原尺寸=$fallback " +
                        "触发=$pendingResizeSource 当前解码=${decodedWidth}x${decodedHeight}",
                )
                pendingResizeAtMs = 0L
                currentSurfaceSize = fallback
                applySurface(if (fallback == screen) null else fallback, "reconfig_timeout_fallback")
            },
        )
    }

    companion object {
        const val RECONFIG_TIMEOUT_MS = 2_000L
        const val STATS_LOG_INTERVAL_MS = 5_000L
    }

    /** 只抽样由 DOWN 发起的批次，保留原写入回调。该时间不包含手机处理与视频回传。 */
    fun traceTouchBatch(outputs: List<SessionOutput>, downAt: Long, dispatchedAt: Long): List<SessionOutput> {
        val index = outputs.indexOfFirst { it is SessionAction.Write }
        val wait = dispatchedAt - downAt
        if (index < 0) {
            trace("镜像触摸 DOWN 协议排队=${wait}ms 未生成写入")
            return outputs
        }
        val write = outputs[index] as SessionAction.Write
        return outputs.toMutableList().apply {
            this[index] = SessionAction.Write(write.id, write.bytes) {
                val elapsed = SystemClock.elapsedRealtime() - downAt
                write.onWritten?.invoke()
                trace("镜像触摸 DOWN 协议排队=${wait}ms 到本地首包写完=${elapsed}ms")
            }
        }
    }

    fun send(raw: String, write: (Long, Int, ByteArray) -> List<SessionOutput>): List<SessionOutput> {
        if (!ProtocolCapabilityRegistry.isPlugged(546) || desktop?.mirrorActive != true) {
            trace("546 中断发送 raw=$raw")
            return emptyList()
        }
        val outputs = runCatching { write(1L, 546, raw.toByteArray()) }.getOrElse {
            trace("546 send=$raw 失败=${it.message}")
            return emptyList()
        }
        val generated = outputs.any { it is SessionAction.Write }
        trace("546 send=$raw 生成写入=$generated ack=无独立确认")
        return outputs.map { output ->
            if (output !is SessionAction.Write) output else SessionAction.Write(output.id, output.bytes) {
                output.onWritten?.invoke()
                trace("546 本地传输层已写入 send=$raw ack=无独立确认")
            }
        }
    }
}
