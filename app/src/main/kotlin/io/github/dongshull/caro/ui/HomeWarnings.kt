package io.github.dongshull.caro.ui

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.Notice
import io.github.dongshull.caro.projection.ExtensionUiSnapshot
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessNotice
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

internal enum class WarningDestination { CONNECTION, AUTOMATION, DIAGNOSTICS, EXTENSIONS }

internal data class HomeWarning(
    val text: String,
    val title: String? = null,
    val actions: List<Pair<String, () -> Unit>> = emptyList(),
    val destination: WarningDestination? = null,
)

@Composable
internal fun HomeWarningChip(warnings: List<HomeWarning>, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val compact = LocalCompact.current
    val shape = RoundedCornerShape(percent = 50)
    val style = UiType.footer(compact)
    val first = warnings.first()

    Row(
        modifier
            .width(340.dp)
            .clip(shape)
            .background(Palette.WarnBackground)
            .border(1.dp, Palette.WarnBorder, shape)
            .dpadFocusRing(shape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.home_warning_details)) { open = true }
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(Glyphs.Alert, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(14.dp))
        Text(
            first.title ?: first.text,
            style = style,
            color = Palette.Warn,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.weight(1f).basicMarquee(iterations = Int.MAX_VALUE),
        )
        if (warnings.size > 1) {
            Text(stringResource(R.string.home_warning_more, warnings.size - 1), style = style, color = Palette.Warn, maxLines = 1)
        }
    }

    if (open) HomeWarningsDialog(warnings) { open = false }
}

@Composable
internal fun SettingsWarningBadge(warnings: List<HomeWarning>, onNavigate: (WarningDestination) -> Unit) {
    if (warnings.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(percent = 50)
    Row(
        Modifier.clip(shape)
            .background(Palette.WarnBackground)
            .border(1.dp, Palette.WarnBorder, shape)
            .dpadFocusRing(shape)
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.home_warning_count_title, warnings.size),
            ) { open = true }
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(Glyphs.Alert, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(14.dp))
        Text(warnings.size.toString(), style = UiType.footer(LocalCompact.current), color = Palette.Warn)
    }
    if (open) HomeWarningsDialog(warnings, onNavigate = onNavigate) { open = false }
}

@Composable
internal fun HomeWarningsDialog(
    warnings: List<HomeWarning>,
    onNavigate: ((WarningDestination) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.home_warning_count_title, warnings.size)) },
        text = {
            Column(
                Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (warning in warnings) {
                    CardBox(color = Palette.WarnBackground, border = Palette.WarnBorder, contentPadding = 12.dp) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val destination = warning.destination
                            val shape = RoundedCornerShape(6.dp)
                            val target = if (destination != null && onNavigate != null) {
                                Modifier.dpadFocusRing(shape).clickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.home_warning_go_to_setting),
                                ) {
                                    onDismiss()
                                    onNavigate(destination)
                                }
                            } else Modifier
                            Row(target, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Glyphs.Alert, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(16.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    warning.title?.let { Text(it, style = UiType.status, color = Palette.Warn) }
                                    Text(warning.text, style = UiType.hint, color = Palette.Text)
                                }
                                if (destination != null && onNavigate != null) {
                                    Icon(Glyphs.Chevron, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(16.dp))
                                }
                            }
                            for ((label, action) in if (onNavigate == null) warning.actions else emptyList()) {
                                ActionButton(label, onClick = {
                                    onDismiss()
                                    action()
                                })
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { ActionButton(stringResource(android.R.string.ok), onClick = onDismiss) },
    )
}

@Composable
internal fun currentHomeWarnings(
    identity: IdentityLoader.Result,
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    activeExtension: ExtensionUiSnapshot?,
    wiredOnly: Boolean,
    bootEnabled: Boolean,
    actions: WirelessActions,
): List<HomeWarning> {
    if (activeExtension != null) return extensionHomeWarnings(activeExtension, actions.onOpenSettings)
    val identityWarning = identityHomeWarning(identity)
    val wifiWarning = wifiRestoreWarning()
    return listOfNotNull(identityWarning, wifiWarning) +
        connectionHomeWarnings(wired.withoutIdentityNotice(), wireless, wiredOnly, bootEnabled, actions)
}

@Composable
private fun connectionHomeWarnings(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    bootEnabled: Boolean,
    actions: WirelessActions,
): List<HomeWarning> {
    if (wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE) return emptyList()
    val wiredNotice = wired.notice
    val wiredText = wiredNotice?.let { noticeText(it) }
    val wirelessNotice = wireless.notice?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }
    val wirelessText = wirelessNotice?.let { wirelessNoticeText(it) }
    // 缺身份参数由独立身份提示说明，不重复。
    val hold = wireless.autoHold?.takeIf { !wiredOnly && it.needsAction() && it != AutoHold.IDENTITY_MISSING }
    val holdText = hold?.let { wirelessAutoHoldText(it) }
    val context = LocalContext.current
    val bydAutostart = remember(context) { BootStart.bydAutostartIntent(context) }
    val bootMissingNotice = if (
        bootEnabled &&
        bydAutostart != null &&
        !BootStartPolicy.bootSeenSinceInstall(BootStart.lastRecord(context), BootStart.installedAtMillis(context))
    ) {
        stringResource(R.string.home_banner_byd_autostart)
    } else {
        null
    }
    val notices = mutableListOf<HomeWarning>()
    wiredText?.let {
        val destination = when (wiredNotice) {
            is Notice.TrustStoreCorrupt, is Notice.TrustStoreUnavailable, Notice.VpnConsentRequired, is Notice.VpnUnavailable ->
                WarningDestination.CONNECTION
            is Notice.Ended, is Notice.StartFailed -> WarningDestination.DIAGNOSTICS
            else -> null
        }
        notices += HomeWarning(it, destination = destination)
    }
    wirelessText?.let {
        val destination = when (wirelessNotice) {
            WirelessNotice.BluetoothAddressMissing, WirelessNotice.BluetoothOff, is WirelessNotice.PermissionsDenied,
            is WirelessNotice.TrustStoreCorrupt, is WirelessNotice.TrustStoreUnavailable -> WarningDestination.CONNECTION
            is WirelessNotice.StartFailed, is WirelessNotice.Ended -> WarningDestination.DIAGNOSTICS
            else -> null
        }
        notices += HomeWarning(it, destination = destination)
    }
    if (bootMissingNotice != null && bydAutostart != null) {
        val noSettingsPage = stringResource(R.string.settings_boot_no_settings_page)
        val action = stringResource(R.string.home_banner_byd_autostart_action)
        val openAutostart: () -> Unit = {
            val opened = listOf(bydAutostart, BootStart.appDetailsIntent(context)).any { intent ->
                try {
                    context.startActivity(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                }
            }
            if (!opened) Toast.makeText(context, noSettingsPage, Toast.LENGTH_LONG).show()
        }
        notices += HomeWarning(bootMissingNotice, actions = listOf(action to openAutostart), destination = WarningDestination.AUTOMATION)
    }
    if (hold != null && holdText != null) {
        val (label, onAction) = when (hold) {
            AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING, AutoHold.HOTSPOT_RETRY_EXHAUSTED ->
                stringResource(R.string.home_banner_open_settings) to actions.onOpenSettings
            AutoHold.BLUETOOTH_OFF -> stringResource(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
            AutoHold.PERMISSIONS_MISSING -> stringResource(R.string.wireless_action_grant) to actions.onStart
            AutoHold.AUTH_RETRY_EXHAUSTED -> stringResource(R.string.wireless_action_rescan) to actions.onStart
            else -> null to null
        }
        val destination = when (hold) {
            AutoHold.BLUETOOTH_ADDRESS_MISSING, AutoHold.BLUETOOTH_OFF, AutoHold.PERMISSIONS_MISSING,
            AutoHold.HOTSPOT_RETRY_EXHAUSTED,
            -> WarningDestination.CONNECTION
            AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.FOREGROUND_UNAVAILABLE ->
                WarningDestination.AUTOMATION
            else -> null
        }
        notices += HomeWarning(
            holdText,
            actions = if (label != null && onAction != null) listOf(label to onAction) else emptyList(),
            destination = destination,
        )
    }
    return notices
}
