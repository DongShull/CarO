package com.shilapi.xcertplay.network

import android.net.wifi.SupplicantState
import android.os.Build

/** 协议侧判定是否需要申请车型侧 Wi-Fi 扫描暂停租约（具体暂停实现由车型适配提供）。 */
internal object WifiScanPausePolicy {
    const val TAG = "DiPlayWifiScan"

    fun eligible(
        backend: WirelessHotspotBackend,
        sdk: Int = Build.VERSION.SDK_INT,
        clientSearchingBesideHotspot: Boolean = false,
    ): Boolean =
        (backend == WirelessHotspotBackend.WIFI_P2P ||
            (clientSearchingBesideHotspot && backend == WirelessHotspotBackend.MANUAL_HOTSPOT)) &&
            sdk >= Build.VERSION_CODES.N_MR1

    fun clientSearching(wifiEnabled: Boolean, state: SupplicantState?): Boolean =
        wifiEnabled && state in SEARCHING_STATES

    private val SEARCHING_STATES = setOf(
        SupplicantState.DISCONNECTED,
        SupplicantState.SCANNING,
        SupplicantState.INACTIVE,
    )
}
