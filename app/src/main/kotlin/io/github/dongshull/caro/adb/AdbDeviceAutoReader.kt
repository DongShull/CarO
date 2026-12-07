package io.github.dongshull.caro.adb

import android.content.Context
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 车机真实蓝牙 MAC 与自带热点配置（SSID / 密码 / 频段）全自动读取器：
 * - 优先零授权应用侧探测（[DeviceInfo]），失败时无缝回退本机网络 ADB（`com.android.shell` UID 2000）特权通道；
 * - 蓝牙硬件 MAC 读到一次即永久持久化缓存（重启/关 ADB 仍免填），并实时推送 [DeviceInfo.bluetoothAddressFlow]；
 * - 热点凭据全程仅在内存流转并直接写入私有 [WirelessPreferences]，严禁输出至日志；同步刷新 [hotspotSyncTick] 驱动设置页更新。
 */
internal object AdbDeviceAutoReader {
    private const val TAG = "CarO-AutoConfig"

    private val mutableHotspotSyncTick = MutableStateFlow(0)

    /** 每次自动同步写入车机热点配置后自增，供设置页监听刷新输入框与摘要。 */
    val hotspotSyncTick: StateFlow<Int> = mutableHotspotSyncTick.asStateFlow()

    enum class Outcome {
        FOUND,
        ADB_OFF,
        NOT_APPROVED,
        DENIED,
        UNAVAILABLE,
    }

    data class BluetoothReadResult(val outcome: Outcome, val address: String? = null)
    data class HotspotReadResult(val outcome: Outcome, val config: SoftApAutoConfig? = null)

    /**
     * 在后台线程同步探测车机真实蓝牙 MAC：
     * 1. 先走应用侧与持久缓存 [DeviceInfo.systemBluetoothAddress]；
     * 2. 若仍为 null 且本机网络 ADB 已授权，依次执行 `settings get secure bluetooth_address` + `dumpsys bluetooth_manager`
     *    与 `DeviceAdbReadMain bt`（支持 Android 12–15 `AttributionSource`），成功即永久缓存。
     */
    fun probeBluetoothAddressSync(context: Context, reason: String): BluetoothReadResult {
        val app = context.applicationContext
        DeviceInfo.systemBluetoothAddress(app)?.let {
            return BluetoothReadResult(Outcome.FOUND, it)
        }
        val adb = (app as? CaroApp)?.localAdbManager ?: return BluetoothReadResult(Outcome.UNAVAILABLE)

        // 通道 A：单次轻量 shell 探测（settings + dumpsys 头部）
        val (shellRes, shellOut) = adb.runSilentShellSync(
            AdbDeviceAutoReaderPolicy.buildBluetoothShellProbeCommand(),
            "自动读取蓝牙地址/$reason",
        )
        if (shellRes == AdbSwitchResult.ADB_OFF) return BluetoothReadResult(Outcome.ADB_OFF)
        if (shellRes == AdbSwitchResult.NOT_APPROVED) return BluetoothReadResult(Outcome.NOT_APPROVED)
        if (shellRes == AdbSwitchResult.DONE) {
            AdbDeviceAutoReaderPolicy.parseBluetoothAddressFromShell(shellOut)?.let { mac ->
                val saved = DeviceInfo.cacheDetectedBluetoothAddress(app, mac) ?: mac
                Log.i(TAG, "已通过本机 ADB shell 自动读取并永久缓存车机蓝牙地址（$reason）")
                return BluetoothReadResult(Outcome.FOUND, saved)
            }
        }

        // 通道 B：Android 12–15 dumpsys 脱敏时改用 app_process 携带 shell AttributionSource 直调 IBluetoothManager
        val apkPath = app.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) return BluetoothReadResult(Outcome.UNAVAILABLE)
        val (procRes, procOut) = adb.runSilentShellSync(
            AdbDeviceAutoReaderPolicy.buildAppProcessCommand(apkPath, DeviceAdbReadMain.CMD_BT),
            "自动读取蓝牙地址(app_process)/$reason",
        )
        if (procRes == AdbSwitchResult.ADB_OFF) return BluetoothReadResult(Outcome.ADB_OFF)
        if (procRes == AdbSwitchResult.NOT_APPROVED) return BluetoothReadResult(Outcome.NOT_APPROVED)
        if (procRes == AdbSwitchResult.DONE) {
            AdbDeviceAutoReaderPolicy.parseDeviceReadBtLine(procOut)?.let { mac ->
                val saved = DeviceInfo.cacheDetectedBluetoothAddress(app, mac) ?: mac
                Log.i(TAG, "已通过本机 ADB IBluetoothManager 自动读取并永久缓存车机蓝牙地址（$reason）")
                return BluetoothReadResult(Outcome.FOUND, saved)
            }
            if (AdbDeviceAutoReaderPolicy.isDenied(procOut)) {
                Log.w(TAG, "车机系统拒绝 shell 读取蓝牙地址（$reason）")
                return BluetoothReadResult(Outcome.DENIED)
            }
        }
        return BluetoothReadResult(Outcome.UNAVAILABLE)
    }

    /**
     * 在后台线程同步读取车机系统已保存的热点名称/密码/频段，并在读取成功时自动写入 [WirelessPreferences]：
     * 1. 先尝试无 ADB 反射 [DeviceInfo.readCarHotspotWithoutAdb]；
     * 2. 若本设备此前已被系统安全策略明确拒绝（[DeviceCapabilities.isSoftApReadDenied]）且非用户手动重试（[forceRetry]=false），
     *    直接返回 [Outcome.DENIED] 不再反复空试与刷屏；
     * 3. 否则经本机 ADB 运行 `DeviceAdbReadMain softap` 读取 `SoftApConfiguration` / `WifiConfiguration`，全程不写凭据至日志。
     */
    fun probeCarHotspotSync(
        context: Context,
        reason: String,
        overwriteExisting: Boolean = true,
        forceRetry: Boolean = false,
    ): HotspotReadResult {
        val app = context.applicationContext
        DeviceInfo.readCarHotspotWithoutAdb(app)?.let { cfg ->
            io.github.dongshull.caro.device.DeviceCapabilities.clearSoftApReadDenied(app)
            applyHotspotConfig(app, cfg, overwriteExisting)
            Log.i(TAG, "已通过系统接口自动读取车机热点配置（$reason，$cfg）")
            return HotspotReadResult(Outcome.FOUND, cfg)
        }
        if (!forceRetry && io.github.dongshull.caro.device.DeviceCapabilities.isSoftApReadDenied(app)) {
            return HotspotReadResult(Outcome.DENIED)
        }
        val adb = (app as? CaroApp)?.localAdbManager ?: return HotspotReadResult(Outcome.UNAVAILABLE)
        val apkPath = app.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) return HotspotReadResult(Outcome.UNAVAILABLE)

        val (res, out) = adb.runSilentShellSync(
            AdbDeviceAutoReaderPolicy.buildAppProcessCommand(apkPath, DeviceAdbReadMain.CMD_SOFTAP),
            "自动读取车机热点配置/$reason",
        )
        if (res == AdbSwitchResult.ADB_OFF) return HotspotReadResult(Outcome.ADB_OFF)
        if (res == AdbSwitchResult.NOT_APPROVED) return HotspotReadResult(Outcome.NOT_APPROVED)
        if (res == AdbSwitchResult.DONE) {
            val cfg = AdbDeviceAutoReaderPolicy.parseDeviceReadSoftApLine(out)
            if (cfg != null) {
                io.github.dongshull.caro.device.DeviceCapabilities.clearSoftApReadDenied(app)
                applyHotspotConfig(app, cfg, overwriteExisting)
                Log.i(TAG, "已通过本机 ADB 自动读取并同步车机热点配置（$reason，$cfg）")
                return HotspotReadResult(Outcome.FOUND, cfg)
            }
            if (AdbDeviceAutoReaderPolicy.isDenied(out)) {
                io.github.dongshull.caro.device.DeviceCapabilities.markSoftApReadDenied(app)
                Log.w(TAG, "车机系统拒绝 shell 读取系统热点配置（$reason），已记为本设备不支持，不再静默重试")
                return HotspotReadResult(Outcome.DENIED)
            }
        }
        return HotspotReadResult(Outcome.UNAVAILABLE)
    }

    /** 在本机 ADB 已授权后于后台顺手补齐缺失的蓝牙 MAC 与车机自带热点配置（静默不弹框）。 */
    fun syncMissingConfigsSilently(context: Context, reason: String) {
        val app = context.applicationContext
        if (DeviceInfo.systemBluetoothAddress(app) == null) {
            runCatching { probeBluetoothAddressSync(app, reason) }
        }
        val wirelessPrefs = WirelessPreferences(app)
        val hotspotMissing = wirelessPrefs.carHotspotName.isBlank() || wirelessPrefs.carHotspotPassword.isBlank()
        if (wirelessPrefs.carHotspot && hotspotMissing) {
            runCatching {
                probeCarHotspotSync(
                    context = app,
                    reason = reason,
                    overwriteExisting = false,
                )
            }
        }
    }

    private fun applyHotspotConfig(app: Context, cfg: SoftApAutoConfig, overwriteExisting: Boolean) {
        val prefs = WirelessPreferences(app)
        val nameWasBlank = prefs.carHotspotName.isBlank()
        var changed = false
        if (overwriteExisting || nameWasBlank) {
            if (prefs.carHotspotName != cfg.ssid) {
                prefs.carHotspotName = cfg.ssid
                changed = true
            }
        }
        if (cfg.passphrase.isNotEmpty() && (overwriteExisting || prefs.carHotspotPassword.isBlank())) {
            if (prefs.carHotspotPassword != cfg.passphrase) {
                prefs.carHotspotPassword = cfg.passphrase
                changed = true
            }
        }
        if (overwriteExisting || nameWasBlank) {
            if (prefs.carHotspotFiveGhz != cfg.fiveGhz) {
                prefs.carHotspotFiveGhz = cfg.fiveGhz
                changed = true
            }
        }
        if (changed) {
            mutableHotspotSyncTick.update { it + 1 }
        }
    }
}
