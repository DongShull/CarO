package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.core.session.WirelessEndReason
import io.github.dongshull.caro.core.session.WirelessStep as SessionStep
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessEndCause
import io.github.dongshull.caro.wireless.WirelessErrorMapper
import io.github.dongshull.caro.wireless.WirelessNotice
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

// 首页「连接手机」卡片里无线那部分：等扫码时的二维码和分步引导、连接中的状态、按钮。卡片怎么拼见 [HomeScreen]。

/** 首页上和无线连接有关的操作。 */
internal class WirelessActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onShowProjection: () -> Unit,
    /** 去本应用的设置页（填车机蓝牙地址、关「只用数据线连接」）。 */
    val onOpenSettings: () -> Unit,
    /** 去系统里本应用的设置页（权限被永久拒绝时）。 */
    val onOpenAppSettings: () -> Unit,
    val onEnableBluetooth: () -> Unit,
    val onResetTrustStore: () -> Unit,
)

/**
 * 等待扫码浮层（对照原型 v15 `.qr-panel`）：升起在悬索桥中央的半透明玻璃面板，
 * 左侧为白色二维码卡（复用 [QrCodeImage] / [QrCodes]），右侧为标题、三步走引导与六位连接码（复用 [QrPinLayout] / [PinBoxes]）。
 * 窄屏（<420dp）自动切换纵向堆叠，保证 1024×600 / 1280×720 / 1920×1200 / 844×390 全档完整显示不裁切。
 */
@Composable
internal fun StopButton(state: WirelessUiState, actions: WirelessActions, modifier: Modifier = Modifier) {
    PillButton(
        stringResource(R.string.action_stop_scan),
        actions.onStop,
        modifier = modifier,
        primary = false,
        enabled = state.phase != WirelessPhase.STOPPING,
    )
}

/** 独立紧凑二维码白卡（同心圆弧包角取景框）：供宽屏左栏与窄屏堆叠共用。 */
@Composable
internal fun ScanMetaLines(state: WirelessUiState) {
    val compact = LocalCompact.current
    // U13：多行换行时使用固定次级圆角，避免胶囊圆角裁切折行文字。
    val pillShape = RoundedCornerShape(Dimens.SubCardRadius)
    val centered = LocalCenteredText.current
    val beaconText = state.beacon?.let { wirelessBeaconText(it) }
    FlowRow(
        modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .clip(pillShape)
                .background(Palette.CardElevated)
                .border(1.dp, Palette.CardBorder, pillShape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(Glyphs.ScanNetwork, contentDescription = null, tint = Palette.Accent, modifier = Modifier.size(14.dp))
            Text(wirelessNetworkText(state), style = UiType.footer(compact), color = Palette.Text2)
        }
        if (beaconText != null) {
            Row(
                Modifier
                    .clip(pillShape)
                    .background(Palette.CardElevated)
                    .border(1.dp, Palette.CardBorder, pillShape)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(Palette.Positive),
                )
                Text(beaconText, style = UiType.footer(compact), color = Palette.Muted)
            }
        }
    }
    if (state.addressMismatch) Line(stringResource(R.string.wireless_warning_manual_address), Palette.Warn)
    state.notice?.let { Line(wirelessNoticeText(it), Palette.Warn) }
}

/** 二维码外面补的白边占边长的比例（收紧留白同时保证可扫静区）。 */
private const val QR_EXTRA_QUIET = 0.03f

/** 空闲时自动连接没在等的原因里只是说明的那些（要车主处理的在首页上方的提示条里，见 [needsAction]）。 */
@Composable
internal fun WirelessIdleLines(state: WirelessUiState) {
    state.autoHold?.takeUnless { it.needsAction() }?.let { wirelessAutoHoldText(it) }?.let { Line(it, Palette.Muted) }
}

/** 自动连接没在等的原因里，要车主动手处理的（权限、蓝牙、地址、系统不支持、没打开成）。 */
internal fun AutoHold.needsAction(): Boolean = when (this) {
    AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.HOTSPOT_UNSUPPORTED, AutoHold.IDENTITY_MISSING,
    AutoHold.BLUETOOTH_OFF, AutoHold.PERMISSIONS_MISSING, AutoHold.ADVERTISING_UNSUPPORTED,
    AutoHold.BLUETOOTH_ADDRESS_MISSING, AutoHold.START_FAILED,
    -> true
    else -> false
}

/** 首页卡片里文字是否居中（状态页居中，宽屏等扫码时右栏靠左）。 */
internal val LocalCenteredText = compositionLocalOf { false }

/** 卡片里的一行小字（说明、提醒）。 */
@Composable
internal fun Line(text: String, color: Color) {
    val center = LocalCenteredText.current
    Text(
        text,
        style = UiType.hint,
        color = color,
        textAlign = if (center) TextAlign.Center else TextAlign.Start,
        modifier = Modifier.padding(top = 6.dp).then(if (center) Modifier.fillMaxWidth() else Modifier),
    )
}

/** 无线连接中的按钮：投屏时「回到投屏画面」+「断开投屏」，断开中显示「断开中…」。 */
@Composable
internal fun WirelessActiveButtons(state: WirelessUiState, actions: WirelessActions) {
    if (state.phase == WirelessPhase.PROJECTING) {
        PillButton(stringResource(R.string.action_show_projection), actions.onShowProjection, glyph = Glyphs.Monitor)
    }
    val stopLabel = when (state.phase) {
        WirelessPhase.PROJECTING -> R.string.action_disconnect_projection
        WirelessPhase.STOPPING -> R.string.action_stopping
        else -> R.string.action_cancel_connection
    }
    PillButton(
        stringResource(stopLabel),
        actions.onStop,
        primary = false,
        enabled = state.phase != WirelessPhase.STOPPING,
    )
}

/** 空闲时的按钮：「开始连接」；缺权限、蓝牙没开等时换成去处理的按钮。 */
@Composable
internal fun WirelessIdleButtons(
    state: WirelessUiState,
    identityLoaded: Boolean,
    actions: WirelessActions,
    primaryModifier: Modifier = Modifier,
) {
    val start = stringResource(R.string.home_connect_start)
    when (val notice = state.notice) {
        is WirelessNotice.PermissionsDenied -> if (notice.permanently) {
            PillButton(stringResource(R.string.wireless_action_app_settings), actions.onOpenAppSettings, modifier = primaryModifier)
            PillButton(start, actions.onStart, primary = false, glyph = Glyphs.StartWireless)
        } else {
            PillButton(stringResource(R.string.wireless_action_grant), actions.onStart, modifier = primaryModifier)
        }
        WirelessNotice.BluetoothOff -> {
            PillButton(stringResource(R.string.wireless_action_enable_bt), actions.onEnableBluetooth, modifier = primaryModifier)
            PillButton(start, actions.onStart, primary = false, glyph = Glyphs.StartWireless)
        }
        WirelessNotice.BluetoothAddressMissing ->
            PillButton(stringResource(R.string.wireless_action_fill_bt), actions.onOpenSettings, modifier = primaryModifier)
        is WirelessNotice.TrustStoreCorrupt ->
            PillButton(stringResource(R.string.action_reset_trust), actions.onResetTrustStore, modifier = primaryModifier)
        is WirelessNotice.Ended -> {
            val failedReason = ((notice.cause as? WirelessEndCause.Session)?.reason as? WirelessEndReason.Failed)
                ?.takeIf { it.step == SessionStep.WIFI_NETWORK }
            val mapped = WirelessErrorMapper.classify(failedReason?.detail, Build.VERSION.SDK_INT)
            val context = LocalContext.current
            val locOpenFailed = stringResource(R.string.auth_location_open_failed)
            when (mapped?.action) {
                WirelessErrorMapper.QuickAction.OPEN_LOCATION_SETTINGS -> {
                    PillButton(
                        stringResource(R.string.wireless_action_open_location),
                        onClick = {
                            val opened = listOf(
                                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            ).any { intent ->
                                try {
                                    context.startActivity(intent)
                                    true
                                } catch (_: ActivityNotFoundException) {
                                    false
                                } catch (_: SecurityException) {
                                    false
                                }
                            }
                            if (!opened) Toast.makeText(context, locOpenFailed, Toast.LENGTH_LONG).show()
                        },
                        modifier = primaryModifier,
                    )
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.StartWireless)
                }
                WirelessErrorMapper.QuickAction.REQUEST_PERMISSIONS -> {
                    PillButton(stringResource(R.string.wireless_action_grant), actions.onStart, modifier = primaryModifier)
                }
                WirelessErrorMapper.QuickAction.OPEN_APP_DETAILS -> {
                    PillButton(stringResource(R.string.wireless_action_app_settings), actions.onOpenAppSettings, modifier = primaryModifier)
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.StartWireless)
                }
                WirelessErrorMapper.QuickAction.OPEN_CARO_SETTINGS -> {
                    PillButton(stringResource(R.string.home_banner_open_settings), actions.onOpenSettings, modifier = primaryModifier)
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.StartWireless)
                }
                null -> PillButton(start, actions.onStart, modifier = primaryModifier, enabled = identityLoaded, wide = true, glyph = Glyphs.StartWireless)
            }
        }
        else -> PillButton(start, actions.onStart, modifier = primaryModifier, enabled = identityLoaded, wide = true, glyph = Glyphs.StartWireless)
    }
}
