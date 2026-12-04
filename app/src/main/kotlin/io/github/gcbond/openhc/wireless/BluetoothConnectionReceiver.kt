package io.github.gcbond.openhc.wireless

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 「蓝牙连上自动连接」的系统广播入口：本身零协议依赖，直接转交给已加载的 `hicar` 补丁无线调度。
 */
class BluetoothConnectionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val connected = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            else -> return
        }
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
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
        val app = context.applicationContext as? OpenHcApp ?: return
        app.hiCarRuntime?.wireless?.onPhoneBluetooth(connected, address)
    }
}
