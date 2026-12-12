package io.github.dongshull.caro.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.dongshull.caro.root.RootAccess
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 只使用与投屏本地地址对应的 Wi-Fi 网络，避免用车机上网 Wi-Fi 误判热点链路。 */
internal object ProjectionWifiQuality {
    private data class Sample(val localAddresses: Set<String> = emptySet(), val rssi: Int? = null)

    private val started = AtomicBoolean()
    private val samples = HashMap<Network, Sample>()

    /** 热点/直连（AP/P2P）模式下客户端不在 ConnectivityManager 的 Network 里，回退用 Root 读 station RSSI。 */
    private val apWeak = AtomicBoolean(false)
    private val apRssi = AtomicInteger(Int.MIN_VALUE)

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
                    val old = samples[network] ?: Sample()
                    // 回调偶尔带 null RSSI；不能用 null 覆盖上一笔好样本，否则弱信号判断会丢证据。
                    samples[network] = old.copy(rssi = rssi ?: old.rssi)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val addresses = properties.linkAddresses.mapNotNull { it.address.hostAddress?.substringBefore('%') }.toSet()
                synchronized(samples) {
                    samples[network] = (samples[network] ?: Sample()).copy(localAddresses = addresses)
                }
            }

            override fun onLost(network: Network) {
                synchronized(samples) { samples.remove(network) }
            }
        }
        if (manager == null ||
            runCatching { manager.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper())) }.isFailure
        ) {
            started.set(false)
        }
        startRootStationProbe()
    }

    private fun startRootStationProbe() {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "CarO-wifi-station").apply { isDaemon = true }
        }.scheduleWithFixedDelay({ runCatching { probeRootStations() } }, 2, 10, TimeUnit.SECONDS)
    }

    /** AP/P2P 模式下 `iw dev <if> station dump` 的 signal 才是手机到车机的真实链路信号。 */
    private fun probeRootStations() {
        if (RootAccess.available.value != true) return
        val interfaces = RootAccess.run("iw dev")?.lineSequence()
            ?.mapNotNull { line -> line.trim().removePrefix("Interface ").takeIf { line.trim().startsWith("Interface ") } }
            ?.filter { it.matches(Regex("[A-Za-z0-9_.-]{1,15}")) }
            ?.distinct()?.toList().orEmpty()
        if (interfaces.isEmpty()) {
            apWeak.set(false)
            apRssi.set(Int.MIN_VALUE)
            return
        }
        val signals = interfaces.take(4).flatMap { name ->
            RootAccess.run("iw dev $name station dump").orEmpty().lineSequence()
                .mapNotNull { line -> Regex("""signal:\s*(-?\d+) dBm""").find(line)?.groupValues?.get(1)?.toIntOrNull() }
                .toList()
        }
        if (signals.isEmpty()) {
            apWeak.set(false)
            apRssi.set(Int.MIN_VALUE)
        } else {
            apRssi.set(signals.max())
            apWeak.set(signals.all { it <= -80 })
        }
    }

    /** 所有已知样本都弱于 -80 dBm 才算弱信号；空列表不算。 */
    internal fun isWeakSignal(signals: List<Int>): Boolean = signals.isNotEmpty() && signals.all { it <= -80 }

    fun isWeak(localAddress: String?): Boolean {
        if (localAddress == null) return false
        val normalized = localAddress.substringBefore('%')
        val signals = synchronized(samples) {
            samples.values.filter { normalized in it.localAddresses }.mapNotNull { it.rssi }
        }
        if (signals.isNotEmpty()) return isWeakSignal(signals)
        // 热点/直连模式：本地地址通常不在客户端 Network 的 LinkProperties 里，用 Root station dump 兜底。
        return apWeak.get()
    }
}
