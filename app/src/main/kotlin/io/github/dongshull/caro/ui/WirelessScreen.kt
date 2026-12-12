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
import androidx.compose.foundation.layout.widthIn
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
 * 等待扫码浮层（对照原型 v15 `.qr-panel`）：升起在悬索桥中央的半透明玻璃面板，
 * 左侧为白色二维码卡（复用 [QrCodeImage] / [QrCodes]），右侧为标题、三步走引导与六位连接码（复用 [QrPinLayout] / [PinBoxes]）。
 * 窄屏（<420dp）自动切换纵向堆叠，保证 1024×600 / 1280×720 / 1920×1200 / 844×390 全档完整显示不裁切。
 */
@Composable
internal fun BridgeScanOverlay(
    state: WirelessUiState,
    qr: String,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    val compact = LocalCompact.current
    val pin = state.pinCode
    val panelShape = RoundedCornerShape(Dimens.CardRadius)
    val panelPadH = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceMd
        ScreenTier.COMPACT_CAR -> Dimens.SpaceLg
        ScreenTier.STANDARD -> Dimens.SpaceXl
        ScreenTier.LARGE_TABLET -> Dimens.Space2Xl
    }
    val panelPadV = when (scale.tier) {
        ScreenTier.ULTRA_WIDE_SHORT -> Dimens.SpaceXs
        ScreenTier.COMPACT_CAR -> Dimens.SpaceSm
        ScreenTier.STANDARD -> Dimens.SpaceMd
        ScreenTier.LARGE_TABLET -> Dimens.SpaceXl
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val availW = maxWidth.value
        val availH = if (constraints.hasBoundedHeight) maxHeight.value else 260f
        val horizontal = availW >= 420f
        val maxPanelW = when (scale.tier) {
            ScreenTier.LARGE_TABLET -> minOf(availW * 0.84f, 760f)
            ScreenTier.STANDARD -> minOf(availW * 0.90f, 640f)
            ScreenTier.ULTRA_WIDE_SHORT -> minOf(availW * 0.82f, 580f)
            ScreenTier.COMPACT_CAR -> minOf(availW * 0.94f, 580f)
        }.coerceAtLeast(240f)

        Box(
            modifier = Modifier
                .widthIn(max = maxPanelW.dp)
                .clip(panelShape)
                .background(Palette.BridgeScrim)
                .topEdgeSheen(Dimens.CardRadius)
                .border(1.dp, Palette.CardBorder, panelShape)
                .padding(horizontal = panelPadH, vertical = panelPadV),
        ) {
            if (horizontal) {
                val innerW = (maxPanelW - panelPadH.value * 2f).coerceAtLeast(200f)
                val innerH = (availH - panelPadV.value * 2f - 4f).coerceAtLeast(100f)
                val tightHeight = innerH < 146f
                val gapDp = when (scale.tier) {
                    ScreenTier.ULTRA_WIDE_SHORT -> 12f
                    ScreenTier.COMPACT_CAR -> 14f
                    else -> 18f
                }
                val qrMaxByHeight = (innerH * 0.96f).coerceIn(QrPinLayout.FLOOR_QR, QrPinLayout.MAX_QR)
                val qrMaxByWidth = (innerW * 0.34f).coerceIn(QrPinLayout.FLOOR_QR, QrPinLayout.MAX_QR)
                val qrSize = minOf(qrMaxByHeight, qrMaxByWidth)
                val sideW = (innerW - qrSize - gapDp).coerceAtLeast(140f)
                val showStepDesc = innerH >= 204f && scale.tier != ScreenTier.ULTRA_WIDE_SHORT

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(gapDp.dp),
                ) {
                    QrCodeCard(qr = qr, qrSizeDp = qrSize)
                    Column(
                        modifier = Modifier.widthIn(max = sideW.dp),
                        verticalArrangement = Arrangement.spacedBy(
                            when {
                                tightHeight -> 3.dp
                                compact || scale.tier == ScreenTier.ULTRA_WIDE_SHORT -> 5.dp
                                else -> 8.dp
                            },
                        ),
                    ) {
                        Text(
                            text = stringResource(R.string.bridge_scan_card_title),
                            style = UiType.rowTitle(compact).copy(
                                fontSize = if (tightHeight) {
                                    scale.sp(1.38f, minSp = 13f, maxSp = 17f)
                                } else {
                                    scale.sp(1.55f, minSp = 14f, maxSp = 22f)
                                },
                                fontWeight = FontWeight.ExtraBold,
                            ),
                            color = Palette.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        CompactScanSteps(showDesc = showStepDesc, tight = tightHeight)
                        if (pin != null) {
                            val maxPinByTier = when (scale.tier) {
                                ScreenTier.ULTRA_WIDE_SHORT -> 34f
                                ScreenTier.COMPACT_CAR -> 42f
                                ScreenTier.STANDARD -> 52f
                                ScreenTier.LARGE_TABLET -> 62f
                            }
                            // 依据实际可用高度严守六位码垂直预算，防止 1024×600 等矮屏底边裁切连接码
                            val reservedTop = if (showStepDesc) 128f else if (tightHeight) 74f else 92f
                            val maxPinByHeight = (innerH - reservedTop).coerceIn(28f, maxPinByTier)
                            val (pinBox, pinGap) = QrPinLayout.pinRow(
                                width = sideW,
                                digits = pin.length,
                                maxBox = minOf(maxPinByTier, maxPinByHeight),
                            )
                            if (pinBox >= 26f) {
                                PinBoxes(
                                    pin = pin,
                                    box = pinBox.dp,
                                    gap = pinGap.dp,
                                    description = stringResource(R.string.home_pin_description, pin),
                                )
                            }
                        }
                    }
                }
            } else {
                val innerW = (maxPanelW - panelPadH.value * 2f).coerceAtLeast(160f)
                val innerH = (availH - panelPadV.value * 2f - 8f).coerceAtLeast(120f)
                val planned = QrPinLayout.plan(innerW, innerH, pin?.length ?: 0, compact = true)
                QrAndPin(qr = qr, pin = pin, size = planned)
            }
        }
    }
}

/** 有线配对 / 无线认证期间的桥中央六位连接码浮层（复用 [QrPinLayout.pinRow] 与 [PinBoxes]）。 */
@Composable
internal fun BridgePinOverlay(
    pin: String,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val scale = LocalUiScale.current
    val compact = LocalCompact.current
    val panelShape = RoundedCornerShape(Dimens.CardRadius)
    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val maxPanelW = minOf(maxWidth.value * 0.88f, 540f).coerceAtLeast(220f)
        val innerW = (maxPanelW - 36f).coerceAtLeast(180f)
        val maxPinBox = when (scale.tier) {
            ScreenTier.ULTRA_WIDE_SHORT -> 44f
            ScreenTier.COMPACT_CAR -> 52f
            ScreenTier.STANDARD -> 62f
            ScreenTier.LARGE_TABLET -> 72f
        }
        val (box, gap) = QrPinLayout.pinRow(innerW, pin.length, maxPinBox)
        Column(
            modifier = Modifier
                .widthIn(max = maxPanelW.dp)
                .clip(panelShape)
                .background(Palette.BridgeScrim)
                .topEdgeSheen(Dimens.CardRadius)
                .border(1.dp, Palette.CardBorder, panelShape)
                .padding(horizontal = Dimens.SpaceXl, vertical = Dimens.SpaceLg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimens.SpaceSm),
        ) {
            Text(
                text = title,
                style = UiType.rowTitle(compact).copy(
                    fontSize = scale.sp(1.55f, minSp = 14f, maxSp = 22f),
                    fontWeight = FontWeight.ExtraBold,
                ),
                color = Palette.Text,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = UiType.aux(scale),
                    color = Palette.Muted,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PinBoxes(
                pin = pin,
                box = box.dp,
                gap = gap.dp,
                description = stringResource(R.string.home_pin_description, pin),
            )
        }
    }
}

/** 扫码浮层右侧三步走（内容对齐现有 home_scan_step1~3）。 */
@Composable
private fun CompactScanSteps(showDesc: Boolean, tight: Boolean = false) {
    val scale = LocalUiScale.current
    val stepTitleStyle = UiType.aux(scale).copy(
        fontSize = if (tight) {
            scale.sp(0.96f, minSp = 10.5f, maxSp = 12.5f)
        } else {
            scale.sp(1.08f, minSp = 11.5f, maxSp = 15f)
        },
        fontWeight = FontWeight.SemiBold,
    )
    val stepDescStyle = UiType.aux(scale).copy(
        fontSize = scale.sp(0.95f, minSp = 10.5f, maxSp = 13f),
    )
    val badgeSize = if (tight) 15.dp else 18.dp
    val steps = listOf(
        Triple("1", stringResource(R.string.home_scan_step1_title), stringResource(R.string.home_scan_step1_desc)),
        Triple("2", stringResource(R.string.home_scan_step2_title), stringResource(R.string.home_scan_step2_desc)),
        Triple("3", stringResource(R.string.home_scan_step3_title), stringResource(R.string.home_scan_step3_desc)),
    )
    Column(verticalArrangement = Arrangement.spacedBy(if (showDesc) 5.dp else if (tight) 1.5.dp else 3.dp)) {
        steps.forEach { (num, title, desc) ->
            Row(
                verticalAlignment = if (showDesc) Alignment.Top else Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else Dimens.SpaceSm),
            ) {
                Box(
                    Modifier
                        .size(badgeSize)
                        .clip(CircleShape)
                        .background(Palette.Tint),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = num,
                        style = UiType.footer(true).copy(
                            fontSize = if (tight) scale.sp(0.82f, minSp = 9.5f, maxSp = 11f) else UiType.footer(true).fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Palette.AccentBright,
                        maxLines = 1,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = stepTitleStyle,
                        color = Palette.Text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showDesc) {
                        Text(
                            text = desc,
                            style = stepDescStyle,
                            color = Palette.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 等扫码旧签名兼容入口：内部仍保留供需要整卡扫码态直接渲染时复用。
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
    Column(
        modifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) Dimens.SpaceSm else Dimens.SpaceMd),
    ) {
        BridgeHero(
            spec = BridgeHeroSpec.forScene(BridgeScene.WAITING_FOR_SCAN),
            modifier = if (fillHeight) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            statusAccessibilityLabel = wirelessPhaseTitle(state),
        ) {
            BridgeScanOverlay(state = state, qr = qr)
        }
        CompositionLocalProvider(LocalCenteredText provides true) {
            ScanMetaLines(state)
        }
        StopButton(state, actions, Modifier.focusRequester(stopFocus))
    }
}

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
