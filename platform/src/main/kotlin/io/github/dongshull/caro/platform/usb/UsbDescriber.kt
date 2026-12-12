package io.github.dongshull.caro.platform.usb

import android.hardware.usb.UsbDevice

/** 安卓 `UsbDevice` → [UsbDeviceDescription]。 */
object UsbDescriber {

    fun describe(device: UsbDevice): UsbDeviceDescription {
        val interfaces = (0 until device.interfaceCount).map { i ->
            val iface = device.getInterface(i)
            UsbInterfaceDescription(
                index = i,
                id = iface.id,
                alternateSetting = iface.alternateSetting,
                interfaceClass = iface.interfaceClass,
                interfaceSubclass = iface.interfaceSubclass,
                interfaceProtocol = iface.interfaceProtocol,
                endpoints = (0 until iface.endpointCount).map { e ->
                    val endpoint = iface.getEndpoint(e)
                    UsbEndpointDescription(
                        index = e,
                        address = endpoint.address,
                        type = endpoint.type,
                        maxPacketSize = endpoint.maxPacketSize,
                    )
                },
            )
        }
        return UsbDeviceDescription(device.vendorId, device.productId, device.deviceClass, interfaces)
    }

    /** 这台设备从有线投屏的角度看处于哪种状态。 */
    fun phoneMode(device: UsbDevice): PhoneUsbMode = phoneMode(describe(device))

    internal fun phoneMode(device: UsbDeviceDescription): PhoneUsbMode = HuaweiPhone.classify(device)

    /** 日志用的简短描述：厂商号、产品号、接口类别。不含序列号等设备标识。 */
    fun summary(device: UsbDevice): String {
        val d = describe(device)
        val interfaces = d.interfaces.joinToString(" ") { "${it.interfaceClass}/${it.interfaceSubclass}" }
        return "%04x:%04x 类 %d 接口 [%s]".format(java.util.Locale.ROOT, d.vendorId, d.productId, d.deviceClass, interfaces)
    }
}
