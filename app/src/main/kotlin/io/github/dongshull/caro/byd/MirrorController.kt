package io.github.dongshull.caro.byd

import android.os.SystemClock
import io.github.dongshull.caro.core.session.DesktopSession
import io.github.dongshull.caro.core.session.DisplaySettings
import io.github.dongshull.caro.core.session.MirrorMessage
import io.github.dongshull.caro.core.session.MirrorSize
import io.github.dongshull.caro.core.session.MirrorWindow
import io.github.dongshull.caro.core.session.SessionAction
import io.github.dongshull.caro.core.session.SessionOutput
import kotlinx.coroutines.flow.MutableStateFlow

internal data class MirrorPresentation(
    val attempt: Int,
    val display: MirrorSize,
    val fullscreen: Boolean,
    val canToggle: Boolean,
    val secure: Boolean,
    val needsResolution: Boolean,
)

/** 每次连接独立创建，在连接调度线程处理状态，发送时在协议线程再次检查插头。 */
internal class MirrorController(
    private val attempt: Int,
    private val desktop: DesktopSession?,
    display: DisplaySettings,
    private val trace: (String) -> Unit,
    private val presentation: MutableStateFlow<MirrorPresentation?>,
    private val enqueue: (String) -> Unit,
) {
    private val screen = MirrorSize(display.width, display.height)
    // CarO 首页保留拖动栏和周边操作空间，不使用比亚迪车型资源中的固定边距。
    private val cap = (minOf(screen.width, screen.height) * 0.75).toInt().coerceAtLeast(1)
    private val bounds = MirrorSize(cap, cap)
    private val window by lazy { MirrorWindow(screen, bounds, desktop?.resolution) }

    fun show() {
        if (desktop?.mirrorActive != true || !HiCarCapabilityRegistry.isPlugged(546)) return
        presentation.value = MirrorPresentation(
            attempt, window.display, window.fullscreen,
            if (window.fullscreen) window.allowExit else window.allowEnter,
            window.secure, window.waiting,
        )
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
        if (!HiCarCapabilityRegistry.isPlugged(546)) {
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
        show()
        val decision = when {
            response != null -> "待发送 $response"
            window.waiting -> "等待手机原始分辨率，不使用视频尺寸代替"
            else -> "无回包"
        }
        val detail = "$translated screen=$screen cap=$cap phone=${window.resolution} src=${window.source} " +
            "displaySize=${window.display} fullscreen=${window.fullscreen} secure=${window.secure}"
        trace("546 translated=$detail send=$decision ack=无独立确认")
        HiCarCapabilityRegistry.update(
            546, HiCarCapabilityRegistry.Availability.AVAILABLE, "收到小窗状态",
            missingSignal = if (window.waiting) "缺手机原始分辨率" else "已收到 546",
            stepRaw = raw, stepTranslated = detail, stepSend = decision, stepAck = "无独立确认",
        )
        response?.let(enqueue)
    }

    fun userAction(id: Int, resolution: MirrorSize?) {
        if (id != attempt || desktop?.mirrorActive != true || !HiCarCapabilityRegistry.isPlugged(546)) return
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
        trace("546 本地操作 手填分辨率=$resolution screen=$screen cap=$cap displaySize=${window.display} send=$response")
        show()
        response?.let(enqueue)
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
        if (!HiCarCapabilityRegistry.isPlugged(546) || desktop?.mirrorActive != true) {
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
