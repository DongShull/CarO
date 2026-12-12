package io.github.dongshull.caro.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.adb.AdbAuthState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 首页/投屏页顶部显著的 ADB 授权状态倒计时提示条（0.3.51 改进 7 统一复用 [WarnBanner] 与 `strings_auth.xml`）：
 * - 当车机正在等待 ADB 授权确认时，实时显示剩余倒计时与「重新弹窗 / 重配钥匙」按钮；
 * - 检测到旧钥匙失效（换包名/重装）或 7 天复核期即将到期时，提示一键重配/保活；
 * - 授权一旦变为 APPROVED 自动收起并弹出 Toast 提示。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdbAuthWaitingBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val snap by app.localAdbManager.authSnapshot.collectAsStateWithLifecycle()
    var prevState by remember { mutableStateOf(snap.state) }

    LaunchedEffect(snap.state) {
        if (prevState != AdbAuthState.APPROVED &&
            (prevState == AdbAuthState.WAITING_APPROVAL || prevState == AdbAuthState.KEY_STALE) &&
            snap.state == AdbAuthState.APPROVED
        ) {
            Toast.makeText(context, context.getString(R.string.adb_banner_approved_toast), Toast.LENGTH_SHORT).show()
        }
        prevState = snap.state
    }

    if (!snap.needsAttention) return

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val headline = when {
        snap.state == AdbAuthState.WAITING_APPROVAL ->
            stringResource(R.string.adb_banner_waiting_title, snap.waitingRemainingSec)
        snap.state == AdbAuthState.KEY_STALE ->
            stringResource(R.string.adb_banner_stale_title)
        snap.expiryWarning ->
            stringResource(R.string.adb_banner_expiry_title, snap.daysSinceFirstApproval)
        else -> snap.statusMessage
    }
    val subline = when {
        snap.state == AdbAuthState.WAITING_APPROVAL -> stringResource(R.string.adb_banner_waiting_desc)
        snap.state == AdbAuthState.KEY_STALE -> stringResource(R.string.adb_banner_stale_desc)
        else -> stringResource(R.string.adb_banner_expiry_desc)
    }

    val rekeyPrimary = snap.state == AdbAuthState.KEY_STALE || snap.expiryWarning
    WarnBanner(
        title = headline,
        text = subline,
        modifier = modifier,
        actions = {
            if (snap.state != AdbAuthState.KEY_STALE) {
                ActionButton(
                    text = stringResource(R.string.auth_action_adb_reprompt),
                    kind = if (rekeyPrimary) ActionKind.NORMAL else ActionKind.PRIMARY,
                    enabled = !snap.isWaiting || snap.waitingRemainingSec <= 50,
                    onClick = {
                        app.localAdbManager.requestAuthorization(rekeyFirst = false, reason = "提示条重新弹窗") { _, msg ->
                            mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
            }
            ActionButton(
                text = stringResource(R.string.auth_action_adb_rekey),
                kind = if (rekeyPrimary) ActionKind.PRIMARY else ActionKind.NORMAL,
                enabled = !snap.isWaiting || snap.waitingRemainingSec <= 50,
                onClick = {
                    app.localAdbManager.rekeyAndRequestAuthorization(reason = "提示条重配钥匙") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    }
                },
            )
        },
    )
}

/**
 * 设置页：本机网络 ADB 授权状态、7 天有效期保活心跳与蓝牙唤醒哨兵管理卡片（改进 3 / 5 / 6，全量 `strings_auth.xml` 化）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdbAuthAndSentinelSettingsSection() {
    val showAuth = settingsMatch(
        SettingsItemSpec.ADB_AUTH,
        stringResource(R.string.adb_section_title),
        "ADB 授权 配对 重配钥匙 心跳 保活",
    )
    val showSentinel = settingsMatch(
        SettingsItemSpec.ADB_SENTINEL,
        stringResource(R.string.adb_sentinel_title),
        "哨兵 蓝牙 后台 保活 ADB",
    )
    if (!showAuth && !showSentinel) return

    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val auth by app.localAdbManager.authSnapshot.collectAsStateWithLifecycle()
    val sentinel by app.localAdbManager.sentinelStatus.collectAsStateWithLifecycle()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    if (LocalSettingsQuery.current.isBlank()) LaunchedEffect(Unit) {
        app.localAdbManager.refreshSentinelStatus()
    }

    val authBadgeText = when (auth.state) {
        AdbAuthState.APPROVED -> stringResource(R.string.adb_state_approved)
        AdbAuthState.WAITING_APPROVAL -> stringResource(R.string.adb_state_waiting, auth.waitingRemainingSec)
        AdbAuthState.KEY_STALE -> stringResource(R.string.adb_state_stale)
        AdbAuthState.NOT_APPROVED -> stringResource(R.string.adb_state_not_approved)
        AdbAuthState.ADB_OFF -> stringResource(R.string.adb_state_off)
        AdbAuthState.UNKNOWN -> stringResource(R.string.adb_state_unknown)
    }
    val authBadgeTone = when (auth.state) {
        AdbAuthState.APPROVED -> BadgeTone.POSITIVE
        AdbAuthState.WAITING_APPROVAL, AdbAuthState.KEY_STALE, AdbAuthState.NOT_APPROVED -> BadgeTone.WARN
        else -> BadgeTone.NEUTRAL
    }

    val keepaliveDesc = buildString {
        if (auth.lastKeepaliveAtMs > 0L) {
            val statusStr = stringResource(if (auth.lastKeepaliveOk == true) R.string.adb_keepalive_ok else R.string.adb_keepalive_fail)
            append(stringResource(R.string.adb_keepalive_last, formatTime(auth.lastKeepaliveAtMs), statusStr))
            if (auth.daysSinceFirstApproval > 0) {
                append(stringResource(R.string.adb_keepalive_days, auth.daysSinceFirstApproval))
            }
        } else {
            append(stringResource(R.string.adb_keepalive_default))
        }
        if (auth.keyFingerprint.isNotEmpty()) {
            append(stringResource(R.string.adb_keepalive_fingerprint, auth.keyFingerprint))
        }
    }

    var confirmApprovedRekey by remember { mutableStateOf(false) }

    if (showAuth) {
        IconGroupRow(iconSpec = SettingsItemSpec.ADB_AUTH, spacing = 8.dp) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RowTitle(
                    text = stringResource(R.string.adb_section_title),
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(authBadgeText, authBadgeTone)
            }
            RowDescription(
                text = auth.statusMessage.ifBlank { stringResource(R.string.adb_section_default_desc) },
                color = Palette.Text2,
            )
            RowDescription(text = keepaliveDesc)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ActionButton(
                    text = if (auth.isWaiting) {
                        stringResource(R.string.adb_state_waiting, auth.waitingRemainingSec)
                    } else {
                        stringResource(R.string.adb_action_authorize)
                    },
                    kind = ActionKind.PRIMARY,
                    enabled = !auth.isWaiting,
                    onClick = {
                        app.localAdbManager.requestAuthorization(rekeyFirst = false, reason = "设置页一键授权") { _, msg ->
                            mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
                ActionButton(
                    text = stringResource(R.string.auth_action_adb_rekey),
                    kind = ActionKind.NORMAL,
                    enabled = !auth.isWaiting,
                    onClick = {
                        if (auth.state == AdbAuthState.APPROVED) {
                            confirmApprovedRekey = true
                        } else {
                            app.localAdbManager.rekeyAndRequestAuthorization(reason = "设置页重配钥匙") { _, msg ->
                                mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                            }
                        }
                    },
                )
                ActionButton(
                    text = stringResource(R.string.adb_action_keepalive_now),
                    kind = ActionKind.NORMAL,
                    onClick = {
                        app.localAdbManager.runKeepaliveNow("设置页手动心跳") { _, msg ->
                            mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                        }
                    },
                )
            }
        }
    }

    if (confirmApprovedRekey) {
        DialogCard(
            title = stringResource(R.string.adb_rekey_confirm_title),
            onDismiss = { confirmApprovedRekey = false },
            buttons = {
                ActionButton(
                    text = stringResource(R.string.settings_adb_cancel),
                    onClick = { confirmApprovedRekey = false },
                )
                ActionButton(
                    text = stringResource(R.string.adb_rekey_confirm_ok),
                    kind = ActionKind.DANGER,
                    onClick = {
                        confirmApprovedRekey = false
                        app.localAdbManager.rekeyAndRequestAuthorization(reason = "设置页二次确认重配钥匙") { _, msg ->
                            mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
            },
        ) {
            DialogText(stringResource(R.string.adb_rekey_confirm_body), color = Palette.Text2)
        }
    }

    val sentinelPid = sentinel.pid
    val sentinelBadgeText = when {
        sentinel.busy -> stringResource(R.string.adb_sentinel_badge_checking)
        sentinel.running && sentinelPid != null -> stringResource(R.string.adb_sentinel_badge_running, sentinelPid)
        sentinel.unsupported -> stringResource(R.string.adb_sentinel_badge_unsupported)
        else -> stringResource(R.string.adb_sentinel_badge_stopped)
    }
    val sentinelBadgeTone = if (sentinel.running) BadgeTone.POSITIVE else BadgeTone.NEUTRAL
    val sentinelInjectedTime = if (sentinel.lastInjectedAtMs > 0L) {
        stringResource(R.string.adb_sentinel_last_injected, formatTime(sentinel.lastInjectedAtMs), sentinel.watchedMacCount)
    } else {
        stringResource(R.string.adb_sentinel_not_injected)
    }

    if (showSentinel) {
        IconGroupRow(iconSpec = SettingsItemSpec.ADB_SENTINEL, spacing = 8.dp) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RowTitle(
                    text = stringResource(R.string.adb_sentinel_title),
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(sentinelBadgeText, sentinelBadgeTone)
            }
            RowDescription(
                text = sentinel.lastMessage.ifBlank { stringResource(R.string.adb_sentinel_default_desc) },
                color = if (sentinel.lastWarn) Palette.Warn else Palette.Text2,
            )
            RowDescription(text = sentinelInjectedTime)
            RowDescription(text = stringResource(R.string.adb_sentinel_boundary_desc))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ActionButton(
                    text = stringResource(if (sentinel.busy) R.string.adb_sentinel_action_injecting else R.string.adb_sentinel_action_inject),
                    kind = ActionKind.NORMAL,
                    enabled = !sentinel.busy,
                    onClick = {
                        app.localAdbManager.ensureSentinelInjected(
                            reason = "设置页手动重新注入",
                            ask = true,
                            forceRestart = true,
                        ) { _, msg ->
                            mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
                ActionButton(
                    text = stringResource(R.string.adb_sentinel_action_disable),
                    kind = ActionKind.NORMAL,
                    enabled = !sentinel.busy,
                    onClick = { app.localAdbManager.disableSentinel() },
                )
                ActionButton(
                    text = stringResource(R.string.adb_sentinel_action_refresh),
                    kind = ActionKind.NORMAL,
                    enabled = !sentinel.busy,
                    onClick = { app.localAdbManager.refreshSentinelStatus() },
                )
            }
        }
    }
}

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(epochMs))

