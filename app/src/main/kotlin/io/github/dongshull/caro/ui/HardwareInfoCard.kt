package io.github.dongshull.caro.ui

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.connection.HostBluetoothAddress
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.media.VideoStats
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.util.Locale

private data class HostReadings(
    val cpu: String? = null,
    val memory: String? = null,
    val storage: String? = null,
    val screen: String? = null,
    val wifi5G: Boolean? = null,
    val wifiFrequency: Int? = null,
    val ip: String? = null,
    val wifiMac: String? = null,
    val bluetoothOn: Boolean? = null,
    val bluetoothName: String? = null,
    val bluetoothMac: String? = null,
    val bluetoothMacWarning: String? = null,
    val video: VideoStats? = null,
    val videoSession: Pair<Int?, Int?>? = null,
)

@Composable
internal fun HardwareInfoCard(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    extension: ExtensionUiSnapshot?,
    modifier: Modifier,
) {
    val context = LocalContext.current.applicationContext
    val app = context as? CaroApp
    val extensionProjecting = extension?.state?.isProjecting == true
    val wirelessAttempt = wireless.attempt.takeIf { wireless.phase == WirelessPhase.PROJECTING && !extensionProjecting }
    val wiredAttempt = wired.attempt.takeIf { wired.phase == Phase.PROJECTING && wirelessAttempt == null && !extensionProjecting }
    val session = wirelessAttempt to wiredAttempt
    val readings by produceState(HostReadings(), context, session) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val decoder = when {
                    wirelessAttempt != null -> app?.wirelessIfCreated?.decoder?.value
                    wiredAttempt != null -> app?.connectionIfCreated?.decoder?.value
                    else -> null
                }
                readHost(context, decoder?.lastStats).copy(videoSession = session)
            }
            delay(5_000)
        }
    }
    val video = readings.video.takeIf { readings.videoSession == session }
    val state = when {
        wirelessAttempt != null -> wireless.projection
        wiredAttempt != null -> wired
        else -> null
    }
    val extView = extension?.state?.view?.takeIf { extensionProjecting }
    val resolution = sizeLabel(video?.width ?: 0, video?.height ?: 0)
        ?: sizeLabel(state?.videoWidth ?: 0, state?.videoHeight ?: 0)
        ?: sizeLabel(extView?.videoWidth ?: 0, extView?.videoHeight ?: 0)
    val model = listOfNotNull(readText(Build.MANUFACTURER), readText(Build.MODEL)).distinct()
        .joinToString(" ").takeIf { it.isNotEmpty() }
    val wifi = listOfNotNull(
        readings.wifi5G?.let { stringResource(if (it) R.string.host_info_5g_yes else R.string.host_info_5g_no) },
        readings.wifiFrequency?.let { "$it MHz" },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }
    val bluetooth = readings.bluetoothOn?.let { stringResource(if (it) R.string.home_tile_state_on else R.string.home_tile_state_off) }
    val local = listOf(
        R.string.host_info_model to model,
        R.string.host_info_system to "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}",
        R.string.host_info_cpu to readings.cpu,
        R.string.host_info_memory to readings.memory,
        R.string.host_info_storage to readings.storage,
        R.string.host_info_screen to readings.screen,
        R.string.host_info_video to resolution,
    )
    val live = listOf(
        R.string.host_info_fps to video?.let { String.format(Locale.ROOT, "%.1f fps", it.inputFps) },
        R.string.host_info_bitrate to video?.let { String.format(Locale.ROOT, "%.2f Mb/s", it.inputBitrateBps / 1_000_000.0) },
        R.string.host_info_wifi to wifi,
        R.string.host_info_ip to readings.ip,
        R.string.host_info_wifi_mac to readings.wifiMac,
        R.string.host_info_bluetooth to listOfNotNull(bluetooth, readings.bluetoothName).joinToString(" · ").ifBlank { null },
        R.string.host_info_bt_mac to readings.bluetoothMac,
    )

    CardBox(modifier.fillMaxWidth(), contentPadding = 10.dp) {
        Text(stringResource(R.string.host_info_title), style = UiType.rowTitle(LocalCompact.current), color = Palette.Text)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val twoColumns = maxWidth >= 340.dp
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (twoColumns) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HardwareFields(local, Modifier.weight(1f))
                        HardwareFields(live, Modifier.weight(1f))
                    }
                } else {
                    HardwareFields(local + live)
                }
                readings.bluetoothMacWarning?.let { warning ->
                    Text(
                        text = warning,
                        color = Palette.Warn,
                        style = UiType.footer(true),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HardwareFields(fields: List<Pair<Int, String?>>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        fields.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(label), Modifier.weight(0.42f), color = Palette.Muted, style = UiType.footer(true),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    value ?: "—", Modifier.weight(0.58f), color = Palette.Text, style = UiType.footer(true),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun readHost(context: Context, video: VideoStats?): HostReadings {
    val memory = runCatching {
        context.getSystemService(ActivityManager::class.java)?.let { activity ->
            ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        }
    }.getOrNull()
    val storage = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
    val display = runCatching { context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.mode }.getOrNull()
    val wifi = context.getSystemService(WifiManager::class.java)
    val info = runCatching { wifi?.connectionInfo }.getOrNull()
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val ip = runCatching {
        connectivity?.let { manager ->
            (listOfNotNull(manager.activeNetwork) + manager.allNetworks).distinct().firstNotNullOfOrNull { network ->
                val caps = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
                manager.getLinkProperties(network)?.linkAddresses
                    ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                    ?.address?.hostAddress
            }
        }
    }.getOrNull()
    val bluetooth = runCatching { BluetoothStatus.adapter(context) }.getOrNull()
    val bluetoothName = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    ) runCatching { readText(bluetooth?.name) }.getOrNull() else null
    val cpuModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) readText(Build.SOC_MODEL) else null
    return HostReadings(
        cpu = listOfNotNull(cpuModel ?: readText(Build.HARDWARE), "${Runtime.getRuntime().availableProcessors()} 核").joinToString(" · "),
        memory = memory?.takeIf { it.totalMem > 0 }?.let { capacity(it.availMem, it.totalMem) },
        storage = storage?.takeIf { it.totalBytes > 0 }?.let { capacity(it.availableBytes, it.totalBytes) },
        screen = display?.let { "${it.physicalWidth}×${it.physicalHeight} · ${it.refreshRate.toInt()} Hz" },
        wifi5G = runCatching { wifi?.is5GHzBandSupported }.getOrNull(),
        wifiFrequency = info?.frequency?.takeIf { it > 0 },
        ip = ip,
        wifiMac = runCatching { info?.macAddress }.getOrNull()?.takeUnless {
            it.isBlank() || it.equals("02:00:00:00:00:00", true) || it.equals("00:00:00:00:00:00", true)
        },
        bluetoothOn = runCatching { bluetooth?.isEnabled }.getOrNull(),
        bluetoothName = bluetoothName,
        bluetoothMac = runCatching { DeviceInfo.systemBluetoothAddress(context) }.getOrNull(),
        bluetoothMacWarning = runCatching { HostBluetoothAddress.snapshot().warningMessage }.getOrNull(),
        video = video,
    )
}

private fun readText(value: String?): String? = value?.takeUnless { it.isBlank() || it.equals("unknown", true) }
private fun sizeLabel(width: Int, height: Int): String? = if (width > 0 && height > 0) "${width}×$height" else null
private fun capacity(free: Long, total: Long): String =
    String.format(Locale.ROOT, "%.1f / %.1f GiB", free / 1_073_741_824.0, total / 1_073_741_824.0)
