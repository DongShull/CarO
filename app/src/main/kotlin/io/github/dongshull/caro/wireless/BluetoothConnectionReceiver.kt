package io.github.dongshull.caro.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.IntentCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.WirelessPreferences

/** 将手机经典蓝牙连上或断开的系统广播交给无线调度。 */
class BluetoothConnectionReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        val connected = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            else -> return
        }
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        // 读设备类与名称在安卓 12 起要「附近的设备」权限；没有时读不到，已记住的地址仍允许放行。
        val major = try {
            device.bluetoothClass?.majorDeviceClass
        } catch (_: SecurityException) {
            null
        }
        val address = try {
            device.address
        } catch (_: RuntimeException) {
            null
        } ?: return
        val knownPhones = WirelessPreferences(context).knownPhones
        if (!BluetoothTrigger.matches(major, address, knownPhones)) return
        val app = context.applicationContext as? CaroApp ?: return
        // 手机经典蓝牙连上时立刻触发并行预热（蓝牙MAC/身份/直连组/融合图标缓存）并放行广播（不 hold 7.5s）。
        if (connected) {
            val isKnownPhone = knownPhones.any { it.trim().equals(address.trim(), ignoreCase = true) }
            if (isKnownPhone) {
                Log.i(TAG, "ACL_CONNECTED 命中已知手机，立即启动并行预热并放行广播")
                app.ensureStartupPreProbe("手机 ACL_CONNECTED")
                app.wireless.prewarmForKnownPhone(address, "手机 ACL_CONNECTED")
            } else {
                Log.i(TAG, "ACL_CONNECTED 非已知配对手机，仅触发基础 MAC 预探测")
                app.ensureStartupPreProbe("手机 ACL_CONNECTED(未知)")
            }
        }
        app.wireless.onPhoneBluetooth(connected, address, pendingResult = null)
    }

    companion object {
        private const val TAG = "CarO-Wireless"

        /** 按设置启用或停用清单里的这个接收器。立即生效，不影响正在运行的进程。 */
        fun sync(context: Context, enabled: Boolean) {
            val component = ComponentName(context, BluetoothConnectionReceiver::class.java)
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            try {
                val pm = context.packageManager
                if (pm.getComponentEnabledSetting(component) == state) return
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                Log.i(TAG, "蓝牙连上自动连接的系统广播入口：${if (enabled) "启用" else "停用"}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "改不了蓝牙广播入口的启用状态：${e.message}")
            }
        }
    }
}

/** 「蓝牙连上自动连接」的判断（纯逻辑）。 */
object BluetoothTrigger {
    /** 蓝牙设备大类「手机」（蓝牙规范的设备类取值，与 BluetoothClass.Device.Major.PHONE 相同）。 */
    const val MAJOR_PHONE = 0x0200

    /** 连上的是不是手机；读不到设备类时不算。 */
    fun isPhone(majorDeviceClass: Int?): Boolean = majorDeviceClass == MAJOR_PHONE

    /** 认设备类为手机，或属于已经用无线连成功过的手机地址（防部分手机初次 ACL 广播时 CoD 未就绪漏触发）。 */
    fun matches(majorDeviceClass: Int?, address: String?, knownPhones: Set<String>): Boolean =
        isPhone(majorDeviceClass) || (address != null && knownPhones.any { it.equals(address.trim(), ignoreCase = true) })

    /** 要不要听手机蓝牙连上：「自动连接手机」或「蓝牙触发静默运行」任一开着、且没开「只用数据线连接」。 */
    fun listens(
        connectOnBluetooth: Boolean,
        wiredOnly: Boolean,
        bluetoothSilentMode: Boolean = false,
    ): Boolean = (connectOnBluetooth || bluetoothSilentMode) && !wiredOnly
}
