package io.github.gcbond.openhc.wireless

/**
 * 无线连接里 WiFi 那一段：车机开本地热点，手机像连普通 WiFi 一样连上来。纯逻辑，不引用安卓类。
 */
object WirelessNetworkPlan {
    /** 本地热点的系统接口从安卓 8.0（API 26）起才有。 */
    const val HOTSPOT_MIN_SDK = 26

    /** 开热点的时限：间隔最多 3.5 秒 + 系统开热点（实测一两秒）+ 等网卡地址最多 3 秒，再留余量。 */
    const val HOTSPOT_NETWORK_START_MILLIS = 15_000L

    /** 这个系统版本能不能开本地热点；不能就用不了无线连接。 */
    fun hotspotSupported(sdkInt: Int): Boolean = sdkInt >= HOTSPOT_MIN_SDK
}
