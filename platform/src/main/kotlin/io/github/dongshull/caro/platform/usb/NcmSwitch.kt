package io.github.dongshull.caro.platform.usb

/** 根据两次枚举之间的变化识别本次发 carInfo 后出现的网卡。 */
internal class NcmSwitch(
    private val phonePath: String,
    private val phone: UsbDeviceDescription,
    initial: Map<String, UsbDeviceDescription>,
    private val stableMs: Long,
) {
    private val stale = initial.filterValues { HuaweiPhone.hasNcmInterfaces(it) }.toMutableMap()
    private var pending: Map.Entry<String, UsbDeviceDescription>? = null
    private var pendingSince = 0L

    fun detached(path: String, description: UsbDeviceDescription) {
        if (stale[path] == description) stale.remove(path)
        if (pending?.key == path && pending?.value == description) pending = null
    }

    fun candidate(current: Map<String, UsbDeviceDescription>, nowMs: Long): String? {
        stale.entries.removeAll { current[it.key] != it.value }
        val next = if (current[phonePath] == phone) {
            null
        } else {
            current.entries.singleOrNull { (path, device) ->
                device.vendorId == phone.vendorId && path !in stale && NcmInterfaces.select(device) != null
            }
        }
        if (next != pending) {
            pending = next
            pendingSince = nowMs
            return null
        }
        return next?.key?.takeIf { nowMs - pendingSince >= stableMs }
    }
}
