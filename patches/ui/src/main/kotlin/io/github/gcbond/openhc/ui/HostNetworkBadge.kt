package io.github.gcbond.openhc.ui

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
import androidx.compose.runtime.collectAsState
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
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.net.HostNetworkKind
import io.github.gcbond.openhc.net.HostNetworkMonitor

/**
 * 位于主题切换胶囊左侧的宿主机网络状态按钮徽章：
 * - 实时展示 Wi-Fi / 以太网 / 5G / 4G / 3G / 2G / 移动网络图标与简短标签；
 * - 无外部网络连接时彻底隐藏，不占布局空间；
 * - 点击可立即刷新网络状态并弹出简短提示（如尚未检查更新且当前在线则顺带触发一次检查）。
 */
@Composable
internal fun HostNetworkBadge(modifier: Modifier = Modifier) {
    val kind by HostNetworkMonitor.state.collectAsState()
    val context = LocalContext.current
    val compact = LocalCompact.current

    AnimatedVisibility(
        visible = kind.isConnected,
        enter = fadeIn() + expandHorizontally(expandFrom = Alignment.End),
        exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.End),
        modifier = modifier,
    ) {
        if (!kind.isConnected) return@AnimatedVisibility
        val (glyph, label) = networkPresentation(kind)
        val interactionSource = remember { MutableInteractionSource() }
        val pillHeight = if (compact) 38.dp else 42.dp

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
                        if (latest.isConnected) {
                            val toastText = context.getString(R.string.host_net_toast_online, networkLabel(context, latest))
                            Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                .padding(horizontal = if (compact) 11.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(Palette.Positive),
            )
            Icon(
                imageVector = glyph,
                contentDescription = label,
                tint = Palette.Text,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                style = UiType.footer(compact).copy(fontWeight = FontWeight.SemiBold),
                color = Palette.Text2,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun networkPresentation(kind: HostNetworkKind): Pair<ImageVector, String> = when (kind) {
    HostNetworkKind.WIFI -> Glyphs.Wifi to stringResource(R.string.host_net_wifi)
    HostNetworkKind.ETHERNET -> Glyphs.Ethernet to stringResource(R.string.host_net_ethernet)
    HostNetworkKind.CELLULAR_5G -> Glyphs.Signal to stringResource(R.string.host_net_5g)
    HostNetworkKind.CELLULAR_4G -> Glyphs.Signal to stringResource(R.string.host_net_4g)
    HostNetworkKind.CELLULAR_3G -> Glyphs.Signal to stringResource(R.string.host_net_3g)
    HostNetworkKind.CELLULAR_2G -> Glyphs.Signal to stringResource(R.string.host_net_2g)
    HostNetworkKind.CELLULAR -> Glyphs.Signal to stringResource(R.string.host_net_cellular)
    HostNetworkKind.OTHER -> Glyphs.Globe to stringResource(R.string.host_net_online)
    HostNetworkKind.NONE -> Glyphs.Globe to ""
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
    HostNetworkKind.NONE -> ""
}
