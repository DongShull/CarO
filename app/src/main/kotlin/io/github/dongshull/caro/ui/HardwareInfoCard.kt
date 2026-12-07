package io.github.dongshull.caro.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.device.DeviceProfilePolicy
import io.github.dongshull.caro.platform.device.PerformanceTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private data class LiveHardwareChannels(
    val loaded: Boolean = false,
    val btEnabled: Boolean = false,
    val btLocalMac: String = "",
    val btConnectedSummary: String = "未连接",
    val wifiEnabled: Boolean = false,
    val wifiSsid: String = "",
    val wifiMacNote: String = "Android 6.0+ 系统随机化 MAC",
    val usbSummary: String = "未检测到外设",
    val writeSecureGranted: Boolean = false,
    val a11yListedEnabled: Boolean = false,
)

/**
 * 首页控制坞底部「车机信息」可折叠卡片（0.3.50 第七章）：
 * - 默认折叠为单行摘要：`▸ 车机信息   SoC msm8953 · 4核 · 2.0G` + `[MID]` 判档标签；
 * - 展开展示分组键值对（性能画像 / 授权与通道 / 系统 / 蓝牙 / Wi-Fi / USB），严格在 IO 协程异步采样，
 *   组合期仅读缓存态，绝不在 `remember {}` 内现场调 Binder；
 * - 蓝牙/Wi-Fi MAC 默认中段脱敏（`AA:BB:••:••:EE:FF`），长按可切换完整值。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HardwareInfoCard(
    usbTick: Int = 0,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val profile = LocalDeviceProfile.current
    val app = context.applicationContext as? CaroApp
    val adbAuth by (app?.localAdbManager?.authSnapshot?.collectAsState()
        ?: remember { mutableStateOf(io.github.dongshull.caro.adb.AdbAuthSnapshot()) })
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()

    var expanded by rememberSaveable { mutableStateOf(false) }
    var revealFullMac by remember { mutableStateOf(false) }
    var channels by remember { mutableStateOf(LiveHardwareChannels()) }

    // 仅在展开、USB 拔插或无障碍状态变化时在 Dispatchers.IO 异步采集蓝牙/Wi-Fi/USB/无障碍状态，不阻塞主线程组合。
    LaunchedEffect(expanded, usbTick, a11yConnected) {
        if (!expanded) return@LaunchedEffect
        channels = withContext(Dispatchers.IO) { sampleLiveChannels(context) }
    }

    val tierTone = when (profile.effectiveTier) {
        PerformanceTier.HIGH -> BadgeTone.POSITIVE
        PerformanceTier.MID -> BadgeTone.ACCENT
        PerformanceTier.LOW -> BadgeTone.WARN
    }
    val tierBadgeText = if (profile.effectiveTier != profile.hardwareTier) {
        "${profile.effectiveTier.label}↓(${profile.hardwareTier.label})"
    } else {
        profile.effectiveTier.label
    }

    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.CardElevated)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 14.dp, vertical = if (compact) 9.dp else 11.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (expanded) "▾ 车机信息" else "▸ 车机信息",
                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
            )
            Text(
                text = profile.compactSummary,
                style = UiType.footer(compact),
                color = Palette.Text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            StatusBadge(tierBadgeText, tierTone)
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                val s = profile.sample
                val adbLabel = when (adbAuth.state) {
                    AdbAuthState.APPROVED -> "已连接（已授权）"
                    AdbAuthState.WAITING_APPROVAL -> "待配对（等待确认 ${adbAuth.waitingRemainingSec}s）"
                    AdbAuthState.KEY_STALE -> "待配对（旧钥匙失效）"
                    AdbAuthState.NOT_APPROVED -> "待配对（未授权）"
                    AdbAuthState.ADB_OFF -> "已禁用（5555 未开）"
                    AdbAuthState.UNKNOWN -> "未检测"
                }
                val a11yLabel = when {
                    a11yConnected -> "已绑定"
                    channels.a11yListedEnabled -> "假启用（需重开关）"
                    else -> "未开启"
                }

                // 1. 性能画像
                HardwareGroupHeader("性能画像 · 判档 ${profile.hardwareTier.label}")
                HardwareKvRow("当前档位", "${profile.effectiveTier.label}（基线 ${profile.hardwareTier.label} · ${profile.source.label} · ${profile.score}分）")
                HardwareKvRow("SoC / 硬件", "${s.socModel.ifBlank { "未知" }} / ${s.hardware.ifBlank { "未知" }}")
                HardwareKvRow(
                    "CPU / 内存",
                    "${s.cpuCores}核（最高 ${if (s.maxCpuFreqKhz > 0) "${s.maxCpuFreqKhz / 1000L}MHz" else "未知"}）· ${DeviceProfilePolicy.formatMemoryGb(s.totalMemBytes)}",
                )
                HardwareKvRow("GPU / 硬解", "${s.gpuRenderer.ifBlank { "未知" }} · 1080p AVC ${if (s.hasHardware1080pAvc) "支持" else "不支持"}")
                if (profile.memoryPressureTrimmed) {
                    HardwareKvRow("动态降档", "内存紧张临时收紧缓冲与动效，稳定 30s 后自动缓升")
                }

                Spacer(Modifier.height(6.dp))
                // 2. 授权与通道状态（第八章 8.2.3）
                HardwareGroupHeader("授权与通道")
                HardwareKvRow("本机 ADB", adbLabel)
                HardwareKvRow("WRITE_SECURE_SETTINGS", if (channels.writeSecureGranted) "已授予（静默写入就绪）" else "未授予（可选一次 pm grant）")
                HardwareKvRow("方向盘无障碍", a11yLabel)

                Spacer(Modifier.height(6.dp))
                // 3. 系统
                HardwareGroupHeader("系统")
                HardwareKvRow("Android", "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
                HardwareKvRow("屏幕", "${s.screenWidthPx}×${s.screenHeightPx} @ ${s.refreshRateHz.toInt()}Hz")

                Spacer(Modifier.height(6.dp))
                // 4. 蓝牙（长按 MAC 切换脱敏/完整值）
                HardwareGroupHeader("蓝牙（长按地址可查看完整值）")
                HardwareKvRow("适配器", if (channels.btEnabled) "已开启" else "未开启")
                val displayBtMac = if (channels.btLocalMac.isBlank()) {
                    "系统限制未读取"
                } else if (revealFullMac) {
                    channels.btLocalMac
                } else {
                    DeviceProfilePolicy.maskMac(channels.btLocalMac)
                }
                HardwareKvRow(
                    key = "本机 BT MAC",
                    value = displayBtMac,
                    modifier = Modifier.combinedClickable(
                        onClick = {},
                        onLongClick = {
                            revealFullMac = !revealFullMac
                            Toast.makeText(
                                context,
                                if (revealFullMac) "已显示完整 MAC 地址" else "已恢复 MAC 隐私脱敏",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    ),
                )
                HardwareKvRow("已连设备", channels.btConnectedSummary)

                Spacer(Modifier.height(6.dp))
                // 5. Wi-Fi 与 USB
                HardwareGroupHeader("Wi-Fi 与 USB")
                HardwareKvRow("Wi-Fi 状态", if (channels.wifiEnabled) "已开启${channels.wifiSsid.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()}" else "未开启")
                HardwareKvRow("Wi-Fi MAC", channels.wifiMacNote)
                HardwareKvRow("USB 外设", channels.usbSummary)
            }
        }
    }
}

@Composable
private fun HardwareGroupHeader(title: String) {
    Text(
        text = title,
        color = Palette.Accent,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
    )
}

@Composable
private fun HardwareKvRow(
    key: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 1.5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = key,
            color = Palette.Muted,
            fontSize = 11.5.sp,
            maxLines = 1,
        )
        Text(
            text = value,
            color = Palette.Text2,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
    }
}

@SuppressLint("MissingPermission", "DiscouragedPrivateApi")
private fun sampleLiveChannels(context: Context): LiveHardwareChannels {
    val app = context.applicationContext
    val btAdapter = BluetoothStatus.adapter(app)
    val btEnabled = runCatching { btAdapter?.isEnabled == true }.getOrDefault(false)
    val localBtMac = runCatching { DeviceInfo.systemBluetoothAddress(app).orEmpty() }.getOrDefault("")
    val canReadBt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    val connectedBt = if (btAdapter != null && btEnabled && canReadBt) {
        val bonded = runCatching { btAdapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val active = bonded.filter { dev ->
            runCatching {
                BluetoothDevice::class.java.getMethod("isConnected").invoke(dev) as? Boolean == true
            }.getOrDefault(false)
        }
        if (active.isEmpty()) {
            "暂无已连设备（已配对 ${bonded.size} 台）"
        } else {
            active.joinToString("、") { d ->
                val n = runCatching { d.name }.getOrNull().orEmpty().ifBlank { "蓝牙设备" }
                val a = DeviceProfilePolicy.maskMac(runCatching { d.address }.getOrNull())
                "$n（$a）"
            }
        }
    } else if (!canReadBt) {
        "需授权「附近设备」读取"
    } else {
        "蓝牙未开启"
    }

    val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val wifiOn = runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
    @Suppress("DEPRECATION")
    val rawSsid = runCatching { wifi?.connectionInfo?.ssid }.getOrNull().orEmpty().trim('"')
    val ssid = if (rawSsid.isBlank() || rawSsid == "<unknown ssid>") "" else rawSsid
    val wifiMacNote = "Android 6.0+ 系统随机化 MAC（隐私保护）"

    val usbMgr = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    val usbDevices = runCatching { usbMgr?.deviceList?.values?.toList().orEmpty() }.getOrDefault(emptyList())
    val usbSummary = if (usbDevices.isEmpty()) {
        "未插入外设"
    } else {
        usbDevices.take(3).joinToString("；") { d ->
            val vid = String.format(Locale.US, "%04X", d.vendorId)
            val pid = String.format(Locale.US, "%04X", d.productId)
            val label = d.productName?.takeIf { it.isNotBlank() } ?: "USB设备"
            "$label ($vid:$pid)"
        }
    }

    val writeSecure = ContextCompat.checkSelfPermission(
        app,
        Manifest.permission.WRITE_SECURE_SETTINGS,
    ) == PackageManager.PERMISSION_GRANTED
    val a11yListed = runCatching { CaroWheelKeyService.isListedEnabled(app) }.getOrDefault(false)

    return LiveHardwareChannels(
        loaded = true,
        btEnabled = btEnabled,
        btLocalMac = localBtMac,
        btConnectedSummary = connectedBt,
        wifiEnabled = wifiOn,
        wifiSsid = ssid,
        wifiMacNote = wifiMacNote,
        usbSummary = usbSummary,
        writeSecureGranted = writeSecure,
        a11yListedEnabled = a11yListed,
    )
}
