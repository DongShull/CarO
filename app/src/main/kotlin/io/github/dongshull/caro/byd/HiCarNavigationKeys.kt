package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.session.SessionEvent
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.platform.log.Log

/** 每个 Attempt 独占，按键、手机事件与超时判定都在同一个协议线程执行。 */
internal class HiCarNavigationKeys(
    private val source: String,
    private val input: (HiSightInput) -> List<SessionOutput>,
    private val virtual: (Int, () -> Unit) -> List<SessionOutput>?,
    private val schedule: (Long, () -> List<SessionOutput>) -> Unit,
) {
    private val responses = NavigationResponses()
    private var sequence = 0L

    fun press(keyCode: Int): List<SessionOutput> {
        val action = HiCarMediaChannelHelper.mapKeyCodeTo550Action(keyCode) ?: return emptyList()
        val label = "$source 导航键#${++sequence} keyCode=$keyCode action=$action ${HiCarMediaChannelHelper.virtualKeyActionLabel(action)}"
        val ticket = responses.begin(label)
        // 原厂非虚拟键分支使用 Android 键码，不存在跨应用通用的屏幕触点。
        val primary = uibc(keyCode, label, "主通道")
        val probe = virtual(action) {
            // 写线程只负责启动计时，不能在这里直接调用会话或读取协议线程状态。
            Log.i("CarO-Keys", "$label 550 本地写入完成，等待 800ms，非手机 ACK")
            schedule(800L) {
                if (!responses.expire(ticket)) {
                    Log.i("CarO-Keys", "$label 已观察到响应或被新按键取代，跳过补发")
                    emptyList()
                } else if (!HiCarCapabilityRegistry.isPlugged(550)) {
                    Log.i("CarO-Keys", "$label 550 已关闭，取消补发")
                    emptyList()
                } else {
                    val reason = "550 写入后 800ms 无 532/前台变化，补发一次 UIBC"
                    Log.w("CarO-Keys", "$label $reason")
                    report(label, reason)
                    uibc(keyCode, label, "超时兜底")
                }
            }
        }
        if (probe == null) responses.expire(ticket)
        val channel = if (probe != null) "550 探针 module=1 type=10 payload=0000000$action 已提交"
            else "550 未发送（开关关闭或控制通道未就绪），不启动补发"
        Log.i("CarO-Keys", "$label $channel")
        HiCarCapabilityRegistry.update(
            550, HiCarCapabilityRegistry.Availability.WAITING, "$label $channel",
            missingSignal = "手机执行结果待确认", stepRaw = "$source keyCode=$keyCode",
            stepTranslated = "action=$action", stepSend = "UIBC 主通道，$channel",
            stepAck = if (probe == null) "无探针" else "等待 532 或前台变化",
        )
        return primary + probe.orEmpty()
    }

    fun observe(event: SessionEvent) {
        val matched = responses.observe(event) ?: return
        val response = when (event) {
            is SessionEvent.ScreenCastBackgroundChanged -> "532 ${event.rawPreview}"
            is SessionEvent.ForegroundAppUpdated -> "533 ${event.rawPreview}"
            is SessionEvent.ControlDataHandled -> "537 ${event.rawPreview}"
            else -> return
        }
        val detail = "观察到手机响应（非专用 ACK），取消兜底 $response"
        Log.i("CarO-Keys", "$matched $detail")
        report(matched, detail)
    }

    private fun report(label: String, detail: String) {
        HiCarCapabilityRegistry.update(
            550, HiCarCapabilityRegistry.Availability.WAITING, "$label $detail",
            stepAck = detail, missingSignal = "无专用按键 ACK",
        )
    }

    private fun uibc(keyCode: Int, label: String, reason: String): List<SessionOutput> =
        listOf(HiSightInput.Key.Action.DOWN, HiSightInput.Key.Action.UP).flatMap {
            MediaKeys.sendNow("$label UIBC $reason", HiSightInput.Key(it, keyCode, 0), input)
        }
}

/** 532 / 533 / 537 没有按键序号。连续点击只保留最后一次补发，避免旧计时器误退新页面。 */
internal class NavigationResponses {
    class Ticket(val label: String)
    private var pending: Ticket? = null
    private var last533: Triple<Int?, String?, String?>? = null
    private var last537: Pair<String?, Boolean>? = null

    fun begin(label: String): Ticket = Ticket(label).also { pending = it }

    fun expire(ticket: Ticket): Boolean {
        if (pending !== ticket) return false
        pending = null
        return true
    }

    fun observe(event: SessionEvent): String? {
        val changed = when (event) {
            is SessionEvent.ScreenCastBackgroundChanged -> event.background != null || event.respCode != null
            is SessionEvent.ForegroundAppUpdated -> {
                if (event.status == null && event.appName.isNullOrBlank() && event.appType.isNullOrBlank()) return null
                val next = Triple(event.status, event.appType, event.appName)
                (next != last533).also { last533 = next }
            }
            is SessionEvent.ControlDataHandled -> {
                if (event.type != 537) return null
                val next = FusionDesktopController.parse537ForegroundChange(event.rawPreview)
                if (next.first == null) return null
                (next != last537).also { last537 = next }
            }
            else -> return null
        }
        if (!changed) return null
        val ticket = pending ?: return null
        pending = null
        return ticket.label
    }
}
