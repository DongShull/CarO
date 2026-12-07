package io.github.dongshull.caro.device

import android.content.Context
import android.content.pm.LauncherApps
import android.location.LocationManager
import android.os.Build
import android.os.Process
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.update.AppUpdater

/**
 * 设备能力探测与降级状态快照（0.3.52 改进 2 & 改进 3）：
 * 区分「未授权」与「本设备不支持」，并在非 BYD 精简固件（如 XGIMI 投影仪）上按 `Build.FINGERPRINT`
 * 持久化记忆已确认不支持的通道，避免每次启动反复静默重试与刷屏报错。
 */
internal data class DeviceCapabilitySnapshot(
    val isBydHeadUnit: Boolean,
    val hasAccessibilitySettingsPage: Boolean,
    val hasOverlaySettingsPage: Boolean,
    val locationServiceEnabled: Boolean,
    val inPrivateSpace: Boolean,
    val sentinelUnsupported: Boolean,
    val softApShellReadDenied: Boolean,
)

internal object DeviceCapabilities {
    private const val PREFS_NAME = "caro-device-capabilities"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_SENTINEL_UNSUPPORTED = "sentinel_unsupported"
    private const val KEY_SENTINEL_FAIL_COUNT = "sentinel_fail_count"
    private const val KEY_SOFTAP_READ_DENIED = "softap_read_denied"
    private const val SENTINEL_FAIL_THRESHOLD = 2

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { p ->
            val currentFp = Build.FINGERPRINT.orEmpty()
            val savedFp = p.getString(KEY_FINGERPRINT, null)
            if (savedFp != currentFp) {
                p.edit {
                    clear()
                    putString(KEY_FINGERPRINT, currentFp)
                }
            }
        }

    /** 探测当前设备一次性能力与降级记忆。 */
    fun probe(context: Context): DeviceCapabilitySnapshot {
        val app = context.applicationContext
        val p = prefs(app)
        return DeviceCapabilitySnapshot(
            isBydHeadUnit = AppUpdater.isBydHeadUnit(app),
            hasAccessibilitySettingsPage = CaroWheelKeyService.hasResolvableAccessibilitySettings(app),
            hasOverlaySettingsPage = hasResolvableOverlaySettings(app),
            locationServiceEnabled = isLocationServiceEnabled(app),
            inPrivateSpace = isInPrivateSpace(app),
            sentinelUnsupported = p.getBoolean(KEY_SENTINEL_UNSUPPORTED, false),
            softApShellReadDenied = p.getBoolean(KEY_SOFTAP_READ_DENIED, false),
        )
    }

    /** 系统定位总开关是否打开（Android 8～12 开启本地热点/Wi-Fi P2P 必需）。 */
    fun isLocationServiceEnabled(context: Context): Boolean {
        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return true
        return runCatching { LocationManagerCompat.isLocationEnabled(lm) }.getOrDefault(true)
    }

    /**
     * Android 15（API 35+）私人空间检测：
     * 当 CarO 被移入系统「私人空间（android.os.usertype.profile.PRIVATE）」时，开机广播/后台蓝牙拉起会被系统隔离暂停。
     */
    fun isInPrivateSpace(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 35) return false
        return runCatching {
            val la = context.applicationContext.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                ?: return false
            val getInfo = la.javaClass.getMethod("getLauncherUserInfo", android.os.UserHandle::class.java)
            val info = getInfo.invoke(la, Process.myUserHandle()) ?: return false
            val userType = info.javaClass.getMethod("getUserType").invoke(info) as? String ?: return false
            userType.contains("PRIVATE", ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun hasResolvableOverlaySettings(context: Context): Boolean {
        val pm = context.applicationContext.packageManager
        return listOf(
            BootStart.overlaySettingsIntent(context),
            BootStart.appDetailsIntent(context),
        ).any { intent ->
            runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)
        }
    }

    fun isSentinelUnsupported(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SENTINEL_UNSUPPORTED, false)

    /**
     * 记录一次静默哨兵注入失败：非 BYD 设备遇到 ADB_OFF/FAILED/DENIED 达到阈值后即记忆为本设备不支持，
     * 后续冷启动不再反复静默空试；用户仍可在设置页手动点「重新注入」重试。
     * 返回 true 表示本次已正式切换为「本设备不支持」态。
     */
    fun recordSentinelSilentFailure(context: Context, immediate: Boolean = false): Boolean {
        val p = prefs(context)
        val nextCount = p.getInt(KEY_SENTINEL_FAIL_COUNT, 0) + 1
        val unsupported = immediate || nextCount >= SENTINEL_FAIL_THRESHOLD
        p.edit {
            putInt(KEY_SENTINEL_FAIL_COUNT, nextCount)
            if (unsupported) putBoolean(KEY_SENTINEL_UNSUPPORTED, true)
        }
        return unsupported
    }

    fun clearSentinelUnsupported(context: Context) {
        prefs(context).edit {
            putBoolean(KEY_SENTINEL_UNSUPPORTED, false)
            putInt(KEY_SENTINEL_FAIL_COUNT, 0)
        }
    }

    fun isSoftApReadDenied(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SOFTAP_READ_DENIED, false)

    fun markSoftApReadDenied(context: Context) {
        prefs(context).edit { putBoolean(KEY_SOFTAP_READ_DENIED, true) }
    }

    fun clearSoftApReadDenied(context: Context) {
        prefs(context).edit { putBoolean(KEY_SOFTAP_READ_DENIED, false) }
    }
}
