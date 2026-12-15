package io.github.dongshull.caro.byd

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * HiCar 506 行驶状态上报（drivingMode: -1=不支持, 0=行车, 1=停车）。
 * - 连接后主动上报一次，档位变化立即更新，无 ACK(errorCode=100000) 时每 1 秒重发最多 3 次；
 * - Debug 手动测试（P/行车/不支持）与自动档位探测完全解耦：即使 ADB 或档位探针失败，手动模式也直接发送 506。
 */
internal class DrivingReporter {
    companion object {
        val active = MutableStateFlow<DrivingReporter?>(null)
        private const val TAG = "CarO-506"
        /** 等待 app_process 冷启动读取首帧真实档位的时间，避免 1.5s 误发 drivingMode=-1 让手机关闭行驶状态能力。 */
        private const val INITIAL_FALLBACK_MS = 6_000L
        private const val READING_EXPIRE_MS = 8_000L
        private const val RETRY_INTERVAL_MS = 1_000L
        private const val MAX_RETRIES = 3
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var send: ((Int) -> Unit)? = null
    private var reading: ParkingReading? = null
    private var manual: Int? = null
    private var last: Int? = null
    /** 最近一次已成功发出或正在等待 ACK 的 drivingMode（不因探针短暂重启清零，遵循官方「变化更新、不变不上报」）。 */
    private var lastTransmitted: Int? = null
    private var lastAcked: Int? = null
    private var retries = 0
    private var initialFallbackSent = false
    private val plugListener: (Int, Boolean) -> Unit = { type, plugged ->
        if (type == 506 && !stopped) {
            main.post {
                if (stopped) return@post
                if (plugged) {
                    Log.i(TAG, "[插拔开关] 506 插头重新插上，立即同步当前档位")
                    update(force = true)
                } else {
                    main.removeCallbacks(retry)
                    Log.i(TAG, "[插拔开关] 506 插头已拔出，停止发送与重发（拿到车机档位也不传手机）")
                }
            }
        }
    }
    var status by mutableStateOf("自动 · 等待档位")
        private set

    fun start(app: Context, sender: (Int) -> Unit) {
        if (stopped || send != null) return
        send = sender
        HiCarCapabilityRegistry.addPlugListener(plugListener)
        if (BuildConfig.DEBUG) active.value = this
        Log.i(TAG, "连接就绪，启动 BYD 档位读取（getGearboxAutoModeType）并准备主动上报 506（首帧宽限 ${INITIAL_FALLBACK_MS}ms）")
        // 若首次档位读数在宽限期内未到达，按官方协议主动上报 drivingMode=-1（不支持），后续读到真实档位会立刻更新。
        main.postDelayed(initialReport, INITIAL_FALLBACK_MS)
        thread(name = "CarO-Gear", isDaemon = true) {
            while (!stopped) {
                val result = runCatching { readGear(app) }
                if (stopped) break
                if (result.getOrNull() != AdbSwitchResult.READY) {
                    val reason = result.getOrNull()?.name ?: result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                    Log.w(TAG, "自动档位探测不可用($reason)，手动 506 测试不受影响；10 秒后重试探测")
                    HiCarCapabilityRegistry.update(
                        type = 506,
                        state = HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL,
                        evidence = "自动档位探测不可用($reason)",
                        missingSignal = "拿不到车机档位读数（ADB=$reason 或 BYDAutoGearboxDevice 不可读）",
                        stepRaw = "读取失败($reason)",
                        stepTranslated = "回退 drivingMode=-1(不支持)",
                    )
                    main.post { if (!stopped && manual == null && last == null) reportUnsupportedIfNeeded() }
                    try {
                        Thread.sleep(10_000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    private fun readGear(app: Context) = BydBootRepairController.runWithAdb(app, ask = false) { client ->
        val line = StringBuilder()
        var received = false
        val apk = app.applicationInfo.sourceDir
        client.streamShell("CLASSPATH='$apk' app_process /system/bin ${BydGearProbeMain::class.java.name}") { chunk ->
            if (stopped) throw InterruptedException()
            for (c in chunk.toString(Charsets.UTF_8)) {
                if (c != '\n') {
                    if (line.length < 512) line.append(c)
                    continue
                }
                val frame = line.toString().trim()
                line.clear()
                if (frame.startsWith("GEAR_ERROR")) Log.w(TAG, frame)
                val sample = ParkingReading.parse(frame) ?: continue
                received = true
                main.post {
                    if (!stopped) {
                        val prev = reading
                        reading = sample
                        if (prev == null || prev.rawMode != sample.rawMode || prev.drivingMode != sample.drivingMode) {
                            Log.i(
                                TAG,
                                "车机档位读取：getGearboxAutoModeType raw=${sample.rawMode}(${gearName(sample.rawMode)})" +
                                    " -> 翻译为 HiCar drivingMode=${sample.drivingMode}(${modeLabel(sample.drivingMode, "未知")})",
                            )
                            HiCarCapabilityRegistry.update(
                                type = 506,
                                state = if (sample.drivingMode == ParkingReading.UNSUPPORTED) {
                                    HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
                                } else {
                                    HiCarCapabilityRegistry.Availability.AVAILABLE
                                },
                                evidence = "raw=${sample.rawMode}(${gearName(sample.rawMode)}) -> drivingMode=${sample.drivingMode}",
                                missingSignal = if (sample.drivingMode == ParkingReading.UNSUPPORTED) {
                                    "车机返回未知档位 raw=${sample.rawMode}"
                                } else {
                                    "无缺失（已实时读取 BYDAutoGearboxDevice 档位）"
                                },
                                stepRaw = "getGearboxAutoModeType raw=${sample.rawMode}(${gearName(sample.rawMode)})",
                                stepTranslated = "drivingMode=${sample.drivingMode}(${modeLabel(sample.drivingMode, "未知")})",
                            )
                        }
                        main.removeCallbacks(initialReport)
                        main.removeCallbacks(expire)
                        main.postDelayed(expire, READING_EXPIRE_MS)
                        update()
                    }
                }
            }
        }
        BydBootRepairController.RepairReport(if (received) AdbSwitchResult.READY else AdbSwitchResult.FAILED)
    }.access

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
        }
    }

    private fun reportUnsupportedIfNeeded() {
        if (initialFallbackSent || last != null || manual != null) return
        initialFallbackSent = true
        update(force = true, fallbackUnsupported = true)
    }

    private fun effective(fallbackUnsupported: Boolean = false): Int? =
        manual ?: reading?.current(SystemClock.elapsedRealtime(), READING_EXPIRE_MS)
            ?: if (fallbackUnsupported) ParkingReading.UNSUPPORTED else null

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
        val rawDesc = reading?.let { "getGearboxAutoModeType raw=${it.rawMode}(${gearName(it.rawMode)})" }
            ?: if (manual != null) "手动按钮(${modeLabel(manual, "自动")})" else "无车机档位(回退)"
        val translatedDesc = "drivingMode=$mode(${modeLabel(mode, "未知")})"
        if (!HiCarCapabilityRegistry.isPlugged(506)) {
            main.removeCallbacks(retry)
            Log.i(TAG, "BLOCKED(插头已拔出) module=1 type=506 $rawDesc -> payload={\"drivingMode\":$mode} ($status) 未传给手机")
            HiCarCapabilityRegistry.update(
                type = 506,
                state = if (mode == ParkingReading.UNSUPPORTED) {
                    HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
                } else {
                    HiCarCapabilityRegistry.Availability.AVAILABLE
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
            HiCarCapabilityRegistry.update(
                type = 506,
                state = HiCarCapabilityRegistry.Availability.WAITING,
                evidence = "控制通道未就绪，跳过发送 drivingMode=$mode",
                stepRaw = rawDesc,
                stepTranslated = translatedDesc,
                stepSend = "跳过（控制通道未就绪）",
            )
            return
        }
        lastTransmitted = mode
        if (retries == 0) lastAcked = null
        val rawPart = reading?.let { "rawGear=${it.rawMode}(${gearName(it.rawMode)}) -> " } ?: ""
        Log.i(TAG, "SEND module=1 type=506 ${rawPart}payload={\"drivingMode\":$mode} ($status) retry=$retries")
        HiCarCapabilityRegistry.update(
            type = 506,
            state = if (mode == ParkingReading.UNSUPPORTED) {
                HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
            } else {
                HiCarCapabilityRegistry.Availability.AVAILABLE
            },
            evidence = "SEND drivingMode=$mode ($status) retry=$retries",
            stepRaw = rawDesc,
            stepTranslated = translatedDesc,
            stepSend = "已发送 {\"drivingMode\":$mode} (retry=$retries)",
            stepAck = "等待手机 ACK...",
        )
        sender.invoke(mode)
        if (retries < MAX_RETRIES) main.postDelayed(retry, RETRY_INTERVAL_MS)
    }

    fun ack(data: ByteArray) {
        val raw = data.toString(Charsets.UTF_8).replace(Regex("[\\r\\n]+"), " ").take(200)
        val json = runCatching { JSONObject(raw) }.getOrNull()
        val code = json?.optString("errorCode")?.toIntOrNull()
        val echo = json?.takeIf { it.has("drivingMode") }?.optString("drivingMode")?.toIntOrNull()
        Log.i(TAG, "ACK module=1 type=506 payload=$raw -> errorCode=$code echo=${echo ?: "-"} ($status) retry=$retries")
        if (code == 100000 && (echo == null || echo == last)) {
            main.removeCallbacks(retry)
            lastAcked = last
            HiCarCapabilityRegistry.update(
                type = 506,
                state = if (last == ParkingReading.UNSUPPORTED) {
                    HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
                } else {
                    HiCarCapabilityRegistry.Availability.AVAILABLE
                },
                evidence = "SEND drivingMode=$last -> ACK errorCode=100000 ($status)",
                stepAck = "ACK 成功 errorCode=100000 ($raw)",
            )
        } else if (code != null && code != 100000) {
            Log.w(TAG, "ACK 非成功 errorCode=$code payload=$raw (last=$last, lastAcked=$lastAcked, $status)")
            HiCarCapabilityRegistry.update(
                type = 506,
                state = HiCarCapabilityRegistry.Availability.AVAILABLE,
                evidence = "ACK errorCode=$code payload=$raw ($status)",
                stepAck = "ACK 异常 errorCode=$code ($raw)",
            )
        }
    }

    fun stop() {
        stopped = true
        HiCarCapabilityRegistry.removePlugListener(plugListener)
        main.removeCallbacksAndMessages(null)
        send = null
        active.compareAndSet(this, null)
    }

    private fun gearName(rawMode: String): String = when (rawMode) {
        "1" -> "P档"
        "2" -> "R档"
        "3" -> "N档"
        "4" -> "D档"
        else -> "未知($rawMode)"
    }

    private fun modeLabel(mode: Int?, fallback: String): String = when (mode) {
        ParkingReading.PARKING -> "P(1)"
        ParkingReading.DRIVING -> "行车(0)"
        ParkingReading.UNSUPPORTED -> "不支持(-1)"
        else -> fallback
    }
}
