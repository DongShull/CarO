package io.github.dongshull.caro.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.device.DeviceProfilePolicy
import io.github.dongshull.caro.projection.api.ProjectionViewState
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.util.Locale

private data class HardwareReadings(
    val memory: String? = null,
    val storage: String? = null,
    val wifi5G: Boolean? = null,
    val wifiFrequencyMhz: Int? = null,
    val ip: String? = null,
    val mac: String? = null,
    val bluetooth: Boolean? = null,
    val bluetoothName: String? = null,
)

@Composable
internal fun HardwareInfoCard(wired: ConnectionUiState, wireless: WirelessUiState, extension: ProjectionViewState?) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scale = LocalUiScale.current
    val profile = LocalDeviceProfile.current
    val sample = profile.sample
    val telemetry by DeviceProfile.telemetry.collectAsStateWithLifecycle()
    val readings by produceState(HardwareReadings(), context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) { readHardware(context) }
                delay(5_000)
            }
        }
    }
    val cpu = if (profile.sampled) listOfNotNull(
        profile.socDisplayName.ifBlank { sample.socModel.ifBlank { sample.hardware } }.takeIf { it.isNotBlank() },
        sample.cpuCores.takeIf { it > 0 }?.let { stringResource(R.string.hw_caro_cpu_cores, it) },
    ).joinToString(" · ").ifBlank { null } else null
    val screen = if (profile.sampled && sample.screenWidthPx > 0 && sample.screenHeightPx > 0) {
        "${sample.screenWidthPx}×${sample.screenHeightPx}" +
            if (sample.refreshRateHz > 0) " @ ${sample.refreshRateHz.toInt()} Hz" else ""
    } else null
    val projectionState = when {
        wireless.phase == WirelessPhase.PROJECTING -> wireless.projection
        wired.phase == Phase.PROJECTING -> wired
        else -> null
    }
    val width = extension?.videoWidth ?: projectionState?.videoWidth ?: 0
    val height = extension?.videoHeight ?: projectionState?.videoHeight ?: 0
    val dimensions = if (width > 0 && height > 0) "${width}×$height" else null
    val projection = if (telemetry.active && telemetry.fps > 0) {
        val bitrate = String.format(Locale.ROOT, "%.1f Mbps", telemetry.bitrateBps / 1_000_000f)
        listOfNotNull(dimensions, "${telemetry.fps} fps", bitrate).joinToString(" · ")
    } else dimensions

    CardBox(Modifier.fillMaxWidth(), contentPadding = scale.dp(14f, minDp = 10f, maxDp = 22f)) {
        Text(stringResource(R.string.hw_caro_title), color = Palette.Text, style = UiType.rowTitle(scale.compact))
        HardwareField("CPU", cpu)
        HardwareField(stringResource(R.string.hw_caro_memory), readings.memory)
        HardwareField(stringResource(R.string.hw_caro_storage), readings.storage)
        HardwareField(stringResource(R.string.hw_card_k_screen), screen)
        HardwareField(stringResource(R.string.hw_caro_projection), projection)
        val wifi = readings.wifiFrequencyMhz?.let { "$it MHz" }
        val wifi5G = readings.wifi5G?.let {
            stringResource(if (it) R.string.hw_card_v_supported else R.string.hw_card_v_unsupported)
        }
        HardwareField("5 GHz", listOfNotNull(wifi5G, wifi).takeIf { it.isNotEmpty() }?.joinToString(" · "))
        HardwareField("IP", readings.ip)
        HardwareField("Wi-Fi MAC", readings.mac)
        val bluetoothStatus = readings.bluetooth?.let {
            stringResource(if (it) R.string.hw_card_v_on else R.string.hw_card_v_off)
        }
        HardwareField(
            stringResource(R.string.hw_card_group_bt),
            listOfNotNull(bluetoothStatus, readings.bluetoothName).takeIf { it.isNotEmpty() }?.joinToString(" · "),
        )
    }
}

@Composable
private fun HardwareField(label: String, value: String?) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(0.35f), color = Palette.Muted, style = UiType.hardwareDetail)
        Text(value ?: "—", Modifier.weight(0.65f), color = Palette.Text2, style = UiType.hardwareDetail)
    }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun readHardware(context: Context): HardwareReadings {
    val activity = context.getSystemService(ActivityManager::class.java)
    val memory = runCatching {
        ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it) }
    }.getOrNull()
    val storage = runCatching { StatFs(Environment.getDataDirectory().absolutePath) }.getOrNull()
    val wifi = context.getSystemService(WifiManager::class.java)
    val wifiInfo = runCatching { wifi?.connectionInfo }.getOrNull()
    val bluetooth = runCatching { BluetoothStatus.adapter(context) }.getOrNull()
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val ip = runCatching {
        if (connectivity == null) return@runCatching null
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
        networks.distinct().firstNotNullOfOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
            connectivity.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                ?.address?.hostAddress
        }
    }.getOrNull()

    return HardwareReadings(
        memory = memory?.takeIf { it.totalMem > 0 }?.let { capacity(it.availMem, it.totalMem) },
        storage = storage?.let { capacity(it.availableBytes, it.totalBytes) },
        wifi5G = runCatching { wifi?.is5GHzBandSupported }.getOrNull(),
        wifiFrequencyMhz = wifiInfo?.frequency?.takeIf { it > 0 },
        ip = ip,
        mac = wifiInfo?.macAddress
            ?.takeUnless { it.isBlank() || it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" },
        bluetooth = runCatching { bluetooth?.isEnabled }.getOrNull(),
        bluetoothName = runCatching { bluetooth?.name }.getOrNull()?.takeIf { it.isNotBlank() },
    )
}

private fun capacity(available: Long, total: Long): String =
    "${DeviceProfilePolicy.formatMemoryGb(available)} / ${DeviceProfilePolicy.formatMemoryGb(total)}"
