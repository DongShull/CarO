package org.caro.receiver.protocolhost

import org.caro.receiver.core.hisight.HiSightInput
import org.caro.receiver.core.session.SessionAction
import org.caro.receiver.core.session.SessionEvent
import org.caro.receiver.core.session.SessionOutput
import org.caro.receiver.input.MediaKeys
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.platform.log.Log

/** 每个 Attempt 独占，按键、手机事件与超时判定都在同一个协议线程执行。 */
class ProtocolNavigationKeys(
    private val source: String,
    private val returnHome: (String, String) -> Unit,
    private val input: (HiSightInput) -> List<SessionOutput>,
    private val virtual: (Int, () -> Unit) -> List<SessionOutput>?,
    private val schedule: (Long, () -> List<SessionOutput>) -> Unit,
    private val log: (message: String, warn: Boolean) -> Unit = { msg, warn ->
        if (warn) Log.w("CarO-Keys", msg) else Log.i("CarO-Keys", msg)
    },
) {
    private val responses = NavigationResponses()
    private var sequence = 0L

    fun press(keyCode: Int, fusionActive: Boolean, fusionSource: String?): List<SessionOutput> {
        val action = ProtocolMediaChannelHelper.mapKeyCodeTo550Action(keyCode) ?: return emptyList()
        val label = "$source 导航键#${++sequence} keyCode=$keyCode action=$action ${ProtocolMediaChannelHelper.virtualKeyActionLabel(action)}"
        val ticket = responses.begin(label)
        // 融合主页属于车机。取消旧按键的延迟重试，不向手机发 550 或普通 HOME。
        if (action == 1 && fusionActive) {
            responses.expire(ticket)
            // 双击时投屏可能已经收起，仍然不能把第二次点击转发给手机。
            if (fusionSource != null) returnHome(fusionSource, "$label 本地返回融合页，跳过 550 和 UIBC")
            return emptyList()
        }
        // 快捷设置（action=3）没有等价的标准安卓 UIBC 键码，仅走 550 虚拟键，不补发无关普通键。
        val canUibcFallback = action != 3
        val frame = virtual(action) {
            // 写线程只负责启动计时，不能在这里直接调用会话或读取协议线程状态。
            if (!canUibcFallback) {
                log("$label 550 本地写入完成（无 UIBC 等价键，跳过超时补发）", false)
                schedule(0L) {
                    responses.expire(ticket)
                    emptyList()
                }
            } else {
                log("$label 550 本地写入完成，等待 800ms，非手机 ACK", false)
                schedule(800L) {
                    if (!responses.expire(ticket)) {
                        log("$label 已观察到响应或被新按键取代，跳过补发", false)
                        emptyList()
                    } else if (!ProtocolCapabilityRegistry.isPlugged(550)) {
                        log("$label 550 已关闭，取消补发", false)
                        emptyList()
                    } else {
                        val reason = "550 写入后 800ms 无 532/前台变化，补发一次 UIBC 普通按键"
                        log("$label $reason", true)
                        report(label, reason)
                        uibc(keyCode, label, "超时兜底")
                    }
                }
            }
        }
        val channel = if (frame != null) {
            "550 HiSight UIBC category=3 body=0${action + 2}00050000000000 已提交"
        } else {
            responses.expire(ticket)
            if (canUibcFallback) {
                "550 未发送（开关关闭、手机未选回虚拟键或回控未就绪），立即降级普通按键"
            } else {
                "550 未发送（开关关闭、手机未选回快捷设置虚拟键或回控未就绪），无 UIBC 等价键"
            }
        }
        log("$label $channel", false)
        ProtocolCapabilityRegistry.update(
            550, ProtocolCapabilityRegistry.Availability.WAITING, "$label $channel",
            missingSignal = "手机执行结果待确认", stepRaw = "$source keyCode=$keyCode",
            stepTranslated = "action=$action", stepSend = channel,
            stepAck = if (frame == null) "未发送 550" else "等待 532 或前台变化",
        )
        return frame ?: if (canUibcFallback) uibc(keyCode, label, "立即兜底 DOWN/UP") else emptyList()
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
        log("$matched $detail", false)
        report(matched, detail)
    }

    private fun report(label: String, detail: String) {
        ProtocolCapabilityRegistry.update(
            550, ProtocolCapabilityRegistry.Availability.WAITING, "$label $detail",
            stepAck = detail, missingSignal = "无专用按键 ACK",
        )
    }

    private fun uibc(keyCode: Int, label: String, reason: String): List<SessionOutput> =
        listOf(ProjectionInput.Key.Action.DOWN, ProjectionInput.Key.Action.UP).flatMap { action ->
            MediaKeys.sendNow(
                label = "$label UIBC $reason",
                key = ProjectionInput.Key(action, keyCode, 0),
                send = { key ->
                    input(
                        HiSightInput.Key(
                            if (key.action == ProjectionInput.Key.Action.DOWN) HiSightInput.Key.Action.DOWN else HiSightInput.Key.Action.UP,
                            key.keyCode,
                            key.metaState,
                        ),
                    )
                },
                bytesWritten = { outputs -> outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 } },
            ) ?: emptyList()
        }
}

/** 532 / 533 / 537 没有按键序号。连续点击只保留最后一次补发，避免旧计时器误退新页面。 */
class NavigationResponses {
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
