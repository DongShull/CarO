package io.github.dongshull.caro.multidevice

import android.content.Context
import androidx.core.content.edit

/**
 * 多手机优先级与自动降级配置持久化（独立 SharedPreferences `caro_multi_device`）。
 */
internal class MultiDevicePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    var failoverTimeoutSec: Int
        get() = prefs.getInt(KEY_TIMEOUT_SEC, MultiDeviceLogic.DEFAULT_FAILOVER_TIMEOUT_SEC)
            .coerceIn(5, 60)
        set(value) = prefs.edit { putInt(KEY_TIMEOUT_SEC, value.coerceIn(5, 60)) }

    var preferConnectedBluetooth: Boolean
        get() = prefs.getBoolean(KEY_PREFER_CONNECTED_BT, true)
        set(value) = prefs.edit { putBoolean(KEY_PREFER_CONNECTED_BT, value) }

    var autoLearnPhones: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LEARN, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_LEARN, value) }

    private data class ProfileCache(val json: String?, val profiles: List<SavedPhoneProfile>)

    @Volatile
    private var profileCache: ProfileCache? = null

    var profiles: List<SavedPhoneProfile>
        get() {
            val json = prefs.getString(KEY_PROFILES_JSON, null)
            profileCache?.let { if (it.json == json) return it.profiles }
            return MultiDeviceLogic.decodeProfilesJson(json).let { profiles ->
                java.util.Collections.unmodifiableList(profiles).also { profileCache = ProfileCache(json, it) }
            }
        }
        set(value) = prefs.edit { putString(KEY_PROFILES_JSON, MultiDeviceLogic.encodeProfilesJson(value)) }

    companion object {
        private const val FILE = "caro_multi_device"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TIMEOUT_SEC = "failover_timeout_sec"
        private const val KEY_PREFER_CONNECTED_BT = "prefer_connected_bt"
        private const val KEY_AUTO_LEARN = "auto_learn_phones"
        private const val KEY_PROFILES_JSON = "profiles_json"
    }
}
