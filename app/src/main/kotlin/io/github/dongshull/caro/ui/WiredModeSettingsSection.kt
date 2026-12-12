package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.settings.WiredNetworkMode
import io.github.dongshull.caro.settings.WiredNetworkPreferences

/**
 * 「连接方式」组里的一行：有线连接方式三档。
 *
 * - 自动（默认）：有 VPN 授权走 TUN，没有就降级到用户态协议栈。
 * - 总是 TUN：一律走 TUN，没授权时明确提示去授权。
 * - 总是用户态协议栈：完全不碰 VPN，和车机上的代理应用共存。
 *
 * 两条路的 USB 层完全一样，所以这个设置不能解决「USB 读 0ms -1」那类端点被抢的问题。
 */
@Composable
internal fun WiredModeSetting() {
    val context = LocalContext.current
    var mode by remember(context) { mutableStateOf(WiredNetworkPreferences(context).mode) }
    val prefs = remember(context) { WiredNetworkPreferences(context) }
    val route = io.github.dongshull.caro.settings.WiredRoutePolicy.decide(
        mode, VpnConsent.isGranted(context), prefs.autoFallbackToUserStack,
    )
    val modes = WiredNetworkMode.entries
    val labels = listOf(
        stringResource(R.string.settings_wired_mode_auto),
        stringResource(R.string.settings_wired_mode_tun),
        stringResource(R.string.settings_wired_mode_user_stack),
    )
    // 「自动」时把这次会走哪条路直接写出来，车主不用去猜自己的授权状态。
    val autoNote = stringResource(
        R.string.settings_wired_mode_note_auto,
        stringResource(if (route.userStack) R.string.settings_wired_mode_user_stack else R.string.settings_wired_mode_tun),
    )
    val options = listOf(
        CardOption(labels[0], autoNote),
        CardOption(labels[1], stringResource(R.string.settings_wired_mode_note_tun)),
        CardOption(labels[2], stringResource(R.string.settings_wired_mode_note_user_stack)),
    )
    CardChoiceRow(
        title = stringResource(R.string.settings_wired_mode),
        summary = autoNote,
        currentValue = if (mode == WiredNetworkMode.AUTO) {
            stringResource(if (route.userStack) R.string.settings_wired_mode_auto_user_stack else R.string.settings_wired_mode_auto_tun)
        } else null,
        options = options,
        selected = modes.indexOf(mode).coerceAtLeast(0),
        description = stringResource(R.string.settings_wired_mode_hint),
        iconSpec = SettingsItemSpec.WIRED_MODE,
    ) { index ->
        WiredNetworkPreferences(context).mode = modes[index]
        mode = modes[index]
    }
}
