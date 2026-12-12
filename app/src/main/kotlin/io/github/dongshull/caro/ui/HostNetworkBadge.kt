package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.net.HostNetworkKind
import io.github.dongshull.caro.net.HostNetworkMonitor

/**
 * 宿主机网络状态按钮徽章（0.3.51 改进 3 迁移至设置页「版本与更新」卡片）：
 * - 实时展示 Wi-Fi / 以太网 / 5G / 4G / 3G / 2G / 移动网络图标与简短标签；
 * - [showOffline] 为 true 时在离线态显示灰色「无网络」徽章，与检查更新失败因果自洽；
 * - 点击可立即刷新网络状态并弹出简短提示（如尚未检查更新且当前在线则顺带触发一次检查）。
 */
@Composable
internal fun HostNetworkBadge(
    modifier: Modifier = Modifier,
    showOffline: Boolean = false,
    compactBadge: Boolean = false,
) {
    val kind by HostNetworkMonitor.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val compact = LocalCompact.current

    AnimatedVisibility(
        visible = kind.isConnected || showOffline,
        enter = fadeIn() + expandHorizontally(expandFrom = Alignment.End),
        exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.End),
        modifier = modifier,
    ) {
        if (!kind.isConnected && !showOffline) return@AnimatedVisibility
        val connected = kind.isConnected
        val (glyph, label) = networkPresentation(kind)
        val interactionSource = remember { MutableInteractionSource() }
        val pillHeight = when {
            compactBadge -> if (compact) 26.dp else 28.dp
            compact -> 38.dp
            else -> 42.dp
        }
        val dotColor = if (connected) Palette.Positive else Palette.Muted
        val iconTint = if (connected) Palette.Text else Palette.Muted
        val textColor = if (connected) Palette.Text2 else Palette.Muted

        Row(
            modifier = Modifier
                .height(pillHeight)
                .pressScale(interactionSource, pressedScale = 0.96f)
                .clip(CircleShape)
                .background(Palette.SegmentBackground)
                .border(0.5.dp, Palette.CardBorder, CircleShape)
                .dpadFocusRing(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = {
                        val latest = HostNetworkMonitor.refresh(context, triggerUpdateIfOnline = true)
                        val toastText = if (latest.isConnected) {
                            context.getString(R.string.host_net_toast_online, networkLabel(context, latest))
                        } else {
                            context.getString(R.string.host_net_toast_offline)
                        }
                        Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                    },
                )
                .padding(horizontal = if (compactBadge) 8.dp else if (compact) 11.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compactBadge) 4.dp else 6.dp),
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Icon(
                imageVector = glyph,
                contentDescription = label,
                tint = iconTint,
                modifier = Modifier.size(if (compactBadge) 13.dp else 15.dp),
            )
            Text(
                text = label,
                style = UiType.footer(compact || compactBadge).copy(fontWeight = FontWeight.SemiBold),
                color = textColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun networkPresentation(kind: HostNetworkKind): Pair<ImageVector, String> = when (kind) {
    HostNetworkKind.WIFI -> Glyphs.NetworkWifi to stringResource(R.string.host_net_wifi)
    HostNetworkKind.ETHERNET -> Glyphs.Ethernet to stringResource(R.string.host_net_ethernet)
    HostNetworkKind.CELLULAR_5G -> Glyphs.Signal to stringResource(R.string.host_net_5g)
    HostNetworkKind.CELLULAR_4G -> Glyphs.Signal to stringResource(R.string.host_net_4g)
    HostNetworkKind.CELLULAR_3G -> Glyphs.Signal to stringResource(R.string.host_net_3g)
    HostNetworkKind.CELLULAR_2G -> Glyphs.Signal to stringResource(R.string.host_net_2g)
    HostNetworkKind.CELLULAR -> Glyphs.Signal to stringResource(R.string.host_net_cellular)
    HostNetworkKind.OTHER -> Glyphs.Globe to stringResource(R.string.host_net_online)
    HostNetworkKind.NONE -> Glyphs.Globe to stringResource(R.string.host_net_offline)
}

private fun networkLabel(context: android.content.Context, kind: HostNetworkKind): String = when (kind) {
    HostNetworkKind.WIFI -> context.getString(R.string.host_net_wifi)
    HostNetworkKind.ETHERNET -> context.getString(R.string.host_net_ethernet)
    HostNetworkKind.CELLULAR_5G -> context.getString(R.string.host_net_5g)
    HostNetworkKind.CELLULAR_4G -> context.getString(R.string.host_net_4g)
    HostNetworkKind.CELLULAR_3G -> context.getString(R.string.host_net_3g)
    HostNetworkKind.CELLULAR_2G -> context.getString(R.string.host_net_2g)
    HostNetworkKind.CELLULAR -> context.getString(R.string.host_net_cellular)
    HostNetworkKind.OTHER -> context.getString(R.string.host_net_online)
    HostNetworkKind.NONE -> context.getString(R.string.host_net_offline)
}
