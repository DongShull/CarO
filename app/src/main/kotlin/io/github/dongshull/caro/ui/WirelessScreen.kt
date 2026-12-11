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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
 * 等扫码：[wide] 时二维码和连接码在左（精致白卡 + 观景框四角线 + 粗体连接码）、时间轴分步引导在右；
 * 否则二维码在上、引导在下；底下「停止」。[fillHeight] 为假时（整页滚动）不占满高度。
 */
@Composable
internal fun ColumnScope.WirelessScanContent(
    state: WirelessUiState,
    qr: String,
    actions: WirelessActions,
    fillHeight: Boolean,
    wide: Boolean,
) {
    val compact = LocalCompact.current
    val stopFocus = remember { FocusRequester() }
    val view = LocalView.current
    LaunchedEffect(Unit) {
        if (!view.isInTouchMode) {
            runCatching { stopFocus.requestFocus() }
        }
    }

    BoxWithConstraints(
        if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
    ) {
        // 0.3.52 改进 1：宽屏卡片采用「上排左右双栏（左二维码白卡 | 右三步走）+ 下排连接码独占全宽一行」。
        val cardWide = wide && fillHeight && maxWidth >= 540.dp
        if (cardWide) {
            val pin = state.pinCode
            val cardWidthDp = maxWidth.value
            val gapDp = if (compact) 12f else 18f
            val qrColWidthDp = ((cardWidthDp - gapDp) * (0.84f / 2.0f)).coerceAtLeast(1f)
            val splitSize = QrPinLayout.planWideSplit(
                cardWidth = cardWidthDp,
                qrColumnWidth = qrColWidthDp,
                totalHeight = maxHeight.value,
                digits = pin?.length ?: 0,
                compact = compact,
            )
            Column(Modifier.fillMaxHeight().fillMaxWidth()) {
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(0.84f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        QrCodeCard(qr = qr, qrSizeDp = splitSize.qr)
                    }
                    Spacer(Modifier.width(gapDp.dp))
                    Column(
                        Modifier
                            .weight(1.16f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CockpitLinkTotem(mode = TotemMode.CONNECTING, wired = false, diameter = 30.dp)
                            Text(
                                wirelessPhaseTitle(state),
                                style = UiType.cardTitle(compact),
                                color = Palette.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                        ScanStepGuide()
                        Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                        ScanMetaLines(state)
                        Spacer(Modifier.height(if (compact) 8.dp else 12.dp))
                        StopButton(state, actions, Modifier.focusRequester(stopFocus))
                    }
                }
                if (pin != null && splitSize.pinBox > 0f) {
                    Spacer(Modifier.height(splitSize.pinTop.dp))
                    PinBoxes(
                        pin = pin,
                        box = splitSize.pinBox.dp,
                        gap = splitSize.pinGap.dp,
                        modifier = Modifier.fillMaxWidth(),
                        description = stringResource(R.string.home_pin_description, pin),
                    )
                    Spacer(Modifier.height(QrPinLayout.QR_MARGIN.dp))
                }
            }
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CockpitLinkTotem(mode = TotemMode.CONNECTING, wired = false, diameter = 30.dp)
                    Text(
                        wirelessPhaseTitle(state),
                        style = UiType.cardTitle(compact),
                        color = Palette.Text,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                BoxWithConstraints(
                    (if (fillHeight) Modifier.weight(1f) else Modifier)
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val pin = state.pinCode
                    val height = if (constraints.hasBoundedHeight) maxHeight.value else Float.POSITIVE_INFINITY
                    QrAndPin(qr, pin, QrPinLayout.plan(maxWidth.value, height, pin?.length ?: 0, compact))
                }
                CompositionLocalProvider(LocalCenteredText provides true) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        BodyText(wirelessHint(state))
                        ScanMetaLines(state)
                        Spacer(Modifier.height(if (compact) 10.dp else 14.dp))
                        StopButton(state, actions, Modifier.focusRequester(stopFocus))
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanStepGuide() {
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(Dimens.SubCardRadius)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.CardElevated)
            .topEdgeSheen(Dimens.SubCardRadius)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 14.dp, vertical = if (compact) 10.dp else 12.dp),
    ) {
        ScanStepRow(
            number = "1",
            title = stringResource(R.string.home_scan_step1_title),
            desc = stringResource(R.string.home_scan_step1_desc),
            showConnector = true,
        )
        ScanStepRow(
            number = "2",
            title = stringResource(R.string.home_scan_step2_title),
            desc = stringResource(R.string.home_scan_step2_desc),
            showConnector = true,
        )
        ScanStepRow(
            number = "3",
            title = stringResource(R.string.home_scan_step3_title),
            desc = stringResource(R.string.home_scan_step3_desc),
            showConnector = false,
        )
    }
}

@Composable
private fun ScanStepRow(number: String, title: String, desc: String, showConnector: Boolean) {
    val compact = LocalCompact.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .size(if (compact) 18.dp else 20.dp)
                    .clip(CircleShape)
                    .background(Palette.Tint),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    number,
                    style = UiType.footer(compact).copy(fontWeight = FontWeight.Bold),
                    color = Palette.Accent,
                    maxLines = 1,
                )
            }
            if (showConnector) {
                Box(
                    Modifier
                        .padding(vertical = 2.dp)
                        .width(1.dp)
                        .height(if (compact) 10.dp else 14.dp)
                        .background(Palette.Divider),
                )
            }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(bottom = if (showConnector) (if (compact) 4.dp else 6.dp) else 0.dp),
        ) {
            Text(
                title,
                style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text,
                maxLines = 1,
            )
            Text(
                desc,
                style = UiType.footer(compact),
                color = Palette.Muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun StopButton(state: WirelessUiState, actions: WirelessActions, modifier: Modifier = Modifier) {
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
private fun QrCodeCard(qr: String, qrSizeDp: Float) {
    val qrCorner = Dimens.RadiusMd
    val qrPad = 6.dp
    val qrShape = RoundedCornerShape(qrCorner)
    val bracketColor = Palette.Accent.copy(alpha = 0.72f)
    Box(
        Modifier
            .size(qrSizeDp.dp)
            .drawWithContent {
                drawContent()
                val stroke = 2.5.dp.toPx()
                val inset = 1.5.dp.toPx()
                // 与内层白卡圆角同心：inset + arcRadius == qrPad + qrCorner
                val arcRadius = (qrPad + qrCorner).toPx() - inset
                val arcDiameter = arcRadius * 2f
                val arcSize = Size(arcDiameter, arcDiameter)
                val arcStyle = Stroke(width = stroke, cap = StrokeCap.Round)
                val w = this.size.width
                val h = this.size.height
                // 左上、右上、右下、左下四段同心圆弧
                drawArc(bracketColor, 180f, 90f, false, Offset(inset, inset), arcSize, style = arcStyle)
                drawArc(bracketColor, 270f, 90f, false, Offset(w - inset - arcDiameter, inset), arcSize, style = arcStyle)
                drawArc(bracketColor, 0f, 90f, false, Offset(w - inset - arcDiameter, h - inset - arcDiameter), arcSize, style = arcStyle)
                drawArc(bracketColor, 90f, 90f, false, Offset(inset, h - inset - arcDiameter), arcSize, style = arcStyle)
            },
        contentAlignment = Alignment.Center,
    ) {
        QrCodeImage(
            qr,
            Modifier
                .size(qrSizeDp.dp)
                .padding(qrPad)
                .clip(qrShape)
                .background(Palette.QrBackground)
                .border(1.dp, Palette.CardBorder, qrShape)
                .padding((qrSizeDp * QR_EXTRA_QUIET).dp),
        )
    }
}

/** 二维码与下方等宽连接码（窄屏/单栏堆叠态）。严格遵循 [QrPinLayout] 尺寸预算。 */
@Composable
private fun QrAndPin(qr: String, pin: String?, size: QrPinSize) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(QrPinLayout.QR_MARGIN.dp))
        QrCodeCard(qr = qr, qrSizeDp = size.qr)
        if (pin != null && size.pinBox > 0f) {
            if (size.pinTop >= 28f) {
                Box(
                    Modifier.height(size.pinTop.dp),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Text(
                        stringResource(R.string.home_scan_pin_label),
                        style = UiType.footer(true),
                        color = Palette.Muted,
                        modifier = Modifier.padding(bottom = 5.dp),
                    )
                }
            } else {
                Spacer(Modifier.height(size.pinTop.dp))
            }
            PinBoxes(pin, size.pinBox.dp, size.pinGap.dp, description = stringResource(R.string.home_pin_description, pin))
        }
        Spacer(Modifier.height(QrPinLayout.QR_MARGIN.dp))
    }
}

/** 等扫码时的网络与 BLE 广播胶囊行及告警信息。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScanMetaLines(state: WirelessUiState) {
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
            Icon(Glyphs.Wifi, contentDescription = null, tint = Palette.Accent, modifier = Modifier.size(14.dp))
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

/** 无线连接中（没有二维码时）的正文：现在在做什么，连接码（手机连上蓝牙、还没认证完时还留着），要注意的事。 */
@Composable
internal fun WirelessStatusBody(state: WirelessUiState) {
    val compact = LocalCompact.current
    BodyText(wirelessHint(state))
    Line(wirelessNetworkText(state), Palette.Muted)
    state.pinCode?.let { pin ->
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 14.dp)) {
            val (box, gap) = QrPinLayout.pinRow(
                maxWidth.value,
                pin.length,
                if (compact) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            PinBoxes(pin, box.dp, gap.dp, Modifier.fillMaxWidth(), description = stringResource(R.string.home_pin_description, pin))
        }
    }
    if (state.addressMismatch) Line(stringResource(R.string.wireless_warning_manual_address), Palette.Warn)
    state.notice?.let { Line(wirelessNoticeText(it), Palette.Warn) }
    state.beacon?.let { wirelessBeaconText(it) }?.let { Line(it, Palette.Muted) }
}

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

/** 卡片里的一两句正文。 */
@Composable
internal fun BodyText(text: String, color: Color = Palette.Text2) {
    val center = LocalCenteredText.current
    Text(
        text,
        style = UiType.cardText(LocalCompact.current),
        color = color,
        textAlign = if (center) TextAlign.Center else TextAlign.Start,
        modifier = if (center) Modifier.fillMaxWidth() else Modifier,
    )
}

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

/** 无线连接中的按钮：投屏时「回到投屏画面」，加上「停止」。 */
@Composable
internal fun WirelessActiveButtons(state: WirelessUiState, actions: WirelessActions) {
    if (state.phase == WirelessPhase.PROJECTING) {
        PillButton(stringResource(R.string.action_show_projection), actions.onShowProjection, glyph = Glyphs.Monitor)
    }
    PillButton(
        stringResource(if (state.phase == WirelessPhase.PROJECTING) R.string.action_disconnect_projection else R.string.action_cancel_connection),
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
            PillButton(start, actions.onStart, primary = false, glyph = Glyphs.Wifi)
        } else {
            PillButton(stringResource(R.string.wireless_action_grant), actions.onStart, modifier = primaryModifier)
        }
        WirelessNotice.BluetoothOff -> {
            PillButton(stringResource(R.string.wireless_action_enable_bt), actions.onEnableBluetooth, modifier = primaryModifier)
            PillButton(start, actions.onStart, primary = false, glyph = Glyphs.Wifi)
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
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.Wifi)
                }
                WirelessErrorMapper.QuickAction.REQUEST_PERMISSIONS -> {
                    PillButton(stringResource(R.string.wireless_action_grant), actions.onStart, modifier = primaryModifier)
                }
                WirelessErrorMapper.QuickAction.OPEN_APP_DETAILS -> {
                    PillButton(stringResource(R.string.wireless_action_app_settings), actions.onOpenAppSettings, modifier = primaryModifier)
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.Wifi)
                }
                WirelessErrorMapper.QuickAction.OPEN_CARO_SETTINGS -> {
                    PillButton(stringResource(R.string.home_banner_open_settings), actions.onOpenSettings, modifier = primaryModifier)
                    PillButton(start, actions.onStart, primary = false, enabled = identityLoaded, glyph = Glyphs.Wifi)
                }
                null -> PillButton(start, actions.onStart, modifier = primaryModifier, enabled = identityLoaded, wide = true, glyph = Glyphs.Wifi)
            }
        }
        else -> PillButton(start, actions.onStart, modifier = primaryModifier, enabled = identityLoaded, wide = true, glyph = Glyphs.Wifi)
    }
}
