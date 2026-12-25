package org.caro.receiver.byd

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.VehicleSignalListener
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleSignalsSnapshot
import org.caro.receiver.wifi.AdbSwitchResult
import kotlin.concurrent.thread

/** 档位探针要不要向车主要 ADB 授权（纯逻辑便于单测）：只请求一次，且要过了首帧宽限期。 */
internal fun gearPromptDue(now: Long, after: Long, sent: Boolean) = !sent && now >= after

/**
 * 自动档位探测失败后的下一次重试延迟（纯逻辑便于单测）：
 * 普通瞬时失败沿用 10 秒；权限被拒时快速降频为 60 秒 → 5 分钟 → 本轮停止，避免每 10 秒刷一条错误日志。
 */
internal fun nextGearProbeRetryDelayMs(permissionDenied: Boolean, deniedStreak: Int): Long? = when {
    !permissionDenied -> 10_000L
    deniedStreak <= 0 -> 60_000L
    deniedStreak == 1 -> 300_000L
    else -> null
}

/**
 * 比亚迪车辆信号源（契约第 5 组）：
 * - 档位：每个订阅者一条自己的探针线程（与原先每条投屏连接一个档位探针一致），优先进程内反射直读
 *   `BYDAutoGearboxDevice`，失败回落本机 ADB 档位探针；拿不到就是 [org.caro.receiver.vehicle.api.Gear.UNKNOWN]，不编造；
 * - 驻车 / 车速 / 昼夜：比亚迪这代车机接口未接入，如实报未知；
 * - 协议下发的车辆数据报文里暂未解析的那部分，交给 [BydDeviceProbe] 探测与记日志。
 *
 * 这里只产出中性读数，不认识任何协议：翻译成某个协议的行驶状态、按协议上报都由协议手指做。
 */
internal class BydGearSignals(private val app: Context) : VehicleSignals {
    @Volatile
    private var latest: VehicleSignalsSnapshot = VehicleSignalsSnapshot()

    /** 当前探针；由订阅创建、取消订阅时停掉。 */
    @Volatile
    private var probe: BydGearProbe? = null

    /** 订阅方登记的「现在可不可以请求 ADB 授权」；订阅创建探针时一起带过去，避免先登记后订阅丢条件。 */
    @Volatile
    private var authorizationWanted: () -> Boolean = { false }

    override val available: Boolean get() = true

    override fun snapshot(): VehicleSignalsSnapshot = latest

    override fun subscribe(listener: VehicleSignalListener): () -> Unit {
        // 订阅方从零开始：不保留上一次订阅的旧读数。
        latest = VehicleSignalsSnapshot()
        val current = BydGearProbe(app, listener) { latest = it }
        current.authorizationWanted = authorizationWanted
        probe = current
        current.start()
        return {
            current.stop()
            if (probe === current) probe = null
        }
    }

    override fun setAuthorizationWanted(wanted: () -> Boolean) {
        authorizationWanted = wanted
        probe?.authorizationWanted = wanted
    }

    override fun onProjectionVisible() {
        probe?.onProjectionVisible()
    }

    override fun onVehicleData(module: Long, type: Int, data: ByteArray, label: String, reply: String?) {
        BydDeviceProbe.deviceData(module, type, data, label, reply)
    }

    fun teardown() {
        probe?.stop()
        probe = null
        latest = VehicleSignalsSnapshot()
    }
}

/** 一条档位探针线程：进程内反射直读，失败回落 ADB；探针节奏、退避与授权提示都在这里。 */
private class BydGearProbe(
    private val app: Context,
    private val listener: VehicleSignalListener,
    private val onSnapshot: (VehicleSignalsSnapshot) -> Unit,
) {
    @Volatile
    private var stopped = false

    @Volatile
    private var lastInProcessPermissionDenied = false

    /** 现在可不可以为读档位向车主要授权；由订阅方登记，没登记一律不弹。 */
    @Volatile
    var authorizationWanted: () -> Boolean = { false }

    /** 可以请求授权的最早时刻（elapsedRealtime）；首帧上屏前不请求。 */
    @Volatile
    private var promptAfterMs = Long.MAX_VALUE

    /** 首帧上屏后再等 [PROJECTION_GRACE_MS] 才允许请求授权。 */
    fun onProjectionVisible() {
        if (!stopped && promptAfterMs == Long.MAX_VALUE) {
            promptAfterMs = SystemClock.elapsedRealtime() + PROJECTION_GRACE_MS
        }
    }

    fun stop() {
        stopped = true
    }

    fun start() {
        thread(name = "CarO-Gear", isDaemon = true) {
            var promptSent = false
            var deniedStreak = 0
            while (!stopped) {
                lastInProcessPermissionDenied = false
                val inProcessWorked = runCatching { readGearInProcess() }.getOrElse { e ->
                    Log.w(TAG, "进程内档位读取异常(${e.javaClass.simpleName}: ${e.message})，回落本机 ADB")
                    false
                }
                if (stopped) break
                if (inProcessWorked) {
                    deniedStreak = 0
                    continue
                }
                val result = runCatching { readGearViaAdb(ask = false) }
                if (stopped) break
                if (result.getOrNull() != AdbSwitchResult.READY) {
                    val reason = result.getOrNull()?.name ?: result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "null"
                    val permissionDenied = lastInProcessPermissionDenied || result.getOrNull() == AdbSwitchResult.NOT_APPROVED
                    val unauthorized = result.getOrNull() == AdbSwitchResult.NOT_APPROVED
                    if (unauthorized && gearPromptDue(SystemClock.elapsedRealtime(), promptAfterMs, promptSent) && authorizationWanted()) {
                        promptSent = true
                        Log.i(TAG, "506 ADB 未授权，首帧宽限结束，单次请求授权并自动重读档位")
                        android.os.Handler(app.mainLooper).post {
                            if (!stopped) android.widget.Toast.makeText(app, "自动读取档位需要本机 ADB 授权，请确认系统提示", android.widget.Toast.LENGTH_LONG).show()
                        }
                        val access = runCatching { readGearViaAdb(ask = true) }.getOrNull()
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
                    listener.onUnavailable(reason)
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

    /** 优先进程内反射直读 BYDAutoGearboxDevice.getGearboxAutoModeType()（免依赖本机 ADB 授权）。 */
    private fun readGearInProcess(): Boolean {
        lastInProcessPermissionDenied = false
        val granted = app.checkSelfPermission("android.permission.BYDAUTO_GEARBOX_COMMON") ==
            PackageManager.PERMISSION_GRANTED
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
                var gear = org.caro.receiver.vehicle.api.Gear.UNKNOWN
                var raw = "?"
                if (modeMethod != null) {
                    stage = "invoke(getGearboxAutoModeType)"
                    val value = modeMethod.invoke(device)
                    if (value is Number) {
                        val gearValue = value.toInt()
                        raw = gearValue.toString()
                        gear = ParkingReading.mapGearboxAutoMode(gearValue)
                    }
                }
                if (gear == org.caro.receiver.vehicle.api.Gear.UNKNOWN && parkingMethod != null) {
                    stage = "invoke(isParking)"
                    val parked = parkingMethod.invoke(device)
                    if (parked is Boolean) {
                        gear = if (parked) org.caro.receiver.vehicle.api.Gear.PARK else org.caro.receiver.vehicle.api.Gear.DRIVE
                        if (raw == "?") raw = parked.toString()
                    }
                }
                if (gear == org.caro.receiver.vehicle.api.Gear.UNKNOWN && !gotValidSample) {
                    unknownStreak++
                    if (unknownStreak >= 3) {
                        Log.w(TAG, "进程内 BYDAutoGearboxDevice 连续 $unknownStreak 次返回未知档位(raw=$raw, perm=$granted)，回落本机 ADB")
                        return false
                    }
                } else {
                    gotValidSample = true
                    unknownStreak = 0
                    emit(now, gear, raw, "进程内BYDAutoGearboxDevice")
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

    private fun readGearViaAdb(ask: Boolean = false) = BydBootRepairController.runWithAdb(app, ask = ask) { client ->
        val line = StringBuilder()
        var received = false
        var apiLogged = false
        val apk = app.applicationInfo.sourceDir
        client.stream("CLASSPATH='$apk' app_process /system/bin ${BydGearProbeMain::class.java.name}") { chunk ->
            if (stopped) throw InterruptedException()
            for (c in chunk) {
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
                emit(sample.at, sample.gear, sample.rawMode, "ADB档位探针")
            }
        }
        BydBootRepairController.RepairReport(if (received) AdbSwitchResult.READY else AdbSwitchResult.FAILED)
    }.access

    private fun emit(at: Long, gear: org.caro.receiver.vehicle.api.Gear, raw: String, sourceLabel: String) {
        val snapshot = VehicleSignalsSnapshot(
            gear = gear,
            gearRaw = raw,
            sampledAtMillis = at,
            gearLabel = ParkingReading.label(raw),
            source = sourceLabel,
        )
        onSnapshot(snapshot)
        listener.onSample(snapshot)
    }

    private companion object {
        private const val TAG = "CarO-506"
        private const val IN_PROCESS_POLL_MS = 400L
        private const val PROJECTION_GRACE_MS = 3_500L
    }
}
