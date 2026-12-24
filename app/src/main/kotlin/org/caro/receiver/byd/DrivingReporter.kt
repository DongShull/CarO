package org.caro.receiver.byd

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.caro.receiver.BuildConfig
import org.caro.receiver.platform.log.Log
import org.caro.receiver.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.thread
import org.caro.receiver.hicar.HiCarCapabilityRegistry

/**
 * HiCar 506 行驶状态上报（drivingMode: -1=不支持, 0=行车, 1=停车）。
 * - 连接后主动上报一次，档位变化立即更新，无 ACK(errorCode=100000) 时每 1 秒重发最多 3 次；
 * - Debug 手动测试（P/行车/不支持）与自动档位探测完全解耦：即使 ADB 或档位探针失败，手动模式也直接发送 506。
 */
/**
 * 自动档位探测失败后的下一次重试延迟（纯逻辑便于单测）：
 * 普通瞬时失败沿用 10 秒；权限被拒时快速降频为 60 秒 → 5 分钟 → 本轮停止，避免每 10 秒刷一条错误日志。
 */
internal fun gearPromptDue(now: Long, after: Long, sent: Boolean) = !sent && now >= after

internal fun nextGearProbeRetryDelayMs(permissionDenied: Boolean, deniedStreak: Int): Long? = when {
    !permissionDenied -> 10_000L
    deniedStreak <= 0 -> 60_000L
    deniedStreak == 1 -> 300_000L
    else -> null
}

internal class DrivingReporter(
    private val onModeChanged: (drivingMode: Int?, plugged: Boolean) -> Unit = { _, _ -> },
) {
    companion object {
        val active = MutableStateFlow<DrivingReporter?>(null)
        private const val TAG = "CarO-506"
        /** 等待档位首帧的时间，避免冷启动误发 drivingMode=-1 让手机关闭行驶状态能力。 */
        private const val INITIAL_FALLBACK_MS = 6_000L
        private const val IN_PROCESS_POLL_MS = 400L
        private const val READING_EXPIRE_MS = 8_000L
        private const val RETRY_INTERVAL_MS = 1_000L
        private const val MAX_RETRIES = 3

        data class AckResult(
            val raw: String,
            val errorCode: Int?,
            val echoMode: Int?,
        ) {
            fun isSuccessFor(expectedMode: Int?): Boolean =
                errorCode == 100000 && (echoMode == null || echoMode == expectedMode)
        }

        internal fun parseAck(data: ByteArray): AckResult {
            val raw = data.toString(Charsets.UTF_8).replace(Regex("[\\r\\n]+"), " ").take(200)
            val code = Regex(""""errorCode"\s*:\s*"?(-?\d+)"?""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            val echo = Regex(""""drivingMode"\s*:\s*"?(-?\d+)"?""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            return AckResult(raw = raw, errorCode = code, echoMode = echo)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    @Volatile private var lastInProcessPermissionDenied = false
    private var send: ((Int, Boolean) -> Unit)? = null
    private var reading: ParkingReading? = null
    @Volatile private var manual: Int? = null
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
                    notifyMode()
                    update(force = true)
                } else {
                    main.removeCallbacks(retry)
                    notifyMode()
                    if (lastTransmitted == ParkingReading.DRIVING) {
                        val sender = send
                        if (sender != null) {
                            Log.i(TAG, "[插拔开关] 506 在行车态拔出，先发 drivingMode=-1 通知手机停止行驶状态限制再切断通道")
                            lastTransmitted = ParkingReading.UNSUPPORTED
                            lastAcked = null
                            sender.invoke(ParkingReading.UNSUPPORTED, true)
                            HiCarCapabilityRegistry.update(
                                type = 506,
                                state = HiCarCapabilityRegistry.Availability.AVAILABLE,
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
    var status by mutableStateOf("自动 · 等待档位")
        private set

    fun start(app: Context, sender: (drivingMode: Int, allowWhenUnplugged: Boolean) -> Unit) {
        if (stopped || send != null) return
        send = sender
        HiCarCapabilityRegistry.addPlugListener(plugListener)
        main.post { notifyMode() }
        if (BuildConfig.DEBUG) active.value = this
        Log.i(TAG, "连接就绪，启动 BYD 档位读取（优先进程内 BYDAutoGearboxDevice，失败回落 ADB）并准备主动上报 506（首帧宽限 ${INITIAL_FALLBACK_MS}ms，plug=${HiCarCapabilityRegistry.isPlugged(506)}）")
        // 若首次档位读数在宽限期内未到达，按官方协议主动上报 drivingMode=-1（不支持），后续读到真实档位会立刻更新。
        main.postDelayed(initialReport, INITIAL_FALLBACK_MS)
        thread(name = "CarO-Gear", isDaemon = true) {
            var promptSent = false
            var deniedStreak = 0
            while (!stopped) {
                lastInProcessPermissionDenied = false
                val inProcessWorked = runCatching { readGearInProcess(app) }.getOrElse { e ->
                    Log.w(TAG, "进程内档位读取异常(${e.javaClass.simpleName}: ${e.message})，回落本机 ADB")
                    false
                }
                if (stopped) break
                if (inProcessWorked) {
                    deniedStreak = 0
                    continue
                }
                val result = runCatching { readGearViaAdb(app) }
                if (stopped) break
                if (result.getOrNull() != AdbSwitchResult.READY) {
                    val reason = result.getOrNull()?.name ?: result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                    val permissionDenied = lastInProcessPermissionDenied || result.getOrNull() == AdbSwitchResult.NOT_APPROVED
                    val unauthorized = result.getOrNull() == AdbSwitchResult.NOT_APPROVED
                    if (unauthorized && gearPromptDue(android.os.SystemClock.elapsedRealtime(), promptAfterMs, promptSent) &&
                        HiCarCapabilityRegistry.isPlugged(506) && manual == null
                    ) {
                        promptSent = true
                        Log.i(TAG, "506 ADB 未授权，首帧宽限结束，单次请求授权并自动重读档位")
                        main.post {
                            if (!stopped) android.widget.Toast.makeText(app, "自动读取档位需要本机 ADB 授权，请确认系统提示", android.widget.Toast.LENGTH_LONG).show()
                        }
                        val access = runCatching { readGearViaAdb(app, ask = true) }.getOrNull()
                        Log.i(TAG, "506 授权后探针结果=$access")
                        if (access == AdbSwitchResult.READY) continue
                    }
                    val delayMs = if (unauthorized) {
                        if (promptSent) 30_000L else 5_000L
                    } else nextGearProbeRetryDelayMs(permissionDenied, deniedStreak)
                    deniedStreak = if (permissionDenied) deniedStreak + 1 else 0
                    val retryDesc = when {
                        delayMs == null -> "权限被拒，本轮停止自动档位探测（重新连接后重试；手动 506 测试不受影响）"
                        unauthorized -> "ADB 未授权，${delayMs / 1000} 秒后静默重探"
                        permissionDenied -> "权限被拒，${delayMs / 60_000} 分钟后重试探测（手动 506 测试不受影响）"
                        else -> "${delayMs / 1_000} 秒后重试探测"
                    }
                    Log.w(TAG, "自动档位探测不可用(进程内与ADB均失败: $reason)，$retryDesc")
                    HiCarCapabilityRegistry.update(
                        type = 506,
                        state = HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL,
                        evidence = "自动档位探测不可用($reason)",
                        missingSignal = "拿不到车机档位读数（进程内反射失败且 ADB=$reason）",
                        stepRaw = "读取失败(进程内+ADB=$reason)",
                        stepTranslated = "回退 drivingMode=-1(不支持)",
                    )
                    main.post { if (!stopped && manual == null && last == null) reportUnsupportedIfNeeded() }
                    if (delayMs == null) break
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    deniedStreak = 0
                }
            }
        }
    }

    /** 投屏进入 VideoStarted 时复核：若连接初期未拿到 506 ACK，主动补发一次当前有效档位。 */
    @Volatile private var promptAfterMs = Long.MAX_VALUE

    fun onFrameRendered() {
        if (!stopped && promptAfterMs == Long.MAX_VALUE) {
            promptAfterMs = android.os.SystemClock.elapsedRealtime() + 3500L
            Log.i(TAG, "检测到首个上屏统计窗口，506 授权宽限 3500ms")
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

    /** 优先进程内反射直读 BYDAutoGearboxDevice.getGearboxAutoModeType()（免依赖本机 ADB 授权）。 */
    private fun readGearInProcess(app: Context): Boolean {
        lastInProcessPermissionDenied = false
        val granted = app.checkSelfPermission("android.permission.BYDAUTO_GEARBOX_COMMON") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        var stage = "Class.forName(BYDAutoGearboxDevice)"
        try {
            val type = Class.forName("android.hardware.bydauto.gearbox.BYDAutoGearboxDevice", false, app.classLoader)
            stage = "lookup(getGearboxAutoModeType/isParking)"
            val modeMethod = type.methods.firstOrNull {
                it.name == "getGearboxAutoModeType" && it.parameterTypes.isEmpty()
            }
            val parkingMethod = type.methods.firstOrNull {
                it.name == "isParking" && it.parameterTypes.isEmpty() &&
                    (it.returnType == Boolean::class.javaPrimitiveType || it.returnType == Boolean::class.javaObjectType)
            } ?: runCatching {
                type.getDeclaredMethod("isParking").takeIf {
                    it.returnType == Boolean::class.javaPrimitiveType || it.returnType == Boolean::class.javaObjectType
                }?.apply { isAccessible = true }
            }.getOrNull()
            if (modeMethod == null && parkingMethod == null) {
                Log.w(TAG, "进程内 BYDAutoGearboxDevice 缺少 getGearboxAutoModeType/isParking (perm=$granted)，回落本机 ADB")
                return false
            }
            stage = "BYDAutoGearboxDevice.getInstance(Context)"
            val device = try {
                type.getMethod("getInstance", Context::class.java).invoke(null, app)
            } catch (_: java.lang.reflect.InvocationTargetException) {
                val ctor = type.getDeclaredConstructor(Context::class.java)
                ctor.isAccessible = true
                ctor.newInstance(app)
            }
            if (device == null) {
                Log.w(TAG, "进程内 BYDAutoGearboxDevice.getInstance 返回 null (perm=$granted)，回落本机 ADB")
                return false
            }
            Log.i(
                TAG,
                "进程内 BYDAutoGearboxDevice 就绪：perm(BYDAUTO_GEARBOX_COMMON)=$granted " +
                    "modeMethod=${modeMethod != null} parkingMethod=${parkingMethod != null}",
            )
            var gotValidSample = false
            var unknownStreak = 0
            while (!stopped) {
                val now = SystemClock.elapsedRealtime()
                var drivingMode = ParkingReading.UNSUPPORTED
                var raw = "?"
                if (modeMethod != null) {
                    stage = "invoke(getGearboxAutoModeType)"
                    val value = modeMethod.invoke(device)
                    if (value is Number) {
                        val gear = value.toInt()
                        raw = gear.toString()
                        drivingMode = ParkingReading.mapGearboxAutoMode(gear)
                    }
                }
                if (drivingMode == ParkingReading.UNSUPPORTED && parkingMethod != null) {
                    stage = "invoke(isParking)"
                    val parked = parkingMethod.invoke(device)
                    if (parked is Boolean) {
                        drivingMode = if (parked) ParkingReading.PARKING else ParkingReading.DRIVING
                        if (raw == "?") raw = parked.toString()
                    }
                }
                if (drivingMode == ParkingReading.UNSUPPORTED && !gotValidSample) {
                    unknownStreak++
                    if (unknownStreak >= 3) {
                        Log.w(TAG, "进程内 BYDAutoGearboxDevice 连续 $unknownStreak 次返回未知档位(raw=$raw, perm=$granted)，回落本机 ADB")
                        return false
                    }
                } else {
                    gotValidSample = true
                    unknownStreak = 0
                    onGearSample(ParkingReading(now, drivingMode, raw), "进程内BYDAutoGearboxDevice")
                }
                try {
                    Thread.sleep(IN_PROCESS_POLL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
            return gotValidSample
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            val message = cause.message.orEmpty()
            lastInProcessPermissionDenied = cause is SecurityException ||
                message.contains("permission", ignoreCase = true) ||
                message.contains("deny", ignoreCase = true)
            Log.w(
                TAG,
                "进程内读取 BYDAutoGearboxDevice 失败(stage=$stage, perm=$granted) " +
                    "${cause.javaClass.simpleName}: ${cause.message}，回落本机 ADB",
            )
            return false
        }
    }

    private fun readGearViaAdb(app: Context, ask: Boolean = false) = BydBootRepairController.runWithAdb(app, ask = ask) { client ->
        val line = StringBuilder()
        var received = false
        var apiLogged = false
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
                if (frame.isEmpty()) continue
                when {
                    frame.startsWith("GEAR_ERROR") -> Log.w(TAG, "ADB档位探针 $frame")
                    frame.startsWith("GEAR_API") -> if (!apiLogged) {
                        apiLogged = true
                        Log.i(TAG, "ADB档位探针 $frame")
                    }
                }
                val sample = ParkingReading.parse(frame)
                if (sample == null) {
                    if (!frame.startsWith("GEAR_ERROR") && !frame.startsWith("GEAR_API")) {
                        Log.w(TAG, "ADB档位探针未识别输出：$frame")
                    }
                    continue
                }
                received = true
                onGearSample(sample, "ADB档位探针")
            }
        }
        BydBootRepairController.RepairReport(if (received) AdbSwitchResult.READY else AdbSwitchResult.FAILED)
    }.access

    private fun onGearSample(sample: ParkingReading, sourceLabel: String) {
        main.post {
            if (!stopped) {
                val prev = reading
                reading = sample
                if (prev == null || prev.rawMode != sample.rawMode || prev.drivingMode != sample.drivingMode) {
                    Log.i(
                        TAG,
                        "车机档位读取($sourceLabel)：getGearboxAutoModeType raw=${sample.rawMode}(${gearName(sample.rawMode)})" +
                            " -> 翻译为 HiCar drivingMode=${sample.drivingMode}(${modeLabel(sample.drivingMode, "未知")})",
                    )
                    HiCarCapabilityRegistry.update(
                        type = 506,
                        state = if (sample.drivingMode == ParkingReading.UNSUPPORTED) {
                            HiCarCapabilityRegistry.Availability.MISSING_VEHICLE_SIGNAL
                        } else {
                            HiCarCapabilityRegistry.Availability.AVAILABLE
                        },
                        evidence = "$sourceLabel raw=${sample.rawMode}(${gearName(sample.rawMode)}) -> drivingMode=${sample.drivingMode}",
                        missingSignal = if (sample.drivingMode == ParkingReading.UNSUPPORTED) {
                            "车机返回未知档位 raw=${sample.rawMode}"
                        } else {
                            "无缺失（已实时读取 $sourceLabel 档位）"
                        },
                        stepRaw = "$sourceLabel raw=${sample.rawMode}(${gearName(sample.rawMode)})",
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
            HiCarCapabilityRegistry.update(
                type = 506,
                state = HiCarCapabilityRegistry.Availability.AVAILABLE,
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
            if (lastAcked != null && lastAcked == last) {
                // 鸿蒙 5 / HiCar 15.2 实测同一 506 报文会回两条 ACK（第 1 条 100000，第 2 条尾包 100001）；已成功确认时不再覆盖为异常。
                Log.i(TAG, "ACK 忽略已确认后的尾包 errorCode=$code payload=$raw (drivingMode=$last 已获 100000 确认)")
                return
            }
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

    private fun notifyMode() {
        if (!stopped) onModeChanged(last, HiCarCapabilityRegistry.isPlugged(506))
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
