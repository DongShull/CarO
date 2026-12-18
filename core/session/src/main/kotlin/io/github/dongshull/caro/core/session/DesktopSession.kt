package io.github.dongshull.caro.core.session

import io.github.dongshull.caro.core.auth.PhoneHandshake
import io.github.dongshull.caro.core.common.identity.BluetoothAddress
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 每次连接独立持有。协议线程协商，调度线程在投屏开始后才提交最后一次握手的选择。 */
class DesktopSession(
    private val mirror: Boolean,
    private val read: (String) -> Int?,
    private val write: (String, Int) -> Unit,
) {
    @Volatile private var mac: String? = null
    @Volatile private var pending: Int? = null

    val mirrorActive: Boolean get() = pending == 3
    @Volatile var resolution: MirrorSize? = null
        private set

    internal fun inspectDevice(device: JsonObject, trace: (String) -> Unit) {
        if (!mirrorActive) return
        val fields = device["properties"] as? JsonObject
        val size = MirrorSize.read(device, "deviceWidth", "deviceHeight")
            ?: MirrorSize.read(fields, "deviceWidth", "deviceHeight")
        if (size != null) resolution = size
        trace("546 设备信息 101 手机分辨率=$size")
    }

    fun onPhoneAddress(address: String) {
        mac = runCatching { BluetoothAddress.format(BluetoothAddress.parse(address)) }.getOrNull()
            ?.takeUnless { it == BluetoothAddress.UNAVAILABLE || it == "00:00:00:00:00:00" }
    }

    internal fun declare(phone: PhoneHandshake, info: MutableMap<String, String>, trace: (String) -> Unit) {
        val params = phone.data["deviceParams"] as? JsonObject
        trace("桌面 raw deviceParams=${params?.let { JsonObject(it - "deviceId") }}")
        val address = mac
        val remembered = if (mirror && address != null) read(address) else null
        trace("桌面记忆 read mac=$address mirror=$mirror current=$remembered")
        val list = DesktopNegotiation.parse(params)
        val decision = DesktopNegotiation.decide(mirror, list, remembered)
        pending = decision.current
        resolution = MirrorSize.read(phone.data, "deviceWidth", "deviceHeight")
            ?: MirrorSize.read(params, "deviceWidth", "deviceHeight")
        if (mirrorActive) trace("546 握手手机分辨率=$resolution")
        decision.appendTo(info)
        trace("桌面 translated phoneList=$list 交集=${decision.intersection} current=$pending " +
            "声明=${pending != null} 原因=${decision.reason}")
        trace("桌面 send oper_type=1 待封装 data=" + JsonObject(info.mapValues { JsonPrimitive(it.value) }))
    }

    fun onVideoStarted(trace: (String) -> Unit) {
        val address = mac
        val current = pending
        trace("桌面 ack=投屏开始（无独立桌面确认）")
        if (address != null && current != null) {
            write(address, current)
            trace("桌面记忆 write mac=$address current=$current")
        } else {
            trace("桌面记忆跳过写入 mac=$address current=$current（缺地址或未声明）")
        }
    }
}
