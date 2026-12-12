package io.github.dongshull.caro.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.adb.AdbAuthSnapshot
import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.connection.DeviceInfo
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.device.LocalDeviceProfile
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.bluetooth.BluetoothStatus
import io.github.dongshull.caro.platform.device.DeviceProfilePolicy
import io.github.dongshull.caro.platform.device.PerformanceTier
import io.github.dongshull.caro.projection.api.ProjectionWifiBand
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.update.UpdateState
import io.github.dongshull.caro.wireless.WirelessPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private data class LiveHardwareChannels(
    val loaded: Boolean = false,
    val availMemBytes: Long = 0L,
    val uptimeLabel: String = "",
    val btEnabled: Boolean = false,
    val btLocalMac: String = "",
    val btConnectedSummary: String = "未连接",
    val wifiEnabled: Boolean = false,
    val wifiSsid: String = "",
    val wifiBandActive: String = "",
    val wifiMacNote: String = "Android 6.0+ 系统随机化 MAC",
    val usbSummary: String = "未检测到外设",
    val writeSecureGranted: Boolean = false,
    val a11yListedEnabled: Boolean = false,
)

/**
 * 首页控制坞「车机信息」可折叠卡片（0.3.51 改进 6 信息增强与「更多设置」入口合并版）：
 * - 折叠态升级为两行高信息密度摘要：
 *   - 第一行：`▸ 车机信息  SoC ... · N核 · XG` + `[档位]` 徽章 + 右侧合并的「更多设置」齿轮按钮（≥48dp 热区 + 更新小红点/同行角标）；
 *   - 第二行：`Android X · 内存 XG(可用YG) · W×H · 投屏 fps/Mbps · 频段 · vX.Y.Z`；
 * - 展开态补充车机型号、系统版本、运行时长、热点/P2P 状态、授权通道与蓝牙/Wi-Fi/USB 实时详情，严格在 `Dispatchers.IO` 异步采集；
 * - 蓝牙 MAC 默认中段脱敏（`AA:BB:••:••:EE:FF`），长按切换完整值。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HardwareInfoCard(
    usbTick: Int = 0,
    isSessionActive: Boolean = false,
    onOpenSettings: (() -> Unit)? = null,
    fillHeight: Boolean = false,
    expandedOverride: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val profile = LocalDeviceProfile.current
    val telemetry by DeviceProfile.telemetry.collectAsStateWithLifecycle()
    val updateState = currentUpdateState()
    val liveBtMac by DeviceInfo.bluetoothAddressFlow.collectAsStateWithLifecycle()
    val app = context.applicationContext as? CaroApp
    val adbAuth by (app?.localAdbManager?.authSnapshot?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(AdbAuthSnapshot()) })
    val wirelessState by (app?.wirelessIfCreated?.state?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf<io.github.dongshull.caro.wireless.WirelessUiState?>(null) })
    val a11yConnected by CaroWheelKeyService.connected.collectAsStateWithLifecycle()
    val appSettings = remember(context) { AppSettings(context) }

    var internalExpanded by rememberSaveable(fillHeight) { mutableStateOf(fillHeight) }
    val expanded = expandedOverride ?: internalExpanded
    val toggleExpanded = {
        val next = !expanded
        if (onExpandedChange != null) onExpandedChange(next) else internalExpanded = next
    }
    var revealFullMac by remember { mutableStateOf(false) }
    var channels by remember { mutableStateOf(LiveHardwareChannels()) }

    // 首次组合即在 IO 线程采一次轻量内存与频段信息供两行摘要使用；展开或 USB/无障碍变化时全量刷新，绝不在组合期调 Binder。
    LaunchedEffect(expanded, usbTick, a11yConnected, isSessionActive, liveBtMac) {
        channels = withContext(Dispatchers.IO) {
            if (expanded) sampleLiveChannels(context) else sampleSummaryMetrics(context, channels)
        }
    }

    val hasUpdate = BuildConfig.INCLUDE_UPDATER && (
        updateState is UpdateState.Available ||
            updateState is UpdateState.Downloading ||
            updateState is UpdateState.ReadyToInstall
        )
    val updateBadgeText = when (updateState) {
        is UpdateState.ReadyToInstall -> stringResource(R.string.update_badge_ready)
        is UpdateState.Downloading -> stringResource(R.string.update_badge_downloading_indet)
        else -> stringResource(R.string.update_badge_available)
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

    val s = profile.sample
    val totalMemText = DeviceProfilePolicy.formatMemoryGb(s.totalMemBytes)
    val memSummary = if (channels.availMemBytes > 0L) {
        stringResource(R.string.hw_card_mem_avail, totalMemText, DeviceProfilePolicy.formatMemoryGb(channels.availMemBytes))
    } else {
        stringResource(R.string.hw_card_mem_total, totalMemText)
    }
    val screenSummary = if (s.screenWidthPx > 0 && s.screenHeightPx > 0) {
        "${s.screenWidthPx}×${s.screenHeightPx}"
    } else {
        "—"
    }
    val projSummary = if (isSessionActive && telemetry.active && telemetry.fps > 0) {
        val mbps = String.format(Locale.US, "%.1fMbps", telemetry.bitrateBps / 1_000_000f)
        stringResource(R.string.hw_card_proj_live, telemetry.fps, mbps)
    } else {
        val p = profile.effectiveParams
        val maxMbps = p.maxBitrateBps / 1_000_000
        stringResource(R.string.hw_card_proj_cap, profile.effectiveMaxFps, maxMbps)
    }
    val bandSummary = channels.wifiBandActive.ifBlank {
        when (appSettings.projectionWifiBand) {
            ProjectionWifiBand.BAND_5_GHZ -> "5GHz"
            ProjectionWifiBand.BAND_2_4_GHZ -> "2.4GHz"
            else -> stringResource(R.string.hw_card_band_auto)
        }
    }
    val versionSummary = stringResource(R.string.home_version, BuildConfig.VERSION_NAME)
    val secondLineSummary = "Android ${Build.VERSION.RELEASE} · $memSummary · $screenSummary · $projSummary · $bandSummary · $versionSummary"
    val expandStateDesc = stringResource(if (expanded) R.string.hw_card_state_expanded else R.string.hw_card_state_collapsed)
    val toastMacFull = stringResource(R.string.hw_card_toast_mac_full)
    val toastMacMasked = stringResource(R.string.hw_card_toast_mac_masked)

    val scale = LocalUiScale.current
    val shape = RoundedCornerShape(if (scale.tier == ScreenTier.LARGE_TABLET) Dimens.CardRadius else Dimens.SubCardRadius)
    val padH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 10.dp
        ScreenTier.COMPACT_CAR -> 12.dp
        ScreenTier.STANDARD -> 14.dp
        ScreenTier.LARGE_TABLET -> 18.dp
    }
    val padV = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
        ScreenTier.COMPACT_CAR -> 4.dp
        ScreenTier.STANDARD -> 7.dp
        ScreenTier.LARGE_TABLET -> 10.dp
    }
    val chipIconSize = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> 30.dp
        ScreenTier.COMPACT_CAR -> 32.dp
        ScreenTier.STANDARD -> 36.dp
        ScreenTier.LARGE_TABLET -> 42.dp
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .cockpitGlass(shape)
            .padding(horizontal = padH, vertical = padV),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 头部：彩色渐变芯片图标 + 两行摘要点击展开/收起（≥48dp 热区）+ 右侧合并的「更多设置」滑块按钮（≥48dp 热区）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (scale.tier == ScreenTier.LARGE_TABLET) Dimens.SpaceMd else 10.dp),
        ) {
            GradientIconBadge(
                glyph = Glyphs.CarChip,
                gradient = Palette.TileTeal,
                active = true,
                size = chipIconSize,
                cornerRadius = Dimens.RadiusSm,
            )
            val toggleShape = RoundedCornerShape(Dimens.ChipRadius)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = if (scale.tier == ScreenTier.COMPACT_CAR) 44.dp else 48.dp)
                    .clip(toggleShape)
                    .dpadFocusRing(toggleShape)
                    .semantics {
                        stateDescription = expandStateDesc
                    }
                    .clickable(role = Role.Button) { toggleExpanded() }
                    .padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(if (expanded) R.string.hw_card_title_expanded else R.string.hw_card_title_collapsed),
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = secondLineSummary,
                        style = UiType.footer(true),
                        color = Palette.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasUpdate) {
                        Text(
                            text = updateBadgeText,
                            style = UiType.footer(true).copy(fontWeight = FontWeight.Bold),
                            color = Palette.OnUpdateDot,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Palette.UpdateDot)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            if (onOpenSettings != null) {
                val settingsInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(if (scale.tier == ScreenTier.COMPACT_CAR) 44.dp else 48.dp)
                        .pressScale(settingsInteraction, pressedScale = 0.94f)
                        .clip(CircleShape)
                        .background(Palette.CardElevated)
                        .border(1.dp, Palette.ButtonBorder, CircleShape)
                        .dpadFocusRing(CircleShape)
                        .clickable(
                            interactionSource = settingsInteraction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClick = onOpenSettings,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Glyphs.Sliders,
                        contentDescription = stringResource(R.string.home_dock_more_settings),
                        tint = Palette.Text,
                        modifier = Modifier.size(19.dp),
                    )
                    if (hasUpdate) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 8.dp, end = 8.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(Palette.UpdateDot),
                        )
                    }
                }
            }
        }

        if (expanded) {
            Spacer(Modifier.height(4.dp))
            if (!channels.loaded) {
                // U13：展开态 IO 采集未完成前展示加载占位，避免短暂闪烁默认「未开启 / 未授予」。
                Text(
                    text = stringResource(R.string.hw_card_loading),
                    style = UiType.footer(compact),
                    color = Palette.Muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                val bodyModifier = if (fillHeight) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                } else {
                    Modifier.fillMaxWidth()
                }
                Column(modifier = bodyModifier) {
                    val unknownText = stringResource(R.string.hw_card_v_unknown)
                    val onText = stringResource(R.string.hw_card_v_on)
                    val offText = stringResource(R.string.hw_card_v_off)
                    val adbLabel = when (adbAuth.state) {
                        AdbAuthState.APPROVED -> stringResource(R.string.hw_card_v_adb_approved)
                        AdbAuthState.WAITING_APPROVAL -> stringResource(R.string.hw_card_v_adb_waiting, adbAuth.waitingRemainingSec)
                        AdbAuthState.KEY_STALE -> stringResource(R.string.hw_card_v_adb_stale)
                        AdbAuthState.NOT_APPROVED -> stringResource(R.string.hw_card_v_adb_not_approved)
                        AdbAuthState.ADB_OFF -> stringResource(R.string.hw_card_v_adb_off)
                        AdbAuthState.UNKNOWN -> stringResource(R.string.hw_card_v_adb_unknown)
                    }
                    val a11yLabel = when {
                        a11yConnected -> stringResource(R.string.hw_card_v_a11y_bound)
                        channels.a11yListedEnabled -> stringResource(R.string.hw_card_v_a11y_zombie)
                        else -> offText
                    }
                    val hotspotP2pStatus = when (wirelessState?.phase) {
                        WirelessPhase.WAITING_FOR_SCAN -> stringResource(R.string.hw_card_v_hotspot_scan)
                        WirelessPhase.CONNECTING -> stringResource(R.string.hw_card_v_hotspot_connecting)
                        WirelessPhase.PROJECTING -> stringResource(R.string.hw_card_v_hotspot_projecting, bandSummary)
                        WirelessPhase.PREPARING -> stringResource(R.string.hw_card_v_hotspot_preparing)
                        else -> stringResource(R.string.hw_card_v_hotspot_idle, bandSummary)
                    }

                    // 0. 顶部 2×2 核心状态速览小卡（一眼看全机型/内存/链路/通道，填满双栏右侧不留大片空白）
                    val uptimeText = channels.uptimeLabel.ifBlank { formatUptime(SystemClock.elapsedRealtime()) }
                    val availText = if (channels.availMemBytes > 0L) {
                        DeviceProfilePolicy.formatMemoryGb(channels.availMemBytes)
                    } else {
                        "—"
                    }
                    val adbOk = adbAuth.state == AdbAuthState.APPROVED
                    val channelHighlight = when {
                        adbOk && a11yConnected -> Palette.Positive
                        adbOk || a11yConnected || channels.btEnabled -> Palette.Accent
                        else -> Palette.Muted
                    }
                    val channelShort = buildString {
                        append("ADB ")
                        append(if (adbOk) "✓" else "–")
                        append(" · 无障碍 ")
                        append(if (a11yConnected) "✓" else "–")
                        append(" · 蓝牙 ")
                        append(if (channels.btEnabled) "开" else "关")
                    }
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HardwareMetricCell(
                                label = stringResource(R.string.hw_card_k_model),
                                primary = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                                secondary = "Android ${Build.VERSION.RELEASE} · $uptimeText",
                                modifier = Modifier.weight(1f),
                            )
                            HardwareMetricCell(
                                label = stringResource(R.string.hw_card_k_cpu_mem),
                                primary = "$availText / $totalMemText",
                                secondary = "${s.cpuCores}核 · ${profile.effectiveTier.label}（${profile.score}分）",
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HardwareMetricCell(
                                label = stringResource(R.string.hw_card_k_screen),
                                primary = "$screenSummary @ ${s.refreshRateHz.toInt()}Hz",
                                secondary = "$projSummary · $bandSummary",
                                modifier = Modifier.weight(1f),
                            )
                            HardwareMetricCell(
                                label = stringResource(R.string.hw_card_group_auth),
                                primary = channelShort,
                                secondary = hotspotP2pStatus,
                                primaryColor = channelHighlight,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    // 1. 性能画像与系统运行态
                    HardwareGroupHeader(stringResource(R.string.hw_card_group_profile, profile.hardwareTier.label))
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_tier),
                        "${profile.effectiveTier.label}（基线 ${profile.hardwareTier.label} · ${profile.source.label} · ${profile.score}分）",
                    )
                    HardwareKvRow(stringResource(R.string.hw_card_k_model), "${Build.MANUFACTURER} ${Build.MODEL}")
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_os),
                        "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）· ${channels.uptimeLabel.ifBlank { formatUptime(SystemClock.elapsedRealtime()) }}",
                    )
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_soc),
                        profile.socDisplayName.ifBlank { "${s.socModel.ifBlank { unknownText }} / ${s.hardware.ifBlank { unknownText }}" },
                    )
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_cpu_mem),
                        "${s.cpuCores}核（${if (s.maxCpuFreqKhz > 0) "${s.maxCpuFreqKhz / 1000L}MHz" else unknownText}）· $memSummary",
                    )
                    val avcLabel = when {
                        s.hasHardware1080p60Avc -> "1080p@60 AVC ${stringResource(R.string.hw_card_v_supported)}"
                        s.hasHardware1080pAvc -> "1080p AVC ${stringResource(R.string.hw_card_v_supported)}"
                        else -> "1080p AVC ${stringResource(R.string.hw_card_v_unsupported)}"
                    }
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_gpu),
                        "${s.gpuRenderer.ifBlank { unknownText }} · $avcLabel",
                    )
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_screen),
                        "$screenSummary @ ${s.refreshRateHz.toInt()}Hz · $projSummary",
                    )
                    if (profile.memoryPressureTrimmed) {
                        HardwareKvRow(stringResource(R.string.hw_card_k_trim), stringResource(R.string.hw_card_v_trim))
                    }

                    Spacer(Modifier.height(6.dp))
                    // 2. 授权与通道状态
                    HardwareGroupHeader(stringResource(R.string.hw_card_group_auth))
                    HardwareKvRow(stringResource(R.string.hw_card_k_adb), adbLabel)
                    HardwareKvRow(
                        "WRITE_SECURE_SETTINGS",
                        stringResource(if (channels.writeSecureGranted) R.string.hw_card_v_write_secure_on else R.string.hw_card_v_write_secure_off),
                    )
                    HardwareKvRow(stringResource(R.string.hw_card_k_a11y), a11yLabel)

                    Spacer(Modifier.height(6.dp))
                    // 3. 蓝牙（长按 MAC 切换脱敏/完整值）
                    HardwareGroupHeader(stringResource(R.string.hw_card_group_bt))
                    HardwareKvRow(stringResource(R.string.hw_card_k_bt_adapter), if (channels.btEnabled) onText else offText)
                    val effectiveBtMac = liveBtMac?.takeIf { it.isNotBlank() } ?: channels.btLocalMac
                    val displayBtMac = if (effectiveBtMac.isBlank()) {
                        stringResource(R.string.hw_card_v_bt_mac_restricted)
                    } else if (revealFullMac) {
                        effectiveBtMac
                    } else {
                        DeviceProfilePolicy.maskMac(effectiveBtMac)
                    }
                    HardwareKvRow(
                        key = stringResource(R.string.hw_card_k_bt_mac),
                        value = displayBtMac,
                        modifier = Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = {
                                revealFullMac = !revealFullMac
                                Toast.makeText(
                                    context,
                                    if (revealFullMac) toastMacFull else toastMacMasked,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        ),
                    )
                    HardwareKvRow(stringResource(R.string.hw_card_k_bt_connected), channels.btConnectedSummary)

                    Spacer(Modifier.height(6.dp))
                    // 4. Wi-Fi、热点/P2P 与 USB
                    HardwareGroupHeader(stringResource(R.string.hw_card_group_network))
                    HardwareKvRow(stringResource(R.string.hw_card_k_hotspot), hotspotP2pStatus)
                    HardwareKvRow(
                        stringResource(R.string.hw_card_k_wifi),
                        if (channels.wifiEnabled) "$onText${channels.wifiSsid.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()}" else offText,
                    )
                    HardwareKvRow(stringResource(R.string.hw_card_k_wifi_mac), channels.wifiMacNote)
                    HardwareKvRow(stringResource(R.string.hw_card_k_usb), channels.usbSummary)
                }
            }
        }
    }
}

@Composable
private fun HardwareMetricCell(
    label: String,
    primary: String,
    secondary: String,
    modifier: Modifier = Modifier,
    primaryColor: androidx.compose.ui.graphics.Color = Palette.Text,
) {
    val cellShape = RoundedCornerShape(Dimens.ChipRadius)
    Column(
        modifier = modifier
            .clip(cellShape)
            .background(Palette.CardElevated)
            .border(1.dp, Palette.CardBorder, cellShape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            color = Palette.Muted,
            style = UiType.hardwareMetricLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = primary,
            color = primaryColor,
            style = UiType.hardwareMetricValue,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = secondary,
            color = Palette.Text2,
            style = UiType.hardwareMetricLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HardwareGroupHeader(title: String) {
    Text(
        text = title,
        color = Palette.Accent,
        style = UiType.hardwareDetail,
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
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = key,
            color = Palette.Muted,
            style = UiType.hardwareDetail,
            maxLines = 1,
        )
        Text(
            text = value,
            color = Palette.Text2,
            style = UiType.hardwareDetail,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun formatUptime(elapsedMs: Long): String {
    val totalMin = (elapsedMs / 60_000L).coerceAtLeast(0L)
    val days = totalMin / (24L * 60L)
    val hours = (totalMin % (24L * 60L)) / 60L
    val mins = totalMin % 60L
    return when {
        days > 0 -> "${days}天${hours}小时${mins}分"
        hours > 0 -> "${hours}小时${mins}分"
        else -> "${mins}分钟"
    }
}

@SuppressLint("MissingPermission")
private fun sampleSummaryMetrics(context: Context, previous: LiveHardwareChannels): LiveHardwareChannels {
    val app = context.applicationContext
    val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    val avail = if (am != null && runCatching { am.getMemoryInfo(memInfo) }.isSuccess) memInfo.availMem else previous.availMemBytes
    val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    @Suppress("DEPRECATION")
    val freq = runCatching { wifi?.connectionInfo?.frequency ?: 0 }.getOrDefault(0)
    val activeBand = when {
        freq >= 4900 -> "5GHz"
        freq in 2400..2500 -> "2.4GHz"
        else -> previous.wifiBandActive
    }
    return previous.copy(
        availMemBytes = avail,
        uptimeLabel = formatUptime(SystemClock.elapsedRealtime()),
        wifiBandActive = activeBand,
    )
}

@SuppressLint("MissingPermission", "DiscouragedPrivateApi")
private fun sampleLiveChannels(context: Context): LiveHardwareChannels {
    val app = context.applicationContext
    val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    val availMem = if (am != null && runCatching { am.getMemoryInfo(memInfo) }.isSuccess) memInfo.availMem else 0L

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
    val connInfo = runCatching { wifi?.connectionInfo }.getOrNull()
    @Suppress("DEPRECATION")
    val rawSsid = connInfo?.ssid.orEmpty().trim('"')
    val ssid = if (rawSsid.isBlank() || rawSsid == "<unknown ssid>") "" else rawSsid
    val freq = connInfo?.frequency ?: 0
    val activeBand = when {
        freq >= 4900 -> "5GHz"
        freq in 2400..2500 -> "2.4GHz"
        else -> ""
    }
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
        availMemBytes = availMem,
        uptimeLabel = formatUptime(SystemClock.elapsedRealtime()),
        btEnabled = btEnabled,
        btLocalMac = localBtMac,
        btConnectedSummary = connectedBt,
        wifiEnabled = wifiOn,
        wifiSsid = ssid,
        wifiBandActive = activeBand,
        wifiMacNote = wifiMacNote,
        usbSummary = usbSummary,
        writeSecureGranted = writeSecure,
        a11yListedEnabled = a11yListed,
    )
}
