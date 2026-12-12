package io.github.dongshull.caro.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/** 只使用与投屏本地地址对应的 Wi-Fi 网络，避免用车机上网 Wi-Fi 误判热点链路。 */
internal object ProjectionWifiQuality {
    private data class Sample(val localAddresses: Set<String> = emptySet(), val rssi: Int? = null)

    private val started = AtomicBoolean()
    private val samples = HashMap<Network, Sample>()

    fun start(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!started.compareAndSet(false, true)) return
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val wifiRssi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (capabilities.transportInfo as? WifiInfo)?.rssi?.takeIf { it in -126..-1 }
                } else {
                    null
                }
                val rssi = wifiRssi ?: capabilities.signalStrength.takeIf { it in -126..-1 }
                synchronized(samples) {
                    samples[network] = (samples[network] ?: Sample()).copy(rssi = rssi)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val addresses = properties.linkAddresses.mapNotNull { it.address.hostAddress }.toSet()
                synchronized(samples) {
                    samples[network] = (samples[network] ?: Sample()).copy(localAddresses = addresses)
                }
            }

            override fun onLost(network: Network) {
                synchronized(samples) { samples.remove(network) }
            }
        }
        if (manager == null || runCatching { manager.registerNetworkCallback(request, callback) }.isFailure) {
            started.set(false)
        }
    }

    fun isWeak(localAddress: String?): Boolean = localAddress != null && synchronized(samples) {
        val signals = samples.values.filter { localAddress in it.localAddresses }.mapNotNull { it.rssi }
        signals.isNotEmpty() && signals.all { it <= -80 }
    }
}
