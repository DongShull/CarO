package io.github.dongshull.caro.wifi

import android.net.wifi.WifiConfiguration
import android.os.Build
import io.github.dongshull.caro.platform.wifi.WifiBand

/** 同一套配置解释与校验供应用侧和已授权的 shell 小程序调用。 */
@Suppress("DEPRECATION")
internal object SystemHotspotConfig {
    class Saved(
        val ssid: String?,
        val passphrase: String?,
        val secured: Boolean?,
        val band: WifiBand?,
        val securityType: String? = null,
        val bssid: String? = null,
        val channel: Int? = null,
    )

    fun read(manager: Any): Saved? {
        val api = reader(manager)
        val config = api.invoke(manager) ?: return null
        return parseConfig(config)
    }

    /** 第 1 路：显式调用 legacy `getWifiApConfiguration`（Android 6-10 主路）。 */
    fun readLegacyWifiApConfiguration(manager: Any): Saved? {
        val api = manager.javaClass.getMethod("getWifiApConfiguration").apply { isAccessible = true }
        val config = api.invoke(manager) ?: return null
        return parseConfig(config)
    }

    /** 第 4 路：显式调用 Android 11+ `getSoftApConfiguration`。 */
    fun readModernSoftApConfiguration(manager: Any): Saved? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) throw NoSuchMethodException("requires API 30+")
        val api = manager.javaClass.getMethod("getSoftApConfiguration").apply { isAccessible = true }
        val config = api.invoke(manager) ?: return null
        return parseConfig(config)
    }

    private fun parseConfig(config: Any): Saved? {
        if (config is WifiConfiguration) {
            val band = optional { config.javaClass.getField("apBand").getInt(config) }
            val channel = optional { config.javaClass.getField("apChannel").getInt(config) }?.takeIf { it > 0 }
            val ssid = config.SSID?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() }
            val passphrase = config.preSharedKey?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() }
            val secured = !config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)
            if (ssid.isNullOrBlank() && passphrase.isNullOrBlank() && !secured) return null
            val securityType = when {
                config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE) -> "OPEN"
                config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK) -> "WPA2_PSK"
                config.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) -> "WPA_PSK"
                secured -> "WPA_PSK"
                else -> "OPEN"
            }
            val bssid = config.BSSID?.trim()?.takeIf { it.isNotEmpty() }
            return Saved(
                ssid = ssid,
                passphrase = passphrase,
                secured = secured,
                band = when (band) { 0 -> WifiBand.GHZ_2; 1 -> WifiBand.GHZ_5; else -> null },
                securityType = securityType,
                bssid = bssid,
                channel = channel,
            )
        }
        val ssid = (optional {
            val value = config.javaClass.getMethod("getWifiSsid").invoke(config) ?: return@optional null
            (value.javaClass.getMethod("getBytes").invoke(value) as? ByteArray)?.toString(Charsets.UTF_8)
        } ?: optional { config.javaClass.getMethod("getSsid").invoke(config) as? String })?.takeIf { it.isNotEmpty() }
        val password = (config.javaClass.getMethod("getPassphrase").invoke(config) as? String)?.takeIf { it.isNotEmpty() }
        val security = optional { config.javaClass.getMethod("getSecurityType").invoke(config) as? Int }
        val secured = security?.let { it != 0 }
        if (ssid.isNullOrBlank() && password.isNullOrBlank() && secured != true) return null
        val mask = optional { config.javaClass.getMethod("getBand").invoke(config) as? Int }
        val securityType = when (security) {
            0 -> "OPEN"
            1 -> "WPA2_PSK"
            2 -> "WPA3_SAE_TRANSITION"
            3 -> "WPA3_SAE"
            4 -> "WPA3_OWE_TRANSITION"
            5 -> "WPA3_OWE"
            null -> null
            else -> "TYPE_$security"
        }
        val bssid = optional { config.javaClass.getMethod("getBssid").invoke(config)?.toString() }?.trim()?.takeIf { it.isNotEmpty() }
        val channel = optional { config.javaClass.getMethod("getChannel").invoke(config) as? Int }?.takeIf { it > 0 }
        return Saved(
            ssid = ssid,
            passphrase = password,
            secured = secured,
            band = when (mask) { 1 -> WifiBand.GHZ_2; 2 -> WifiBand.GHZ_5; else -> null },
            securityType = securityType,
            bssid = bssid,
            channel = channel,
        )
    }

    fun active(manager: Any): Boolean? {
        val state = manager.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.name in setOf("getWifiApState", "getWifiApEnabledState")
        }
        if (state != null) return when (state.invoke(manager) as? Int) {
            11 -> false
            12, 13 -> true
            else -> null
        }
        return manager.javaClass.getMethod("isWifiApEnabled").invoke(manager) as? Boolean
    }

    /** 在同一个 shell 进程内再检查一次状态和保存配置，再尝试写入。 */
    fun writeDefaultIfAbsent(manager: Any): Boolean {
        if (active(manager) != false || read(manager) != null) return false
        val config: Any
        val setter: String
        if (reader(manager).name == "getSoftApConfiguration") {
            val type = Class.forName("android.net.wifi.SoftApConfiguration")
            val builderType = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = builderType.getConstructor().newInstance()
            builderType.getMethod("setSsid", String::class.java).invoke(builder, "CarO")
            val wpa2 = type.getField("SECURITY_TYPE_WPA2_PSK").getInt(null)
            builderType.getMethod("setPassphrase", String::class.java, Int::class.javaPrimitiveType)
                .invoke(builder, HostHotspotPolicy.DEFAULT_PASSWORD, wpa2)
            config = builderType.getMethod("build").invoke(builder)
            setter = "setSoftApConfiguration"
        } else {
            config = WifiConfiguration().apply {
                SSID = "CarO"
                preSharedKey = HostHotspotPolicy.DEFAULT_PASSWORD
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA2_PSK)
            }
            setter = "setWifiApConfiguration"
        }
        val method = manager.javaClass.methods.firstOrNull {
            val types = it.parameterTypes
            it.name == setter && types.getOrNull(0)?.isInstance(config) == true &&
                (types.size == 1 || (types.size == 2 && types[1] == String::class.java))
        } ?: return false
        method.isAccessible = true
        if (method.parameterCount == 1) return method.invoke(manager, config) == true
        return method.invoke(manager, config, "com.android.shell") == true
    }

    private fun reader(manager: Any): java.lang.reflect.Method {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val modern = manager.javaClass.methods.firstOrNull { it.name == "getSoftApConfiguration" && it.parameterCount == 0 }
            if (modern != null) return modern.apply { isAccessible = true }
        }
        return manager.javaClass.getMethod("getWifiApConfiguration").apply { isAccessible = true }
    }

    private inline fun <T> optional(read: () -> T): T? = runCatching(read).getOrNull()
}
