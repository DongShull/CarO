package io.github.dongshull.caro.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import io.github.dongshull.caro.adb.SoftApAutoConfig
import io.github.dongshull.caro.platform.media.DisplayRefreshRate
import io.github.dongshull.caro.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** 从系统读车机的蓝牙地址属性、热点配置和屏幕参数。 */
internal object DeviceInfo {

    private val systemPropertiesGet: java.lang.reflect.Method? by lazy { findSystemPropertiesGet() }

    @SuppressLint("PrivateApi")
    private fun findSystemPropertiesGet(): java.lang.reflect.Method? = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    @Volatile
    private var cachedBluetoothAddress: String? = null

    private val mutableBluetoothAddress = MutableStateFlow<String?>(null)

    /** 实时发布已探测到的车机系统蓝牙地址（含本机 ADB 自动读取结果），供设置页与车机信息卡即时刷新。 */
    val bluetoothAddressFlow: StateFlow<String?> = mutableBluetoothAddress.asStateFlow()

    /**
     * 按以下来源依次读取车机真实蓝牙 MAC（自动过滤 `02:00:00:00:00:00` / 全 0 / 全 F 占位值）：
     * 1. 常见车机与芯片平台系统属性 [BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]；
     * 2. `Settings.Secure.getString(resolver, "bluetooth_address")`（兼容安卓 6～7 及部分开放该项的安卓 8～10 车机）；
     * 3. `BluetoothAdapter.getAddress()`（部分放开白名单的定制车机 ROM 可直接返回真地址）；
     * 4. 反射 `BluetoothAdapter.mService.getAddress()` 与 `/sys/class/bluetooth/hci0/address`（兼容部分老/后装车机 ROM）；
     * 5. 此前经本机网络 ADB 自动探测并永久缓存到 [AppSettings.autoBluetoothAddress] 的硬件地址。
     *
     * 若以上均未拿到，则返回 null；只要本机网络 ADB 授权通过，[io.github.dongshull.caro.adb.AdbDeviceAutoReader]
     * 会自动经 shell 特权通道读取芯片真实 MAC 并回调 [cacheDetectedBluetoothAddress] 永久缓存。
     */
    fun systemBluetoothAddress(context: Context? = null): String? {
        cachedBluetoothAddress?.let { return it }
        readFromSystemProperties()?.let {
            rememberAddress(it)
            return it
        }
        if (context != null) {
            readFromSecureSettings(context)?.let {
                rememberAddress(it)
                return it
            }
            readFromBluetoothAdapter(context)?.let {
                rememberAddress(it)
                return it
            }
            readFromBluetoothServiceReflection(context)?.let {
                rememberAddress(it)
                return it
            }
            readFromSysfs()?.let {
                rememberAddress(it)
                return it
            }
            readFromPersistedCache(context)?.let {
                rememberAddress(it)
                return it
            }
        }
        return null
    }

    /** 将本机 ADB 自动读取到的真实车机蓝牙地址写入内存缓存与磁盘永久缓存，并通知界面即时刷新。 */
    fun cacheDetectedBluetoothAddress(context: Context, rawAddress: String): String? {
        val normalized = BluetoothAddressPolicy.normalize(rawAddress) ?: return null
        rememberAddress(normalized)
        runCatching { AppSettings(context.applicationContext).autoBluetoothAddress = normalized }
        return normalized
    }

    /**
     * 尝试无 ADB 读取车机系统已保存的热点名称/密码/频段（反射 `WifiManager.getWifiApConfiguration()`）：
     * 兼容部分未收紧权限的 Android 6～9 定制车机；标准 Android 8+ 抛 `SecurityException` 时静默返回 null，
     * 交由本机 ADB 特权通道读取。
     */
    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun readCarHotspotWithoutAdb(context: Context): SoftApAutoConfig? {
        return try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            val method = wifi.javaClass.getMethod("getWifiApConfiguration")
            val cfg = method.invoke(wifi) ?: return null
            val rawSsid = runCatching { cfg.javaClass.getField("SSID").get(cfg) as? String }.getOrNull().orEmpty()
            val ssid = stripSurroundingQuotes(rawSsid)
            if (ssid.isBlank()) return null
            val pass = runCatching { cfg.javaClass.getField("preSharedKey").get(cfg) as? String }.getOrNull().orEmpty()
            val apBand = runCatching { cfg.javaClass.getField("apBand").getInt(cfg) }.getOrDefault(1)
            val fiveGhz = apBand != 0
            SoftApAutoConfig(ssid = ssid, passphrase = pass, fiveGhz = fiveGhz)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun rememberAddress(address: String) {
        cachedBluetoothAddress = address
        mutableBluetoothAddress.value = address
    }

    private fun readFromPersistedCache(context: Context): String? = try {
        BluetoothAddressPolicy.normalize(AppSettings(context.applicationContext).autoBluetoothAddress)
    } catch (_: RuntimeException) {
        null
    }

    private fun readFromSystemProperties(): String? {
        val get = systemPropertiesGet ?: return null
        return try {
            for (key in BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS) {
                val raw = get.invoke(null, key) as? String ?: continue
                val valid = BluetoothAddressPolicy.normalize(raw)
                if (valid != null) return valid
            }
            null
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun readFromSecureSettings(context: Context): String? = try {
        val raw = Settings.Secure.getString(context.applicationContext.contentResolver, "bluetooth_address")
        BluetoothAddressPolicy.normalize(raw)
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    @SuppressLint("HardwareIds", "MissingPermission")
    private fun readFromBluetoothAdapter(context: Context): String? = try {
        val manager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        BluetoothAddressPolicy.normalize(manager?.adapter?.address)
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    @SuppressLint("DiscouragedPrivateApi", "PrivateApi")
    private fun readFromBluetoothServiceReflection(context: Context): String? {
        return try {
            val manager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: return null
            val field = BluetoothAdapter::class.java.getDeclaredField("mService").apply { isAccessible = true }
            val service = field.get(adapter) ?: return null
            val method = service.javaClass.getMethod("getAddress")
            BluetoothAddressPolicy.normalize(method.invoke(service) as? String)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun readFromSysfs(): String? = try {
        val file = File("/sys/class/bluetooth/hci0/address")
        if (file.isFile && file.canRead()) {
            BluetoothAddressPolicy.normalize(file.readText())
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }

    private fun stripSurroundingQuotes(text: String): String {
        val trimmed = text.trim()
        return if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 在安卓 12 被标为过时（新接口要界面 Context），但仍然返回整块屏幕的实际像素，
            // 应用 Context 上也能用。
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }
}
