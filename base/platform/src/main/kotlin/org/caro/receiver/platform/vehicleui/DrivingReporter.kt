package org.caro.receiver.platform.vehicleui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.caro.receiver.platform.BuildConfig
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.Gear
import org.caro.receiver.vehicle.api.VehicleSignalListener
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleSignalsSnapshot
import kotlinx.coroutines.flow.MutableStateFlow


private fun updateCapability(
    type: Int,
    state: CapabilityAvailability,
    evidence: String,
    missingSignal: String? = null,
    impact: String? = null,
    stepRaw: String? = null,
    stepTranslated: String? = null,
    stepSend: String? = null,
    stepAck: String? = null,
) {
    org.caro.receiver.platform.host.HostRuntimeCallbacks.updateCapability?.invoke(
        type, state.name, evidence, missingSignal, impact, stepRaw, stepTranslated, stepSend, stepAck,
    )
}

private fun isPlugged(type: Int): Boolean =
    org.caro.receiver.platform.host.HostRuntimeCallbacks.isCapabilityPlugged?.invoke(type) == true

/** HiCar 506 行驶状态（drivingMode）的取值：-1=不支持，0=行车，1=停车。 */
object ProjectionDrivingMode {
    const val UNSUPPORTED = -1
    const val DRIVING = 0
    const val PARKING = 1

    /** 中性档位 → HiCar 行驶状态：P 停车，R/N/D 行车，档位未知按「不支持」如实上报。 */
    fun of(gear: Gear): Int = when (gear) {
        Gear.PARK -> PARKING
        Gear.REVERSE, Gear.NEUTRAL, Gear.DRIVE -> DRIVING
        Gear.UNKNOWN -> UNSUPPORTED
    }
}

/**
 * HiCar 506 行驶状态上报（drivingMode: -1=不支持, 0=行车, 1=停车）。
 * - 档位读数经车型契约拿（[VehicleSignals]，中性档位），本类只负责翻译成 HiCar 的值并按协议上报；
 * - 连接后主动上报一次，档位变化立即更新，无 ACK(errorCode=100000) 时每 1 秒重发最多 3 次；
 * - Debug 手动测试（P/行车/不支持）与自动档位探测完全解耦：即使车型侧探针失败，手动模式也直接发送 506。
 * - 车型没有车辆信号（或探针拿不到档位）时不编造：首帧宽限期过后如实上报 drivingMode=-1。
 */
class DrivingReporter(
    /** 当前车型的车辆信号；null = 这个车型没有车辆信号源。 */
    private val signals: VehicleSignals?,
    private val onModeChanged: (drivingMode: Int?, plugged: Boolean) -> Unit = { _, _ -> },
) {
    companion object {
        val active = MutableStateFlow<DrivingReporter?>(null)
        private const val TAG = "CarO-506"
        /** 等待档位首帧的时间，避免冷启动误发 drivingMode=-1 让手机关闭行驶状态能力。 */
        private const val INITIAL_FALLBACK_MS = 6_000L
        private const val READING_EXPIRE_MS = 8_000L
        private const val RETRY_INTERVAL_MS = 1_000L
        private const val MAX_RETRIES = 3
        /** 首帧上屏后再等这么久，车型侧才允许为读档位向车主要 ADB 授权。 */
        private const val PROJECTION_GRACE_MS = 3_500L

        data class AckResult(
            val raw: String,
            val errorCode: Int?,
            val echoMode: Int?,
        ) {
            fun isSuccessFor(expectedMode: Int?): Boolean =
                errorCode == 100000 && (echoMode == null || echoMode == expectedMode)
        }

        fun parseAck(data: ByteArray): AckResult {
            val raw = data.toString(Charsets.UTF_8).replace(Regex("[\\r\\n]+"), " ").take(200)
            val code = Regex(""""errorCode"\s*:\s*"?(-?\d+)"?""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            val echo = Regex(""""drivingMode"\s*:\s*"?(-?\d+)"?""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            return AckResult(raw = raw, errorCode = code, echoMode = echo)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var send: ((Int, Boolean) -> Unit)? = null
    /** 最近一次车型侧给的档位读数（中性值）。 */
    private var reading: VehicleSignalsSnapshot? = null
    private var unsubscribe: (() -> Unit)? = null
    @Volatile private var manual: Int? = null
    private var last: Int? = null
    /** 最近一次已成功发出或正在等待 ACK 的 drivingMode（不因探针短暂重启清零，遵循官方「变化更新、不变不上报」）。 */
    private var lastTransmitted: Int? = null
    private var lastAcked: Int? = null
    private var retries = 0
    private var initialFallbackSent = false
    /** 是否已把「首帧已上屏」告诉过车型侧（每条连接只告诉一次）。 */
    private var projectionVisibleSent = false
    private val plugListener: (Int, Boolean) -> Unit = { type, plugged ->
        if (type == 506 && !stopped) {
            main.post {
                if (stopped) return@post
                if (plugged) {
                    Log.i(TAG, "[插拔开关] 506 插头重新插上，立即同步当前档位")
                    notifyMode()
                    update(force = true)
                } else {
                    main.removeCallbacks(retry)
                    notifyMode()
                    if (lastTransmitted == ProjectionDrivingMode.DRIVING) {
                        val sender = send
                        if (sender != null) {
                            Log.i(TAG, "[插拔开关] 506 在行车态拔出，先发 drivingMode=-1 通知手机停止行驶状态限制再切断通道")
                            lastTransmitted = ProjectionDrivingMode.UNSUPPORTED
                            lastAcked = null
                            sender.invoke(ProjectionDrivingMode.UNSUPPORTED, true)
                            updateCapability(
                                type = 506,
                                state = CapabilityAvailability.AVAILABLE,
                                evidence = "506 在行车态拔出：已先发 drivingMode=-1 释放限制并切断后续上报",
                                stepSend = "已先发 {\"drivingMode\":-1} 释放，后续已阻断",
                                stepAck = "已释放并断开",
                            )
                        }
                    } else {
                        Log.i(TAG, "[插拔开关] 506 插头已拔出，停止发送与重发（拿到车机档位也不传手机）")
                    }
                }
            }
        }
    }

    /** 车型侧推来一次读数（探针线程）：翻译、记日志、刷新有效期。 */
    private val signalListener: VehicleSignalListener = object : VehicleSignalListener {
        override fun onSample(sample: VehicleSignalsSnapshot) {
            this@DrivingReporter.onGearSample(sample)
        }

        override fun onUnavailable(reason: String) {
            this@DrivingReporter.onProbeUnavailable(reason)
        }
    }

    var status by mutableStateOf("自动 · 等待档位")
        private set

    fun start(app: Context, sender: (drivingMode: Int, allowWhenUnplugged: Boolean) -> Unit) {
        if (stopped || send != null) return
        send = sender
        org.caro.receiver.platform.host.HostRuntimeCallbacks.addCapabilityPlugListener?.invoke(plugListener)
        main.post { notifyMode() }
        if (BuildConfig.DEBUG) active.value = this
        Log.i(TAG, "连接就绪，启动车机档位读取（优先进程内原车档位服务，失败回落 ADB）并准备主动上报 506（首帧宽限 ${INITIAL_FALLBACK_MS}ms，plug=${isPlugged(506)}）")
        // 若首次档位读数在宽限期内未到达，按官方协议主动上报 drivingMode=-1（不支持），后续读到真实档位会立刻更新。
        main.postDelayed(initialReport, INITIAL_FALLBACK_MS)
        val source = signals
        if (source == null || !source.available) {
            // 如实标缺：没有车辆信号源就拿不到档位，只靠首帧宽限期后的回退，不编造读数。
            Log.w(TAG, "当前车型没有档位信号源（${source?.unavailableReason() ?: "车型未提供车辆信号"}），拿不到车机档位，回退 drivingMode=-1(不支持)")
            updateCapability(
                type = 506,
                state = CapabilityAvailability.MISSING_VEHICLE_SIGNAL,
                evidence = "当前车型没有档位信号源",
                missingSignal = "车型未提供车辆信号，拿不到车机档位读数",
                stepRaw = "读取失败(无车辆信号源)",
                stepTranslated = "回退 drivingMode=-1(不支持)",
            )
            return
        }
        // 只有 506 通道通着、且不在手动测试模式时，才允许车型侧为读档位向车主要授权。
        source.setAuthorizationWanted { isPlugged(506) && manual == null }
        unsubscribe = source.subscribe(signalListener)
    }

    private fun onGearSample(sample: VehicleSignalsSnapshot) {
        main.post {
            if (!stopped) {
                val prev = reading
                val mode = ProjectionDrivingMode.of(sample.gear)
                reading = sample
                val changed = prev == null || prev.gearRaw != sample.gearRaw || ProjectionDrivingMode.of(prev.gear) != mode
                if (changed) {
                    Log.i(
                        TAG,
                        "车机档位读取(${sample.source})：getGearboxAutoModeType raw=${sample.gearRaw}(${sample.gearLabel})" +
                            " -> 翻译为 HiCar drivingMode=$mode(${modeLabel(mode, "未知")})",
                    )
                    updateCapability(
                        type = 506,
                        state = if (mode == ProjectionDrivingMode.UNSUPPORTED) {
                            CapabilityAvailability.MISSING_VEHICLE_SIGNAL
                        } else {
                            CapabilityAvailability.AVAILABLE
                        },
                        evidence = "${sample.source} raw=${sample.gearRaw}(${sample.gearLabel}) -> drivingMode=$mode",
                        missingSignal = if (mode == ProjectionDrivingMode.UNSUPPORTED) {
                            "车机返回未知档位 raw=${sample.gearRaw}"
                        } else {
                            "无缺失（已实时读取 ${sample.source} 档位）"
                        },
                        stepRaw = "${sample.source} raw=${sample.gearRaw}(${sample.gearLabel})",
                        stepTranslated = "drivingMode=$mode(${modeLabel(mode, "未知")})",
                    )
                }
                main.removeCallbacks(initialReport)
                main.removeCallbacks(expire)
                main.postDelayed(expire, READING_EXPIRE_MS)
                update()
            }
        }
    }

    private fun onProbeUnavailable(reason: String) {
        updateCapability(
            type = 506,
            state = CapabilityAvailability.MISSING_VEHICLE_SIGNAL,
            evidence = "自动档位探测不可用($reason)",
            missingSignal = "拿不到车机档位读数（进程内反射失败且 ADB=$reason）",
            stepRaw = "读取失败(进程内+ADB=$reason)",
            stepTranslated = "回退 drivingMode=-1(不支持)",
        )
        main.post { if (!stopped && manual == null && last == null) reportUnsupportedIfNeeded() }
    }

    /** 投屏进入 VideoStarted 时复核：若连接初期未拿到 506 ACK，主动补发一次当前有效档位。 */
    private var visibleSignalled = false

    fun onFrameRendered() {
        if (!stopped && !visibleSignalled) {
            visibleSignalled = true
            Log.i(TAG, "检测到首个上屏统计窗口，506 授权宽限 ${PROJECTION_GRACE_MS}ms")
            signals?.onProjectionVisible()
        }
    }

    fun onProjectionStarted() {
        main.post {
            if (stopped || lastAcked != null) return@post
            val current = effective(fallbackUnsupported = false)
            if (current != null) {
                Log.i(TAG, "VideoStarted 复核 506：尚未收到手机 ACK，主动同步 drivingMode=$current ($status)")
                update(force = true)
            } else {
                Log.i(TAG, "VideoStarted 复核 506：尚未读到真实档位，继续等待探针首帧")
            }
        }
    }

    private val initialReport = Runnable {
        if (!stopped && manual == null && last == null) reportUnsupportedIfNeeded()
    }

    private val expire = Runnable { update() }

    private val retry = Runnable {
        if (stopped) return@Runnable
        val current = effective()
        if (current != last) {
            update()
        } else if (retries < MAX_RETRIES) {
            retries++
            transmit()
        } else if (lastAcked != last) {
            Log.w(TAG, "506 连续重发 $MAX_RETRIES 次仍未收到手机 ACK(errorCode=100000)，记异常（drivingMode=$last, $status）")
            updateCapability(
                type = 506,
                state = CapabilityAvailability.AVAILABLE,
                evidence = "SEND drivingMode=$last 重发 $MAX_RETRIES 次无 ACK ($status)",
                stepAck = "重发 $MAX_RETRIES 次仍无手机 ACK（已记异常）",
            )
        }
    }

    private fun reportUnsupportedIfNeeded() {
        if (initialFallbackSent || last != null || manual != null) return
        initialFallbackSent = true
        update(force = true, fallbackUnsupported = true)
    }

    private fun effective(fallbackUnsupported: Boolean = false): Int? =
        manual ?: reading?.takeIf { it.isFresh(SystemClock.elapsedRealtime(), READING_EXPIRE_MS) }?.let { ProjectionDrivingMode.of(it.gear) }
            ?: if (fallbackUnsupported) ProjectionDrivingMode.UNSUPPORTED else null

    /** Debug 手动选择（1=P档停车，0=行车，-1=不支持，null=恢复自动）。完全解耦于自动档位探测。 */
    fun select(value: Int?) {
        if (!BuildConfig.DEBUG || stopped) return
        if (value != null && value !in -1..1) return
        manual = value
        main.removeCallbacks(initialReport)
        Log.i(TAG, "手动选择 ${modeLabel(value, fallback = "自动")}")
        update(force = true, fallbackUnsupported = false)
    }

    private fun update(force: Boolean = false, fallbackUnsupported: Boolean = false) {
        val value = effective(fallbackUnsupported)
        if (!force && last == value) return
        main.removeCallbacks(retry)
        last = value
        retries = 0
        notifyMode()
        val source = if (manual == null) "自动" else "手动"
        status = "$source · ${modeLabel(value, fallback = "档位未知")}"
        if (value == null) {
            Log.w(TAG, "$status，等待真实档位或手动选择（保留已上报状态 lastTransmitted=$lastTransmitted）")
            return
        }
        // 非强制（自动探针重启恢复同档位）且该状态已发送并获 ACK：按官方规范「不变不上报」，避免刷重包引发 100001。
        if (!force && value == lastTransmitted && value == lastAcked) {
            Log.i(TAG, "档位恢复为已确认值 drivingMode=$value ($status)，状态未变化按规范不重复发送")
            return
        }
        transmit()
    }

    private fun transmit() {
        val mode = last ?: return
        val sender = send
        val rawDesc = reading?.let { "getGearboxAutoModeType raw=${it.gearRaw}(${it.gearLabel})" }
            ?: if (manual != null) "手动按钮(${modeLabel(manual, "自动")})" else "无车机档位(回退)"
        val translatedDesc = "drivingMode=$mode(${modeLabel(mode, "未知")})"
        if (!isPlugged(506)) {
            main.removeCallbacks(retry)
            Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=506 $rawDesc -> payload={\"drivingMode\":$mode} ($status) 未传给手机")
            updateCapability(
                type = 506,
                state = if (mode == ProjectionDrivingMode.UNSUPPORTED) {
                    CapabilityAvailability.MISSING_VEHICLE_SIGNAL
                } else {
                    CapabilityAvailability.AVAILABLE
                },
                evidence = "插头已拔出：已拿到 $rawDesc -> $translatedDesc，未传给手机",
                stepRaw = rawDesc,
                stepTranslated = translatedDesc,
                stepSend = "已阻断（插头已拔出，未发 {\"drivingMode\":$mode}）",
                stepAck = "未发送（插头断开）",
            )
            return
        }
        if (sender == null) {
            Log.w(TAG, "SEND 跳过 module=1 type=506 payload={\"drivingMode\":$mode} ($status)：控制通道未就绪")
            updateCapability(
                type = 506,
                state = CapabilityAvailability.WAITING,
                evidence = "控制通道未就绪，跳过发送 drivingMode=$mode",
                stepRaw = rawDesc,
                stepTranslated = translatedDesc,
                stepSend = "跳过（控制通道未就绪）",
            )
            return
        }
        lastTransmitted = mode
        if (retries == 0) lastAcked = null
        val rawPart = reading?.let { "rawGear=${it.gearRaw}(${it.gearLabel}) -> " } ?: ""
        Log.i(TAG, "SEND module=1 type=506 ${rawPart}payload={\"drivingMode\":$mode} ($status) retry=$retries")
        updateCapability(
            type = 506,
            state = if (mode == ProjectionDrivingMode.UNSUPPORTED) {
                CapabilityAvailability.MISSING_VEHICLE_SIGNAL
            } else {
                CapabilityAvailability.AVAILABLE
            },
            evidence = "SEND drivingMode=$mode ($status) retry=$retries",
            stepRaw = rawDesc,
            stepTranslated = translatedDesc,
            stepSend = "已发送 {\"drivingMode\":$mode} (retry=$retries)",
            stepAck = "等待手机 ACK...",
        )
        sender.invoke(mode, false)
        main.postDelayed(retry, RETRY_INTERVAL_MS)
    }

    fun ack(data: ByteArray) {
        val parsed = parseAck(data)
        val raw = parsed.raw
        val code = parsed.errorCode
        val echo = parsed.echoMode
        Log.i(TAG, "ACK module=1 type=506 payload=$raw -> errorCode=$code echo=${echo ?: "-"} ($status) retry=$retries")
        if (parsed.isSuccessFor(last)) {
            main.removeCallbacks(retry)
            lastAcked = last
            updateCapability(
                type = 506,
                state = if (last == ProjectionDrivingMode.UNSUPPORTED) {
                    CapabilityAvailability.MISSING_VEHICLE_SIGNAL
                } else {
                    CapabilityAvailability.AVAILABLE
                },
                evidence = "SEND drivingMode=$last -> ACK errorCode=100000 ($status)",
                stepAck = "ACK 成功 errorCode=100000 ($raw)",
            )
        } else if (code != null && code != 100000) {
            if (lastAcked != null && lastAcked == last) {
                // 鸿蒙 5 / HiCar 15.2 实测同一 506 报文会回两条 ACK（第 1 条 100000，第 2 条尾包 100001）；已成功确认时不再覆盖为异常。
                Log.i(TAG, "ACK 忽略已确认后的尾包 errorCode=$code payload=$raw (drivingMode=$last 已获 100000 确认)")
                return
            }
            Log.w(TAG, "ACK 非成功 errorCode=$code payload=$raw (last=$last, lastAcked=$lastAcked, $status)")
            updateCapability(
                type = 506,
                state = CapabilityAvailability.AVAILABLE,
                evidence = "ACK errorCode=$code payload=$raw ($status)",
                stepAck = "ACK 异常 errorCode=$code ($raw)",
            )
        }
    }

    fun stop() {
        stopped = true
        org.caro.receiver.platform.host.HostRuntimeCallbacks.removeCapabilityPlugListener?.invoke(plugListener)
        main.removeCallbacksAndMessages(null)
        send = null
        unsubscribe?.invoke()
        unsubscribe = null
        active.compareAndSet(this, null)
    }

    private fun notifyMode() {
        if (!stopped) onModeChanged(last, isPlugged(506))
    }

    private fun modeLabel(mode: Int?, fallback: String): String = when (mode) {
        ProjectionDrivingMode.PARKING -> "P(1)"
        ProjectionDrivingMode.DRIVING -> "行车(0)"
        ProjectionDrivingMode.UNSUPPORTED -> "不支持(-1)"
        else -> fallback
    }
}
