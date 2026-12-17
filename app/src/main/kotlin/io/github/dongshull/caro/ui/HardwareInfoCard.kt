package io.github.dongshull.caro.ui

import android.Manifest
import android.app.ActivityManager
import android.bluetooth.BluetoothClass
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.connection.HostBluetoothAddress
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.connection.WifiBandPolicy
import io.github.dongshull.caro.diagnostics.SessionLogArchiver
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.media.VideoStats
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.startup.RootLogoStatus
import io.github.dongshull.caro.wifi.SystemHotspotConfig
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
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
    val wifiRssi: Int? = null,
    val hotspotOn: Boolean? = null,
    val rooted: Boolean? = null,
    val uptimeMs: Long? = null,
    val temperatureC: Float? = null,
    val pairedPhones: Int? = null,
    val connectionMs: Long? = null,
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
    val session = if (extensionProjecting) -1 to null else wirelessAttempt to wiredAttempt
    val readings by produceState(HostReadings(), context, session) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val decoder = when {
                    wirelessAttempt != null -> app?.wirelessIfCreated?.decoder?.value
                    wiredAttempt != null -> app?.connectionIfCreated?.decoder?.value
                    else -> null
                }
                readHost(context, decoder?.lastStats, session).copy(videoSession = session)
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
    val wifiSignal = readings.wifiRssi?.let { stringResource(R.string.host_info_rssi_dbm, it) }
    val hotspot = readings.hotspotOn?.let { stringResource(if (it) R.string.home_tile_boot_on else R.string.home_tile_boot_off) }
    val rootState = readings.rooted?.let { stringResource(if (it) R.string.host_info_root_yes else R.string.host_info_root_no) }
    val temperature = readings.temperatureC?.let { stringResource(R.string.host_info_temp_c, it) }
    val pairedPhones = readings.pairedPhones?.let { stringResource(R.string.host_info_paired_count, it) }
    val uptime = readings.uptimeMs?.let { durationText(it) }
    val connection = readings.connectionMs?.let { durationText(it) }
    val device = listOf(
        HostField(R.string.host_info_model, model, wide = true),
        HostField(R.string.host_info_system, "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}"),
        HostField(R.string.host_info_screen, readings.screen),
    )
    val performance = listOf(
        HostField(R.string.host_info_cpu, readings.cpu),
        HostField(R.string.host_info_memory, readings.memory),
        HostField(R.string.host_info_storage, readings.storage),
        HostField(R.string.host_info_video, resolution),
        HostField(R.string.host_info_fps, video?.let { String.format(Locale.ROOT, "%.1f fps", it.inputFps) } ?: if (extensionProjecting) "扩展未提供帧率" else null),
        HostField(R.string.host_info_bitrate, video?.let { String.format(Locale.ROOT, "%.2f Mb/s", it.inputBitrateBps / 1_000_000.0) } ?: if (extensionProjecting) "扩展未提供码率" else null),
    )
    val appSettings = remember(context) { AppSettings(context) }
    val redactLogs by AppSettings.observeRedactLogs(context).collectAsState()
    fun maybeRedact(value: String?): String? =
        value?.let { if (redactLogs) io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline.redactSensitive(it) else it }

    val network = listOf(
        HostField(R.string.host_info_wifi, wifi),
        HostField(R.string.host_info_ip, maybeRedact(readings.ip)),
        HostField(R.string.host_info_wifi_mac, maybeRedact(readings.wifiMac)),
        HostField(
            R.string.host_info_bluetooth,
            listOfNotNull(bluetooth, readings.bluetoothName).joinToString(" · ").ifBlank { null },
        ),
        HostField(R.string.host_info_bt_mac, maybeRedact(readings.bluetoothMac)),
    )
    val runtime = listOf(
        HostField(R.string.host_info_wifi_signal, wifiSignal),
        HostField(R.string.host_info_hotspot, hotspot),
        HostField(R.string.host_info_root, rootState),
        HostField(R.string.host_info_uptime, uptime),
        HostField(R.string.host_info_temperature, temperature),
        HostField(R.string.host_info_paired_phones, pairedPhones),
        HostField(R.string.host_info_connection_duration, connection, wide = true),
    )

    CardBox(modifier.fillMaxWidth(), contentPadding = 12.dp) {
        HostInfoHeader(
            redacted = redactLogs,
            onToggleRedact = {
                val next = !redactLogs
                appSettings.redactLogs = next
                SessionLogArchiver.syncNowAsync()
                Log.i("CarO-UI", "[点击] 宿主机信息地址眼睛开关：${if (next) "已脱敏（隐藏地址）" else "已展开（显示原始地址）"}")
            },
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp)) {
            val twoColumns = maxWidth >= 300.dp
            // 2x2 按钮占用更多高度后，宽屏卡片改 3 列，保证 21 个字段一屏放完。
            val columns = when {
                maxWidth >= 420.dp -> 3
                twoColumns -> 2
                else -> 1
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HostInfoSection(stringResource(R.string.host_info_section_device)) {
                    HostFieldGrid(device, columns)
                }
                HostInfoSection(stringResource(R.string.host_info_section_performance)) {
                    HostFieldGrid(performance, columns)
                }
                HostInfoSection(stringResource(R.string.host_info_section_network)) {
                    HostFieldGrid(network, columns)
                }
                HostInfoSection(stringResource(R.string.host_info_section_runtime)) {
                    HostFieldGrid(runtime, columns)
                }
                readings.bluetoothMacWarning?.let { warning ->
                    Text(
                        text = warning,
                        color = Palette.Warn,
                        style = UiType.footer(LocalCompact.current).copy(fontSize = 11.5.sp),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 宿主机信息的一条字段：标签在上、值在下；[wide] 的字段独占整行，避免长值被挤成两行。 */
private data class HostField(val label: Int, val value: String?, val wide: Boolean = false)

@Composable
private fun HostInfoHeader(
    redacted: Boolean,
    onToggleRedact: () -> Unit,
) {
    val compact = LocalCompact.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.host_info_title), style = UiType.rowTitle(compact), color = Palette.Text, maxLines = 1)
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HostAddressRedactToggle(redacted = redacted, onToggle = onToggleRedact)
            HostPermissionBadge()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(Palette.Accent))
                Text(
                    stringResource(R.string.host_info_refresh_hint),
                    style = UiType.footer(compact).copy(fontSize = 11.sp),
                    color = Palette.Muted,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 地址脱敏眼睛：闭眼=隐藏蓝牙/Wi-Fi 地址与 IP，睁眼=显示原始地址（与诊断页共用同一脱敏开关）。 */
@Composable
private fun HostAddressRedactToggle(
    redacted: Boolean,
    onToggle: () -> Unit,
) {
    val compact = LocalCompact.current
    val shape = CircleShape
    val interactionSource = remember { MutableInteractionSource() }
    val background = if (redacted) Palette.Tint else Palette.Warn.copy(alpha = 0.14f)
    val foreground = if (redacted) Palette.Accent else Palette.Warn
    val borderColor = if (redacted) Palette.TintBorder else Palette.Warn.copy(alpha = 0.45f)
    val description = stringResource(
        if (redacted) R.string.host_info_redact_cd_on else R.string.host_info_redact_cd_off,
    )
    Box(
        modifier = Modifier
            .size(if (compact) 28.dp else 30.dp)
            .pressScale(interactionSource, pressedScale = 0.92f)
            .clip(shape)
            .background(background)
            .border(1.dp, borderColor, shape)
            .dpadFocusRing(shape)
            .semantics { contentDescription = description }
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Switch,
                onClick = onToggle,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (redacted) Glyphs.EyeOff else Glyphs.Eye,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(if (compact) 14.dp else 15.dp),
        )
    }
}

/** 分组小节：品牌蓝短竖条 + 小节名，和各字段标签拉开层级。 */
@Composable
private fun HostInfoSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    val compact = LocalCompact.current
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                Modifier
                    .size(3.dp, 11.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Palette.Accent),
            )
            Text(
                title,
                style = UiType.footer(compact).copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = Palette.Text2,
                maxLines = 1,
            )
        }
        content()
    }
}

@Composable
private fun HostFieldGrid(fields: List<HostField>, columns: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        var index = 0
        while (index < fields.size) {
            val field = fields[index]
            if (columns <= 1 || field.wide) {
                HostFieldValue(field, Modifier.fillMaxWidth())
                index++
            } else {
                val row = ArrayList<HostField>(columns)
                while (index < fields.size && row.size < columns && !fields[index].wide) {
                    row += fields[index]
                    index++
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { HostFieldValue(it, Modifier.weight(1f)) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** 把毫秒折成车上好读的「天/小时/分/秒」，最粗一级加次一级。 */
@Composable
private fun durationText(millis: Long): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0)
    val days = totalSeconds / 86_400
    val hours = (totalSeconds % 86_400) / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    return when {
        days > 0 -> stringResource(R.string.host_info_duration_days, days, hours)
        hours > 0 -> stringResource(R.string.host_info_duration_hours, hours, minutes)
        minutes > 0 -> stringResource(R.string.host_info_duration_minutes, minutes, seconds)
        else -> stringResource(R.string.host_info_duration_seconds, seconds)
    }
}

@Composable
private fun HostFieldValue(field: HostField, modifier: Modifier = Modifier) {
    val compact = LocalCompact.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            stringResource(field.label),
            style = UiType.footer(compact).copy(fontSize = 11.5.sp),
            color = Palette.Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            field.value ?: "—",
            style = UiType.footer(compact).copy(
                fontSize = if (compact) 12.5.sp else 13.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = if (field.value == null) Palette.Muted else Palette.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Suppress("DEPRECATION")
private fun readHost(context: Context, video: VideoStats?, session: Pair<Int?, Int?>): HostReadings {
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
    val canReadBluetooth = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    val bluetoothName = if (canReadBluetooth) runCatching { readText(bluetooth?.name) }.getOrNull() else null
    // 只数手机类设备，耳机/遥控器不算；读不到权限时缺失显示 —。
    val pairedPhones = if (canReadBluetooth) runCatching {
        bluetooth?.bondedDevices?.count { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE }
    }.getOrNull() else null
    val hotspotOn = runCatching { wifi?.let { SystemHotspotConfig.active(it) } }.getOrNull()
        ?: runCatching { apInterfaceActive() }.getOrNull()?.takeIf { it }
    val wifi5GRaw = runCatching { wifi?.is5GHzBandSupported }.getOrNull()
    val wifiFrequency = info?.frequency?.takeIf { it > 0 }
    val scanHas5G = if (wifi5GRaw != true && !WifiBandPolicy.isFiveGigahertz(wifiFrequency)) {
        runCatching { wifi?.scanResults?.any { WifiBandPolicy.isFiveGigahertz(it.frequency) } }.getOrNull()
    } else {
        null
    }
    val wifi5G = WifiBandPolicy.supportsFiveGigahertz(wifi5GRaw, wifiFrequency, scanHas5G)
    val uptime = SystemClock.elapsedRealtime()
    val cpuModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) readText(Build.SOC_MODEL) else null
    return HostReadings(
        cpu = listOfNotNull(cpuModel ?: readText(Build.HARDWARE), "${Runtime.getRuntime().availableProcessors()} 核").joinToString(" · "),
        memory = memory?.takeIf { it.totalMem > 0 }?.let { capacity(it.availMem, it.totalMem) },
        storage = storage?.takeIf { it.totalBytes > 0 }?.let { capacity(it.availableBytes, it.totalBytes) },
        screen = display?.let { "${it.physicalWidth}×${it.physicalHeight} · ${it.refreshRate.toInt()} Hz" },
        wifi5G = wifi5G,
        wifiFrequency = wifiFrequency,
        ip = ip,
        wifiMac = runCatching { DeviceInfo.systemWifiMac(context) }.getOrNull(),
        bluetoothOn = runCatching { bluetooth?.isEnabled }.getOrNull(),
        bluetoothName = bluetoothName,
        bluetoothMac = runCatching { DeviceInfo.systemBluetoothAddress(context) }.getOrNull(),
        bluetoothMacWarning = runCatching { listOfNotNull(HostBluetoothAddress.snapshot().warningMessage, io.github.dongshull.caro.connection.HostWifiMac.snapshot().warningMessage).joinToString("\n").ifBlank { null } }.getOrNull(),
        video = video,
        wifiRssi = info?.rssi?.takeIf { it in -126..-1 },
        hotspotOn = hotspotOn,
        rooted = RootLogoStatus.detected.value,
        uptimeMs = uptime,
        temperatureC = readBatteryTemperatureC(context),
        pairedPhones = pairedPhones,
        connectionMs = ProjectionClock.millis(session),
    )
}

private val AP_INTERFACE = Regex("(?:ap|softap|swlan)\\d+")

/** 反射读不到热点开关时，用 ap0/softap0/swlan0 这类带本地 IPv4 的接口做旁证。 */
private fun apInterfaceActive(): Boolean =
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
        AP_INTERFACE.matches(iface.name) && iface.isUp &&
            iface.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
    }

/** 设备温度取系统电池温度（安卓车机/投影仪普遍暴露此值）；读不到返回 null。 */
private fun readBatteryTemperatureC(context: Context): Float? {
    val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    val intent = runCatching {
        ContextCompat.registerReceiver(context, null, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }.getOrNull() ?: runCatching { context.registerReceiver(null, filter) }.getOrNull()
    val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
    return if (tenths != Int.MIN_VALUE) tenths / 10f else null
}

/** 本次投屏会话的时长；以首页第一次看到该次投屏 attempt 起算，不伪造连接前的时长。 */
private object ProjectionClock {
    private var key: Pair<Int?, Int?>? = null
    private var startedAt = 0L

    @Synchronized
    fun millis(session: Pair<Int?, Int?>): Long? {
        if (session.first == null && session.second == null) {
            key = null
            startedAt = 0L
            return null
        }
        if (session != key) {
            key = session
            startedAt = SystemClock.elapsedRealtime()
        }
        return (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
    }
}

private fun readText(value: String?): String? = value?.takeUnless { it.isBlank() || it.equals("unknown", true) }
private fun sizeLabel(width: Int, height: Int): String? = if (width > 0 && height > 0) "${width}×$height" else null
private fun capacity(free: Long, total: Long): String =
    String.format(Locale.ROOT, "%.1f / %.1f GiB", free / 1_073_741_824.0, total / 1_073_741_824.0)
