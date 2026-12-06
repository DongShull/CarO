package io.github.dongshull.caro.connection

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import io.github.dongshull.caro.platform.media.DisplayRefreshRate

/** 从系统读车机的蓝牙地址属性和屏幕参数。 */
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

    /**
     * 按以下合规来源依次读取车机真实蓝牙 MAC（自动过滤 `02:00:00:00:00:00` / 全 0 / 全 F 占位值）：
     * 1. 常见车机与芯片平台系统属性 [BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS]；
     * 2. `Settings.Secure.getString(resolver, "bluetooth_address")`（兼容安卓 6～7 及部分开放该项的安卓 8～10 车机）；
     * 3. `BluetoothAdapter.getAddress()`（原生安卓 6+ 返回占位值会被过滤，但部分放开白名单的定制车机 ROM 可直接返回真地址）。
     *
     * 在严格执行 `LOCAL_MAC_ADDRESS` 限制的安卓 11+ 标准系统上三项均可能不可用，此时返回 null 并由设置页引导查看系统信息后手填。
     */
    fun systemBluetoothAddress(context: Context? = null): String? {
        cachedBluetoothAddress?.let { return it }
        readFromSystemProperties()?.let {
            cachedBluetoothAddress = it
            return it
        }
        if (context != null) {
            readFromSecureSettings(context)?.let {
                cachedBluetoothAddress = it
                return it
            }
            readFromBluetoothAdapter(context)?.let {
                cachedBluetoothAddress = it
                return it
            }
        }
        return null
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
