package org.caro.receiver.wireless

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
