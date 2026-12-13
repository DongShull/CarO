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
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.BootStartPolicy
import io.github.dongshull.caro.wireless.AutoHold
import io.github.dongshull.caro.wireless.WirelessNotice
import io.github.dongshull.caro.wireless.WirelessPhase
import io.github.dongshull.caro.wireless.WirelessUiState

internal data class HomeWarning(
    val text: String,
    val title: String? = null,
    val actions: List<Pair<String, () -> Unit>> = emptyList(),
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
internal fun HomeWarningsDialog(warnings: List<HomeWarning>, onDismiss: () -> Unit) {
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Glyphs.Alert, contentDescription = null, tint = Palette.Warn, modifier = Modifier.size(16.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                warning.title?.let { Text(it, style = UiType.status, color = Palette.Warn) }
                                Text(warning.text, style = UiType.hint, color = Palette.Text)
                                for ((label, action) in warning.actions) {
                                    ActionButton(label, onClick = {
                                        onDismiss()
                                        action()
                                    })
                                }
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
internal fun connectionHomeWarnings(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    wiredOnly: Boolean,
    bootEnabled: Boolean,
    actions: WirelessActions,
): List<HomeWarning> {
    if (wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE) return emptyList()
    val wiredNotice = wired.notice?.let { noticeText(it) }
    val wirelessNotice = wireless.notice?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }?.let { wirelessNoticeText(it) }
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
    wiredNotice?.let { notices += HomeWarning(it) }
    wirelessNotice?.let { notices += HomeWarning(it) }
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
        notices += HomeWarning(bootMissingNotice, actions = listOf(action to openAutostart))
    }
    if (hold != null && holdText != null) {
        val (label, onAction) = when (hold) {
            AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                stringResource(R.string.home_banner_open_settings) to actions.onOpenSettings
            AutoHold.BLUETOOTH_OFF -> stringResource(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
            AutoHold.PERMISSIONS_MISSING -> stringResource(R.string.wireless_action_grant) to actions.onStart
            else -> null to null
        }
        notices += HomeWarning(holdText, actions = if (label != null && onAction != null) listOf(label to onAction) else emptyList())
    }
    return notices
}
