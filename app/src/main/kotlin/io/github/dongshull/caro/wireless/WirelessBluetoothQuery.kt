package io.github.dongshull.caro.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter

/** 车机蓝牙记下的手机名（认证子通道业务标签）。从 WirelessController 拆出的无状态查询。 */
@SuppressLint("MissingPermission")
internal fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
    adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
} catch (_: IllegalArgumentException) {
    null
} catch (_: SecurityException) {
    null
}
