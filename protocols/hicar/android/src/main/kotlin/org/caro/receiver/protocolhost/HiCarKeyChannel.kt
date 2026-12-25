package org.caro.receiver.protocolhost

import org.caro.receiver.core.session.SessionAction
import org.caro.receiver.core.session.SessionOutput
import org.caro.receiver.platform.log.Log

/**
 * HiCar 方控专用通道（DMSDP module=1 / type=2 语音唤醒）：从通用底座 [org.caro.receiver.input.MediaKeys]
 * 抽出来的协议细节与能力面板记录。底座只发中性按键事件，协议自己翻译、记日志并更新 HiCar 能力面板。
 * 日志 tag 与文案保持原样（`CarO-Keys`）。
 */
object ProtocolKeyChannel {
    private const val TAG = "CarO-Keys"

    /** 协议线程上向 HiCar 发送专用语音唤醒指令（DMSDP module=1 / type=2），并记录写出字节数。 */
    fun sendVoiceWakeupNow(label: String, send: () -> List<SessionOutput>): List<SessionOutput> {
        return try {
            val outputs = send()
            val bytes = outputs.sumOf { (it as? SessionAction.Write)?.bytes?.size ?: 0 }
            if (bytes > 0) {
                Log.i(TAG, "（$label）HiCar 专用语音指令写出成功（DMSDP module=1/type=2 唤醒小艺），$bytes 字节")
                ProtocolCapabilityRegistry.update(
                    2,
                    ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "SEND module=1 type=2 唤醒小艺($bytes 字节)",
                    missingSignal = "无缺失（语音唤醒已打通）",
                )
            } else if (!ProtocolCapabilityRegistry.isPlugged(2)) {
                Log.i(TAG, "（$label）HiCar 专用语音指令已阻断：规范页 Type 2 插头已拔出")
                ProtocolCapabilityRegistry.update(
                    2,
                    ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "BLOCKED(插头已拔出) module=1 type=2 未发出（$label）",
                    stepSend = "已阻断（插头已拔出，未发给手机）",
                    stepAck = "未发送（插头断开）",
                )
            } else {
                Log.w(TAG, "（$label）HiCar 专用语音指令未发出：DMSDP 控制通道未加密或会话已结束")
                ProtocolCapabilityRegistry.update(
                    2,
                    ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "SEND 失败：控制通道未加密或会话已结束（$label）",
                    stepSend = "发送失败（控制通道未加密或会话已结束）",
                    stepAck = "未送达",
                )
            }
            outputs
        } catch (e: RuntimeException) {
            Log.w(TAG, "（$label）HiCar 专用语音指令发送失败：${e.message}")
            emptyList()
        }
    }

    /** 语音专用通道（Type 2）断开：方向盘语音键不拦截、直接放行原车小迪，只在 DOWN 时记一行。 */
    fun onVoiceKeyBlocked(
        rawKeyCode: Int,
        sourceLabel: String,
        eventTime: Long,
        down: Boolean,
        repeatCount: Int,
    ) {
        if (!down || repeatCount != 0) return
        Log.i(
            TAG,
            "BLOCKED(插头已拔出) Type 2 已断开，方向盘语音键不拦截直接放行原车小迪(raw=$rawKeyCode src=$sourceLabel t=$eventTime)",
        )
        ProtocolCapabilityRegistry.update(
            2,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "插头已拔出：语音键已放行原车小迪",
            stepRaw = "方向盘语音键(raw=$rawKeyCode src=$sourceLabel)",
            stepTranslated = "Type 2 熔断断开，不吞键",
            stepSend = "已阻断（插头已拔出，未发给手机）",
            stepAck = "未发送（已放行原车语音）",
        )
    }

    /**
     * 通过 HiCar 专用语音指令唤醒小艺。
     * [doubleTap] 为 true 是双击语音键命中（带 raw/来源/时刻）；false 是单按普通语音键（沿用既有日志口径）。
     */
    fun sendDedicatedVoiceWake(
        label: String,
        keyCode: Int,
        rawKeyCode: Int,
        eventTime: Long,
        sourceLabel: String,
        doubleTap: Boolean,
        wake: () -> Unit,
    ) {
        if (doubleTap) {
            if (!ProtocolCapabilityRegistry.isPlugged(2)) {
                Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=2 方向盘双击语音键已拦截，未唤醒小艺（$label raw=$rawKeyCode src=$sourceLabel t=$eventTime）")
                ProtocolCapabilityRegistry.update(
                    2,
                    ProtocolCapabilityRegistry.Availability.AVAILABLE,
                    "插头已拔出：方向盘双击未发给手机 ($label)",
                    stepRaw = "方向盘语音键双击(raw=$rawKeyCode src=$sourceLabel t=$eventTime)",
                    stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                    stepSend = "已阻断（插头已拔出，未发给手机）",
                    stepAck = "未发送（插头断开）",
                )
                return
            }
            Log.i(TAG, "双击语音键命中，发送 HiCar Type 2 唤醒小艺（$label raw=$rawKeyCode src=$sourceLabel t=$eventTime plug2=true）")
            ProtocolCapabilityRegistry.update(
                2,
                ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "SEND module=1 type=2 wakeType=buttonPress intent=startVoiceRecognize ($label)",
                missingSignal = "无缺失（方向盘双击已触发小艺唤醒）",
                stepRaw = "方向盘语音键双击(raw=$rawKeyCode src=$sourceLabel t=$eventTime)",
                stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                stepSend = "已提交发送 module=1 type=2 唤醒小艺",
                stepAck = "等待手机 505 voiceState=1",
            )
            wake()
            return
        }
        if (!ProtocolCapabilityRegistry.isPlugged(2)) {
            Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=2 方向盘双击语音键已拦截，未唤醒小艺")
            ProtocolCapabilityRegistry.update(
                2,
                ProtocolCapabilityRegistry.Availability.AVAILABLE,
                "插头已拔出：方向盘双击未发给手机 ($label)",
                stepRaw = "方向盘语音键双击(keyCode=$keyCode)",
                stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
                stepSend = "已阻断（插头已拔出，未发给手机）",
                stepAck = "未发送（插头断开）",
            )
            return
        }
        Log.i(TAG, "发给手机（$label）：HiCar 专用语音指令（唤醒小艺，替代通用 231 按键包）")
        ProtocolCapabilityRegistry.update(
            2,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "SEND module=1 type=2 wakeType=buttonPress intent=startVoiceRecognize ($label)",
            missingSignal = "无缺失（方向盘双击已触发小艺唤醒）",
            stepRaw = "方向盘语音键双击(keyCode=$keyCode)",
            stepTranslated = "wakeType=buttonPress, intent=startVoiceRecognize",
            stepSend = "已发送 module=1 type=2 唤醒小艺",
            stepAck = "等待手机 505 voiceState=1",
        )
        wake()
    }
}
