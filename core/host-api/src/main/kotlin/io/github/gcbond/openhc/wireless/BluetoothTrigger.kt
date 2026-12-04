package io.github.gcbond.openhc.wireless

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.gcbond.openhc.host.CarOHostLocator
import io.github.gcbond.openhc.platform.log.Log

/** 「蓝牙连上自动连接」的判断与广播开关同步工具（纯逻辑 + 组件启停）。 */
object BluetoothTrigger {
    private const val TAG = "OpenHC-Wireless"

    /** 蓝牙设备大类「手机」（与 BluetoothClass.Device.Major.PHONE 相同）。 */
    const val MAJOR_PHONE = 0x0200

    /** 连上的是不是手机；读不到设备类时不算。 */
    fun isPhone(majorDeviceClass: Int?): Boolean = majorDeviceClass == MAJOR_PHONE

    /** 认设备类为手机，或属于已经用无线连成功过的手机地址。 */
    fun matches(majorDeviceClass: Int?, address: String?, knownPhones: Set<String>): Boolean =
        isPhone(majorDeviceClass) || (address != null && knownPhones.any { it.equals(address.trim(), ignoreCase = true) })

    /** 要不要听手机蓝牙连上：开关开着、没开「只用数据线连接」。 */
    fun listens(connectOnBluetooth: Boolean, wiredOnly: Boolean): Boolean = connectOnBluetooth && !wiredOnly

    /** 按设置启用或停用主壳清单里的蓝牙连接广播接收器。立即生效，不影响正在运行的进程。 */
    fun syncReceiver(context: Context, enabled: Boolean) {
        val receiverClass = CarOHostLocator.hostOrNull(context)?.bluetoothReceiverClass ?: return
        val component = ComponentName(context, receiverClass)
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
