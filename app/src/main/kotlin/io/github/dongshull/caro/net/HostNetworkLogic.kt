package io.github.dongshull.caro.net

/**
 * 宿主机（车机 / 电视 / 平板）外部网络类型。
 * 刻意排除本应用有线投屏创建的本地 VPN 虚拟网卡，避免误判宿主机已联网。
 */
internal enum class HostNetworkKind {
    NONE,
    WIFI,
    ETHERNET,
    CELLULAR_5G,
    CELLULAR_4G,
    CELLULAR_3G,
    CELLULAR_2G,
    CELLULAR,
    OTHER,
    ;

    val isConnected: Boolean get() = this != NONE
}

/**
 * 纯 Kotlin 宿主机网络分类逻辑（无 Android 依赖，便于单元测试与 API 23 兼容）。
 */
internal object HostNetworkLogic {

    // 与 TelephonyManager.NETWORK_TYPE_* 保持一致的整型常量，避免直接引用高版本 SDK 常量触发 API 23 检查失败。
    const val TYPE_UNKNOWN = 0
    const val TYPE_GPRS = 1
    const val TYPE_EDGE = 2
    const val TYPE_UMTS = 3
    const val TYPE_CDMA = 4
    const val TYPE_EVDO_0 = 5
    const val TYPE_EVDO_A = 6
    const val TYPE_1XRTT = 7
    const val TYPE_HSDPA = 8
    const val TYPE_HSUPA = 9
    const val TYPE_HSPA = 10
    const val TYPE_IDEN = 11
    const val TYPE_EVDO_B = 12
    const val TYPE_LTE = 13
    const val TYPE_EHRPD = 14
    const val TYPE_HSPAP = 15
    const val TYPE_GSM = 16
    const val TYPE_TD_SCDMA = 17
    const val TYPE_IWLAN = 18
    const val TYPE_LTE_CA = 19
    const val TYPE_NR = 20

    data class NetworkSnapshot(
        val hasInternet: Boolean,
        val isVpn: Boolean = false,
        val isValidated: Boolean = false,
        val isNotSuspended: Boolean = true,
        val isConnectedInfo: Boolean = true,
        val isActive: Boolean = false,
        val isWifi: Boolean = false,
        val isEthernet: Boolean = false,
        val isCellular: Boolean = false,
        val isOtherTransport: Boolean = false,
        val cellularSubtype: Int = TYPE_UNKNOWN,
    )

    /**
     * 从宿主机所有网络快照中选出最具代表性的外部网络类型：
     * 1. 过滤掉 VPN 通道（含本应用有线投屏的本地 VpnService）、无 INTERNET 能力、已挂起或明确未连接的网络；
     * 2. 不强制要求 NET_CAPABILITY_VALIDATED（兼容国内部分无法直连 gstatic 探针但实际正常上网的车机 / 电视 ROM），
     *    但存在已验证网络时优先采用；
     * 3. 多网并存时优先级：系统默认活跃网 > 已验证 > 以太网 > Wi-Fi > 蜂窝移动 > 其它。
     */
    fun classify(snapshots: List<NetworkSnapshot>): HostNetworkKind {
        val eligible = snapshots.filter { snap ->
            !snap.isVpn &&
                snap.hasInternet &&
                snap.isNotSuspended &&
                (snap.isValidated || snap.isConnectedInfo) &&
                (snap.isEthernet || snap.isWifi || snap.isCellular || snap.isOtherTransport)
        }
        if (eligible.isEmpty()) return HostNetworkKind.NONE

        val best = eligible.maxWith(
            compareBy<NetworkSnapshot>(
                { it.isActive },
                { it.isValidated },
                { transportPriority(it) },
            ),
        )
        return when {
            best.isEthernet -> HostNetworkKind.ETHERNET
            best.isWifi -> HostNetworkKind.WIFI
            best.isCellular -> classifyCellular(best.cellularSubtype)
            else -> HostNetworkKind.OTHER
        }
    }

    fun classifyCellular(subtype: Int): HostNetworkKind = when (subtype) {
        TYPE_NR -> HostNetworkKind.CELLULAR_5G
        TYPE_LTE, TYPE_LTE_CA, TYPE_IWLAN -> HostNetworkKind.CELLULAR_4G
        TYPE_UMTS, TYPE_EVDO_0, TYPE_EVDO_A, TYPE_HSDPA, TYPE_HSUPA,
        TYPE_HSPA, TYPE_EVDO_B, TYPE_EHRPD, TYPE_HSPAP, TYPE_TD_SCDMA,
        -> HostNetworkKind.CELLULAR_3G
        TYPE_GPRS, TYPE_EDGE, TYPE_CDMA, TYPE_1XRTT, TYPE_IDEN, TYPE_GSM -> HostNetworkKind.CELLULAR_2G
        else -> HostNetworkKind.CELLULAR
    }

    private fun transportPriority(snap: NetworkSnapshot): Int = when {
        snap.isEthernet -> 4
        snap.isWifi -> 3
        snap.isCellular -> 2
        snap.isOtherTransport -> 1
        else -> 0
    }
}
