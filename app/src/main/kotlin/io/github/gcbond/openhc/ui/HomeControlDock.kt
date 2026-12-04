package io.github.gcbond.openhc.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.ExtensionUiSnapshot
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.update.AppUpdater
import io.github.gcbond.openhc.update.UpdateState
import io.github.gcbond.openhc.wifi.CarHotspotAutoPreferences
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

/** 座舱快捷控制坞：连接模式卡 + 可选插线胶囊 + 2×2 快捷控制磁贴 + 底部更多设置条（横竖屏统一）。 */
@Composable
internal fun CockpitControlDock(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    prefs: WirelessPreferences,
    appSettings: AppSettings,
    clarityPrefs: ClarityPreferences,
    audioPrefs: AudioPreferences,
    carHotspotAutoPrefs: CarHotspotAutoPreferences,
    bootOn: Boolean,
    onToggleBoot: () -> Unit,
    wiredOnly: Boolean,
    plugged: Boolean,
    identityLoaded: Boolean,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    onOpenSettings: () -> Unit,
    fillHeight: Boolean,
    narrowStrip: Boolean,
    modifier: Modifier = Modifier,
    activeExt: ExtensionUiSnapshot? = null,
    extensionActions: ExtensionHomeActions = ExtensionHomeActions(),
) {
    val compact = LocalCompact.current
    val context = LocalContext.current
    val isSessionActive = if (activeExt != null) {
        activeExt.state.isActive
    } else {
        wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE
    }
    val nextConnectToast = stringResource(R.string.home_tile_next_connect_toast)

    var connectOnBt by remember(prefs, wired.phase, wireless.phase, wiredOnly) { mutableStateOf(prefs.connectOnBluetooth) }
    var audioOn by remember(audioPrefs, wired.phase, wireless.phase, activeExt?.state?.phase) { mutableStateOf(audioPrefs.enabled) }
    var clarity by remember(clarityPrefs, wired.phase, wireless.phase) { mutableStateOf(clarityPrefs.clarity) }
    var fullScreenOn by remember(appSettings, activeExt?.state?.phase) { mutableStateOf(appSettings.fullScreen) }

    val knownCount = prefs.knownPhoneList.size
    val modeShort = when {
        prefs.carHotspot && carHotspotAutoPrefs.enabled -> stringResource(R.string.home_mode_short_car_auto)
        prefs.carHotspot -> stringResource(R.string.home_mode_short_car)
        prefs.wifiDirect -> stringResource(R.string.home_mode_short_direct)
        else -> stringResource(R.string.home_mode_short_hotspot)
    }
    val modeTitle = if (wiredOnly) {
        stringResource(R.string.home_dock_wired_only_title)
    } else {
        stringResource(R.string.home_dock_connection_title, modeShort)
    }
    val modeBadge: Pair<String, BadgeTone> = when {
        wireless.phase == WirelessPhase.PROJECTING -> stringResource(R.string.home_badge_projecting) to BadgeTone.POSITIVE
        wireless.phase != WirelessPhase.IDLE -> stringResource(R.string.home_badge_connecting) to BadgeTone.ACCENT
        wiredOnly -> stringResource(R.string.home_badge_wired_only) to BadgeTone.NEUTRAL
        connectOnBt -> stringResource(R.string.home_card_badge_auto_on) to BadgeTone.POSITIVE
        else -> stringResource(R.string.home_card_badge_auto_off) to BadgeTone.NEUTRAL
    }
    val modeSub = buildString {
        if (!wiredOnly) {
            append(
                if (knownCount > 0) {
                    stringResource(R.string.home_card_known_phones, knownCount)
                } else {
                    stringResource(R.string.home_card_no_known_phones)
                },
            )
            if (!plugged) {
                append(" · ")
                append(stringResource(R.string.home_dock_wired_ready_inline))
            }
        } else {
            append(stringResource(R.string.home_dock_wired_ready_inline))
        }
    }

    val spacing = if (compact) 10.dp else 12.dp
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        // A. 顶部实时连接模式卡（HiCar 与所有扩展协议共用同款卡片）
        if (activeExt != null) {
            val extBadge = extensionStatusBadge(activeExt)
            val extSub = when {
                activeExt.state.isActive -> buildString {
                    activeExt.state.deviceName?.let { append(it).append(" · ") }
                    append(activeExt.state.statusDetail ?: activeExt.protocol.summary)
                }
                else -> activeExt.selectedMode?.description?.takeIf { it.isNotBlank() } ?: activeExt.protocol.summary
            }
            LiveConnectionCard(
                glyph = if (activeExt.isWiredMode) Glyphs.Plug else Glyphs.Wifi,
                title = activeExt.selectedMode?.label ?: activeExt.protocol.displayName,
                subtitle = extSub,
                badge = extBadge.first,
                badgeTone = extBadge.second,
                highlighted = activeExt.state.isActive,
                onClick = {
                    if (!activeExt.state.isActive && activeExt.credentialsReady) {
                        extensionActions.onStart(activeExt.protocol.id)
                    } else {
                        onOpenSettings()
                    }
                },
            )
        } else {
            LiveConnectionCard(
                glyph = if (wiredOnly) Glyphs.Plug else Glyphs.Wifi,
                title = modeTitle,
                subtitle = modeSub,
                badge = modeBadge.first,
                badgeTone = modeBadge.second,
                highlighted = wireless.phase != WirelessPhase.IDLE || wired.phase != Phase.IDLE,
                onClick = {
                    if (!wiredOnly && !isSessionActive && identityLoaded) {
                        wirelessActions.onStart()
                    } else {
                        onOpenSettings()
                    }
                },
            )
        }

        // A2. 独立兄弟胶囊：检测到有线手机且空闲时一键启动有线（绝不嵌套在上方卡片内，兼容遥控器焦点）
        if (activeExt == null && plugged && !isSessionActive) {
            WiredPluggedPill(onClick = actions.onStart)
        }

        // B. 中央 2×2 可操作快捷控制磁贴（三段式排版：车机声音 / 开机自启等通用设置全部共用）
        val clarityMb = (clarity.bitrate ?: 0) / 1_000_000
        val clarityValue = when (clarity) {
            VideoClarity.STANDARD -> stringResource(R.string.settings_clarity_standard_short)
            VideoClarity.HIGH -> stringResource(R.string.settings_clarity_high_short)
            VideoClarity.HIGHEST -> stringResource(R.string.settings_clarity_highest_short)
        }
        val claritySub = when (clarity) {
            VideoClarity.STANDARD -> stringResource(R.string.home_tile_clarity_standard)
            VideoClarity.HIGH -> stringResource(R.string.home_tile_clarity_high, clarityMb)
            VideoClarity.HIGHEST -> stringResource(R.string.home_tile_clarity_highest, clarityMb)
        }
        val clarityLevel = VideoClarity.entries.indexOf(clarity) + 1

        val gridModifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth()
        val rowModifier: ColumnScope.() -> Modifier = {
            if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth().height(IntrinsicSize.Min)
        }
        val tileModifier: RowScope.() -> Modifier = {
            if (fillHeight) {
                Modifier.weight(1f).fillMaxHeight()
            } else {
                Modifier.weight(1f).fillMaxHeight().heightIn(min = if (compact) 116.dp else 132.dp)
            }
        }

        Column(
            gridModifier,
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            Row(
                rowModifier(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                if (activeExt != null) {
                    val modes = activeExt.modes
                    val selectedIdx = modes.indexOfFirst { it.id == activeExt.selectedModeId }.coerceAtLeast(0)
                    val canSwitchMode = modes.size > 1 && !activeExt.state.isActive
                    QuickControlTile(
                        glyph = if (activeExt.isWiredMode) Glyphs.Plug else Glyphs.Wifi,
                        title = stringResource(R.string.extensions_mode_title),
                        value = activeExt.selectedMode?.label ?: activeExt.protocol.displayName,
                        subtitle = stringResource(
                            if (activeExt.state.isActive) R.string.extensions_tile_mode_locked else R.string.extensions_tile_mode_switch,
                        ),
                        active = !activeExt.state.isActive,
                        enabled = canSwitchMode,
                        role = Role.Button,
                        trailing = {
                            if (modes.size > 1) {
                                TierBars(level = selectedIdx + 1, total = modes.size)
                            }
                        },
                        onClick = {
                            if (canSwitchMode) {
                                val next = modes[(selectedIdx + 1) % modes.size]
                                extensionActions.onSelectMode(activeExt.protocol.id, next.id)
                            }
                        },
                        modifier = tileModifier(),
                    )
                } else {
                    QuickControlTile(
                        glyph = Glyphs.AutoLink,
                        title = stringResource(R.string.home_tile_auto_reconnect),
                        value = when {
                            wiredOnly -> stringResource(R.string.home_tile_state_off)
                            connectOnBt -> stringResource(R.string.home_tile_auto_on)
                            else -> stringResource(R.string.home_tile_auto_off)
                        },
                        subtitle = when {
                            wiredOnly -> stringResource(R.string.home_tile_auto_disabled)
                            connectOnBt -> if (knownCount > 0) stringResource(R.string.home_card_known_phones, knownCount) else stringResource(R.string.home_card_no_known_phones)
                            else -> stringResource(R.string.home_tile_auto_off)
                        },
                        active = !wiredOnly && connectOnBt,
                        enabled = !wiredOnly,
                        role = Role.Switch,
                        trailing = {
                            TileStateTag(
                                text = stringResource(if (!wiredOnly && connectOnBt) R.string.home_tile_state_on else R.string.home_tile_state_off),
                                active = !wiredOnly && connectOnBt,
                            )
                        },
                        onClick = {
                            val next = !connectOnBt
                            connectOnBt = next
                            prefs.connectOnBluetooth = next
                            Log.i("OpenHC-App", "首页快捷开关：自动连接手机改为 ${if (next) "开启" else "关闭"}")
                            (context.applicationContext as? OpenHcApp)?.wireless?.onConnectOnBluetoothChanged()
                        },
                        modifier = tileModifier(),
                    )
                }
                QuickControlTile(
                    glyph = if (audioOn) Glyphs.Speaker else Glyphs.SpeakerOff,
                    title = stringResource(R.string.home_tile_audio),
                    value = if (audioOn) {
                        if (activeExt != null) stringResource(R.string.home_tile_state_on) else audioPrefs.codec.label
                    } else {
                        stringResource(R.string.home_tile_audio_off)
                    },
                    subtitle = if (audioOn) {
                        if (activeExt != null) {
                            stringResource(R.string.home_tile_audio)
                        } else {
                            stringResource(R.string.home_tile_audio_on, audioPrefs.codec.label)
                        }
                    } else {
                        stringResource(R.string.home_tile_audio_off)
                    },
                    active = audioOn,
                    role = Role.Switch,
                    trailing = {
                        TileStateTag(
                            text = stringResource(if (audioOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                            active = audioOn,
                        )
                    },
                    onClick = {
                        val next = !audioOn
                        audioOn = next
                        audioPrefs.enabled = next
                        Log.i("OpenHC-App", "首页快捷开关：车机声音改为 ${if (next) "开启" else "关闭"}")
                        if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                    },
                    modifier = tileModifier(),
                )
            }
            Row(
                rowModifier(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
            ) {
                if (activeExt != null) {
                    QuickControlTile(
                        glyph = Glyphs.Monitor,
                        title = stringResource(R.string.home_tile_fullscreen_title),
                        value = stringResource(if (fullScreenOn) R.string.home_tile_fullscreen_on else R.string.home_tile_fullscreen_off),
                        subtitle = stringResource(if (fullScreenOn) R.string.home_tile_fullscreen_on_sub else R.string.home_tile_fullscreen_off_sub),
                        active = fullScreenOn,
                        role = Role.Switch,
                        trailing = {
                            TileStateTag(
                                text = stringResource(if (fullScreenOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                                active = fullScreenOn,
                            )
                        },
                        onClick = {
                            val next = !fullScreenOn
                            fullScreenOn = next
                            appSettings.fullScreen = next
                            Log.i("OpenHC-App", "首页快捷开关：全屏显示改为 ${if (next) "开启" else "关闭"}")
                            if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                        },
                        modifier = tileModifier(),
                    )
                } else {
                    QuickControlTile(
                        glyph = Glyphs.Monitor,
                        title = stringResource(R.string.home_tile_clarity),
                        value = clarityValue,
                        subtitle = claritySub,
                        active = clarity != VideoClarity.STANDARD,
                        role = Role.Button,
                        trailing = { TierBars(level = clarityLevel, total = VideoClarity.entries.size) },
                        onClick = {
                            val entries = VideoClarity.entries
                            val next = entries[(entries.indexOf(clarity) + 1) % entries.size]
                            clarity = next
                            clarityPrefs.clarity = next
                            Log.i("OpenHC-App", "首页快捷开关：投屏清晰度改为 ${next.name}")
                            if (isSessionActive) Toast.makeText(context, nextConnectToast, Toast.LENGTH_SHORT).show()
                        },
                        modifier = tileModifier(),
                    )
                }
                QuickControlTile(
                    glyph = Glyphs.Power,
                    title = stringResource(R.string.home_tile_boot),
                    value = stringResource(if (bootOn) R.string.home_tile_boot_on else R.string.home_tile_boot_off),
                    subtitle = stringResource(R.string.settings_boot_summary),
                    active = bootOn,
                    positiveTone = true,
                    role = Role.Switch,
                    trailing = {
                        TileStateTag(
                            text = stringResource(if (bootOn) R.string.home_tile_state_on else R.string.home_tile_state_off),
                            active = bootOn,
                            positive = true,
                        )
                    },
                    onClick = onToggleBoot,
                    modifier = tileModifier(),
                )
            }
        }

        // C. 底部精简「更多设置」与版本号入口条
        MoreSettingsStrip(
            scalePercent = appSettings.uiScalePercent,
            showHint = !narrowStrip,
            onClick = onOpenSettings,
        )
    }
}

@Composable
private fun LiveConnectionCard(
    glyph: ImageVector,
    title: String,
    subtitle: String,
    badge: String,
    badgeTone: BadgeTone,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val borderColor = if (highlighted) Palette.TileActiveBorder else Palette.CardBorder
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.985f)
            .clip(shape)
            .background(if (highlighted) Palette.TileActive else Palette.Card)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, borderColor, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = if (compact) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconTile(
            glyph = glyph,
            large = false,
            tint = if (highlighted) Palette.Accent else Palette.Text2,
            background = if (highlighted) Palette.Tint else Palette.CardElevated,
        )
        Column(Modifier.weight(1f)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    title,
                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                StatusBadge(badge, badgeTone)
            }
            Text(
                subtitle,
                style = UiType.footer(compact),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun WiredPluggedPill(onClick: () -> Unit) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.98f)
            .clip(shape)
            .background(Palette.TilePositive)
            .border(1.dp, Palette.TilePositiveBorder, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 9.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Glyphs.Plug, contentDescription = null, tint = Palette.Positive, modifier = Modifier.size(18.dp))
        Text(
            stringResource(R.string.home_dock_wired_plugged_action),
            style = UiType.action(compact).copy(fontWeight = FontWeight.SemiBold),
            color = Palette.Positive,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Glyphs.Chevron, contentDescription = null, tint = Palette.Positive, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun QuickControlTile(
    glyph: ImageVector,
    title: String,
    value: String,
    subtitle: String,
    active: Boolean,
    role: Role,
    trailing: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    positiveTone: Boolean = false,
) {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val targetBg = when {
        !enabled -> Palette.Card
        active && positiveTone -> Palette.TilePositive
        active -> Palette.TileActive
        else -> Palette.Card
    }
    val targetBorder = when {
        !enabled -> Palette.CardBorder
        active && positiveTone -> Palette.TilePositiveBorder
        active -> Palette.TileActiveBorder
        else -> Palette.CardBorder
    }
    val targetIconBg = when {
        !enabled -> Palette.CardElevated
        active && positiveTone -> Palette.Positive
        active -> Palette.Accent
        else -> Palette.CardElevated
    }
    val targetIconTint = when {
        !enabled -> Palette.Muted
        active -> Palette.OnAccent
        else -> Palette.Text2
    }
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = tween(160), label = "tile_bg")
    val border by animateColorAsState(targetValue = targetBorder, animationSpec = tween(160), label = "tile_border")
    val iconBg by animateColorAsState(targetValue = targetIconBg, animationSpec = tween(160), label = "tile_icon_bg")
    val iconTint by animateColorAsState(targetValue = targetIconTint, animationSpec = tween(160), label = "tile_tint")

    Column(
        modifier
            .alpha(if (enabled) 1f else 0.45f)
            .pressScale(interactionSource, enabled = enabled, pressedScale = 0.965f)
            .clip(shape)
            .background(bg)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, border, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = role,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = if (compact) 12.dp else 16.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier
                    .size(if (compact) 36.dp else 40.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph, contentDescription = null, tint = iconTint, modifier = Modifier.size(if (compact) 19.dp else 21.dp))
            }
            trailing()
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = UiType.footer(compact).copy(fontWeight = FontWeight.Medium),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = UiType.status.copy(fontSize = if (compact) 17.sp else 20.sp),
                color = Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = UiType.footer(compact),
                color = if (active) Palette.Text2 else Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun TileStateTag(text: String, active: Boolean, positive: Boolean = false) {
    val fg = when {
        active && positive -> Palette.Positive
        active -> Palette.Accent
        else -> Palette.Muted
    }
    val bg = when {
        active && positive -> Palette.PositiveBackground
        active -> Palette.Tint
        else -> Palette.CardElevated
    }
    Text(
        text = text,
        style = UiType.footer(true).copy(fontWeight = FontWeight.SemiBold),
        color = fg,
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** 清晰度三段式能量条：远距离大屏一眼辨识当前画质档位。 */
@Composable
private fun TierBars(level: Int, total: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 1..total) {
            Box(
                Modifier
                    .size(width = 14.dp, height = 5.dp)
                    .clip(CircleShape)
                    .background(if (i <= level) Palette.Accent else Palette.Muted.copy(alpha = 0.28f)),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MoreSettingsStrip(scalePercent: Int, showHint: Boolean, onClick: () -> Unit) {
    val compact = LocalCompact.current
    val context = LocalContext.current
    var showRescueDialog by remember { mutableStateOf(false) }
    val hotPatchManager = remember(context) { (context.applicationContext as? OpenHcApp)?.hotPatchManager }
    val hotPatchState by (hotPatchManager?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(io.github.gcbond.openhc.hotpatch.HotPatchUiState()) }).collectAsState()
    val updateState by AppUpdater.state.collectAsState()
    val hasHotUpdate = BuildConfig.INCLUDE_UPDATER && (
        hotPatchState.updatableCount > 0 ||
            hotPatchState.downloadingModule != null ||
            hotPatchState.pendingColdRestart
        )
    val hasApkUpdate = BuildConfig.INCLUDE_UPDATER && (
        updateState is UpdateState.Available ||
            updateState is UpdateState.Downloading ||
            updateState is UpdateState.ReadyToInstall
        )
    val hasUpdate = hasHotUpdate || hasApkUpdate
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    val hint = if (scalePercent != 100) {
        stringResource(R.string.home_chip_scale, scalePercent) + " · " + stringResource(R.string.home_dock_more_hint)
    } else {
        stringResource(R.string.home_dock_more_hint)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.985f)
            .clip(shape)
            .background(Palette.Card)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, Palette.CardBorder, shape)
            .dpadFocusRing(shape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
                onLongClick = { showRescueDialog = true },
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Glyphs.Gear, contentDescription = null, tint = Palette.Muted, modifier = Modifier.size(16.dp))
        Text(
            stringResource(R.string.home_dock_more_settings),
            style = UiType.action(compact).copy(fontWeight = FontWeight.Medium),
            color = Palette.Text,
            maxLines = 1,
            modifier = if (showHint) Modifier else Modifier.weight(1f),
        )
        if (showHint) {
            Text(
                hint,
                style = UiType.footer(compact),
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (hasUpdate) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Palette.UpdateDot),
                )
            }
            Box(contentAlignment = Alignment.CenterEnd) {
                Text(
                    stringResource(R.string.home_version, BuildConfig.VERSION_NAME),
                    style = UiType.footer(compact).copy(
                        fontWeight = if (hasUpdate) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (hasUpdate) Palette.Text else Palette.Muted,
                    maxLines = 1,
                    modifier = Modifier.padding(
                        top = if (hasUpdate) 6.dp else 0.dp,
                        end = if (hasUpdate) 38.dp else 0.dp,
                    ),
                )
                if (hasUpdate) {
                    val badgeText = when {
                        hotPatchState.pendingColdRestart -> stringResource(R.string.hotpatch_card_badge_pending)
                        hotPatchState.downloadingModule != null -> stringResource(R.string.update_badge_downloading_indet)
                        hotPatchState.updatableCount > 0 -> stringResource(R.string.hotpatch_card_badge_available)
                        updateState is UpdateState.ReadyToInstall -> stringResource(R.string.update_badge_ready)
                        updateState is UpdateState.Downloading -> stringResource(R.string.update_badge_downloading_indet)
                        else -> stringResource(R.string.update_badge_available)
                    }
                    Text(
                        text = badgeText,
                        style = UiType.footer(true).copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(y = (-2).dp)
                            .clip(CircleShape)
                            .background(Palette.UpdateDot)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }
        Icon(Glyphs.Chevron, contentDescription = null, tint = Palette.Muted, modifier = Modifier.size(16.dp))
    }
    if (showRescueDialog) {
        HotPatchRescueDialog(
            onDismiss = { showRescueDialog = false },
            onConfirm = {
                showRescueDialog = false
                (context.applicationContext as? OpenHcApp)?.hotPatchManager?.emergencyResetAll()
            },
        )
    }
}
