package io.github.dongshull.caro.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.dongshull.caro.BuildConfig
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
import io.github.dongshull.caro.platform.log.Log

private data class HardwareReadings(
    val uptime: String? = null,
    val wifiChannel: String? = null,
    val memory: String? = null,
    val storage: String? = null,
    val wifi5G: Boolean? = null,
    val ip: String? = null,
    val mac: String? = null,
    val bluetooth: Boolean? = null,
    val bluetoothName: String? = null,
    val btAddress: String? = null,
    val bonded: Int? = null,
    val unavailable: Set<String> = emptySet(),
)

@Composable
internal fun HardwareInfoCard(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    extension: ProjectionViewState?,
    audioOn: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scale = LocalUiScale.current
    val profile = LocalDeviceProfile.current
    val sample = profile.sample
    val telemetry by DeviceProfile.telemetry.collectAsStateWithLifecycle()
    val readings by produceState(HardwareReadings(), context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val previouslyUnavailable = value.unavailable
                val next = withContext(Dispatchers.IO) {
                    readHardware(context).also { readings ->
                        val newlyUnavailable = readings.unavailable - previouslyUnavailable
                        if (newlyUnavailable.isNotEmpty()) {
                            Log.w("HardwareInfoCard", "无法读取车机指标：${newlyUnavailable.joinToString()}")
                        }
                    }
                }
                value = next
                delay(5_000)
            }
        }
    }
    val cores = sample.cpuCores.takeIf { it > 0 }?.let { "${it} 核" }
    val cpu = listOfNotNull(
        profile.socDisplayName.ifBlank { sample.socModel.ifBlank { sample.hardware } }.takeIf { it.isNotBlank() },
        cores,
    ).joinToString(" · ").ifBlank { null }
    val screen = if (sample.screenWidthPx > 0 && sample.screenHeightPx > 0) {
        "${sample.screenWidthPx}×${sample.screenHeightPx}" +
            if (sample.refreshRateHz > 0) " · ${sample.refreshRateHz.toInt()} Hz" else ""
    } else null
    val projectionState = when {
        wireless.phase == WirelessPhase.PROJECTING -> wireless.projection
        wired.phase == Phase.PROJECTING -> wired
        else -> null
    }
    val width = extension?.videoWidth ?: projectionState?.videoWidth ?: 0
    val height = extension?.videoHeight ?: projectionState?.videoHeight ?: 0
    val dimensions = if (width > 0 && height > 0) "${width}×$height" else null
    val fps = telemetry.takeIf { it.active && it.fps > 0 }?.fps
    val bitrate = telemetry.takeIf { it.active && it.bitrateBps > 0 }
        ?.let { String.format(Locale.ROOT, "%.1f Mbps", it.bitrateBps / 1_000_000f) }
    val model = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() && !it.equals("unknown", true) }
        .joinToString(" ").ifBlank { null }
    val btState = readings.bluetooth?.let { stringResource(if (it) R.string.hw_card_v_on else R.string.hw_card_v_off) }

    val left = listOf(
        "型号" to model,
        "系统" to "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}",
        "CPU" to cpu,
        "内存" to readings.memory,
        "存储" to readings.storage,
        "运行时长" to readings.uptime,
    )
    val right = listOf(
        "屏幕" to screen,
        "投屏分辨率" to dimensions,
        "投屏帧率" to fps?.let { "$it fps" },
        "投屏码率" to bitrate,
        "音频" to if (audioOn) "车机播放" else "手机播放",
        "CarO 版本" to BuildConfig.VERSION_NAME,
    )
    val left2 = listOf(
        "频段 / 信道" to listOfNotNull(
            readings.wifi5G?.let { stringResource(if (it) R.string.hw_card_v_supported else R.string.hw_card_v_unsupported) },
            readings.wifiChannel,
        ).joinToString(" · ").ifBlank { null },
        "车机 IP" to readings.ip,
        "Wi-Fi MAC" to readings.mac,
    )
    val right2 = listOf(
        "蓝牙名称" to readings.bluetoothName,
        "蓝牙地址" to readings.btAddress,
        "已配对手机" to readings.bonded?.let { "$it 台" },
        "连接状态" to btState,
        "协议" to if (extension != null) "CarPlay" else "华为 HiCar",
    )

    CardBox(modifier.fillMaxWidth(), contentPadding = scale.dp(14f, minDp = 10f, maxDp = 20f)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(
                Modifier.size(scale.dp(32f, minDp = 28f, maxDp = 38f))
                    .clip(RoundedCornerShape(Dimens.RadiusSm))
                    .background(Palette.Tint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Glyphs.Signal, contentDescription = null, tint = Palette.AccentBright, modifier = Modifier.size(scale.dp(18f, minDp = 16f, maxDp = 22f)))
            }
            Text(stringResource(R.string.hw_caro_title), color = Palette.Text, style = UiType.rowTitle(scale.compact))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(scale.dp(20f, minDp = 12f, maxDp = 30f))) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(scale.dp(2f, minDp = 1f, maxDp = 4f))) {
                HardwareGroup("设备", left, scale)
                HardwareGroup("无线网络", left2, scale)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(scale.dp(2f, minDp = 1f, maxDp = 4f))) {
                HardwareGroup("显示与投屏", right, scale)
                HardwareGroup("蓝牙", right2, scale)
            }
        }
    }
}

@Composable
private fun HardwareGroup(title: String, items: List<Pair<String, String?>>, scale: UiScale) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title,
            color = Palette.Muted,
            style = UiType.hardwareMetricLabel.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier.padding(top = scale.dp(6f, minDp = 4f, maxDp = 9f), bottom = scale.dp(2f, minDp = 1f, maxDp = 4f)),
        )
        items.forEach { (label, value) -> HardwareField(label, value, scale) }
    }
}

private fun wifiChannelLabel(frequencyMhz: Int): String {
    val band = if (frequencyMhz >= 4900) "5 GHz" else "2.4 GHz"
    val channel = when {
        frequencyMhz == 2484 -> 14
        frequencyMhz in 2412..2472 -> (frequencyMhz - 2407) / 5
        frequencyMhz >= 5000 -> (frequencyMhz - 5000) / 5
        else -> 0
    }
    return if (channel > 0) "$band · CH $channel" else "$band · $frequencyMhz MHz"
}

private fun formatUptime(millis: Long): String {
    val totalSeconds = millis / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds)
}

@Composable
private fun HardwareField(label: String, value: String?, scale: UiScale) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = scale.dp(2.5f, minDp = 1f, maxDp = 4f)),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(0.42f), color = Palette.Muted, style = UiType.hardwareDetail, maxLines = 1)
        Text(
            value ?: "—",
            Modifier.weight(0.58f),
            color = if (value == null) Palette.Text2 else Palette.Text,
            style = UiType.hardwareDetail.copy(fontFamily = FontFamily.Monospace),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun readHardware(context: Context): HardwareReadings {
    val unavailable = mutableSetOf<String>()
    fun <T> read(label: String, query: () -> T): T? =
        runCatching(query).onFailure { unavailable += "$label (${it.javaClass.simpleName})" }.getOrNull()

    val activity = context.getSystemService(ActivityManager::class.java)
    val memory = read("内存") {
        ActivityManager.MemoryInfo().also { activity?.getMemoryInfo(it) }
    }
    val storage = read("存储") { StatFs(Environment.getDataDirectory().absolutePath) }
    val wifi = context.getSystemService(WifiManager::class.java)
    val wifiInfo = read("Wi-Fi 连接") { wifi?.connectionInfo }
    val bluetooth = read("蓝牙适配器") { BluetoothStatus.adapter(context) }
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val ip = read("IP 地址") {
        if (connectivity == null) return@read null
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
        networks.distinct().firstNotNullOfOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@firstNotNullOfOrNull null
            connectivity.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                ?.address?.hostAddress
        }
    }

    return HardwareReadings(
        memory = memory?.takeIf { it.totalMem > 0 }?.let { capacity(it.availMem, it.totalMem) },
        storage = storage?.let { capacity(it.availableBytes, it.totalBytes) },
        wifi5G = read("Wi-Fi 频段") { wifi?.is5GHzBandSupported },
        uptime = formatUptime(android.os.SystemClock.elapsedRealtime()),
        wifiChannel = wifiInfo?.frequency?.takeIf { it > 0 }?.let(::wifiChannelLabel),
        ip = ip,
        mac = wifiInfo?.macAddress
            ?.takeUnless { it.isBlank() || it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" },
        bluetooth = read("蓝牙状态") { bluetooth?.isEnabled },
        bluetoothName = read("蓝牙名称") { bluetooth?.name }?.takeIf { it.isNotBlank() },
        btAddress = read("蓝牙地址") {
            @SuppressLint("HardwareIds") bluetooth?.address
        }?.takeUnless { it.isNullOrBlank() || it == "02:00:00:00:00:00" },
        bonded = read("蓝牙配对") { bluetooth?.bondedDevices?.size },
        unavailable = unavailable,
    )
}

private fun capacity(available: Long, total: Long): String =
    "${DeviceProfilePolicy.formatMemoryGb(available)} / ${DeviceProfilePolicy.formatMemoryGb(total)}"
