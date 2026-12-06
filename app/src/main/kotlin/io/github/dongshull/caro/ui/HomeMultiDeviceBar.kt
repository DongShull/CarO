package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.OpenHcApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.multidevice.MultiDevicePhase

/**
 * 首页多手机优先级状态与快捷切换栏：
 * - 仅在开启多手机模式且已配置手机（或正在执行降级轮询）时显示，不打扰单机用户；
 * - 轮询降级中：展示实时倒计时（例如 `#1 主驾华为 · 剩 9s，未连上自动降级 #2 副驾 iPhone`）与「降级下一台 / 取消」按钮；
 * - 空闲/已降级连上：展示「按优先级连接」按钮与各手机快捷芯片（带实时蓝牙在线绿点，点芯片直连，投屏中绝不误踢）。
 */
@Composable
internal fun HomeMultiDeviceBar(
    isAnyProjectionActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext as OpenHcApp }
    val coordinator = remember(app) { app.multiDevice }
    val state by coordinator.state.collectAsState()
    if (!state.isTrying && (!state.enabled || state.enabledProfiles.isEmpty())) return

    val compact = LocalCompact.current
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (state.isTrying) Palette.Tint else Palette.Card)
            .border(1.dp, if (state.isTrying) Palette.TintBorder else Palette.CardBorder, shape)
            .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 9.dp else 11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.isTrying) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Glyphs.Phone,
                    contentDescription = null,
                    tint = Palette.Accent,
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = state.statusMessage ?: "正在按优先级依次连接手机…",
                        style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.downgradeNote?.let { note ->
                        Text(
                            text = note,
                            style = UiType.footer(true),
                            color = Palette.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (state.nextProfile != null) {
                    ActionButton(
                        text = stringResource(R.string.multidevice_home_skip_next),
                        kind = ActionKind.PRIMARY,
                        onClick = { coordinator.skipToNext() },
                    )
                }
                ActionButton(
                    text = stringResource(R.string.multidevice_home_cancel),
                    kind = ActionKind.NORMAL,
                    onClick = { coordinator.cancel("首页取消") },
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.enabledProfiles.forEachIndexed { idx, profile ->
                        val online = profile.bluetoothAddress in state.connectedBluetoothAddresses
                        val isActive = state.phase == MultiDevicePhase.CONNECTED && state.activeProfile?.id == profile.id
                        val chipShape = CircleShape
                        Row(
                            Modifier
                                .clip(chipShape)
                                .background(if (isActive) Palette.Tint else Palette.Raised)
                                .border(1.dp, if (isActive) Palette.TintBorder else Palette.CardBorder, chipShape)
                                .clickable(enabled = !isAnyProjectionActive) {
                                    coordinator.connectSpecificProfile(profile.id, forceSwitch = false)
                                }
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (online) {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Palette.Positive),
                                )
                            }
                            val protoTag = if (profile.protocolId == MultiDeviceLogic.PROTOCOL_CARPLAY) "CP" else "HiCar"
                            Text(
                                text = "#${idx + 1} ${profile.displayName} · $protoTag",
                                style = UiType.footer(compact).copy(
                                    fontWeight = if (idx == 0 || isActive) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (isActive) Palette.Accent else Palette.Text,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (!isAnyProjectionActive) {
                    ActionButton(
                        text = stringResource(R.string.multidevice_home_priority_connect),
                        kind = ActionKind.PRIMARY,
                        onClick = { coordinator.startPrioritySequence("首页一键按优先级连接") },
                    )
                }
            }
            val bannerText = state.downgradeNote ?: state.statusMessage?.takeIf { state.phase == MultiDevicePhase.EXHAUSTED }
            if (!bannerText.isNullOrBlank()) {
                Text(
                    text = bannerText,
                    style = UiType.footer(true),
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
