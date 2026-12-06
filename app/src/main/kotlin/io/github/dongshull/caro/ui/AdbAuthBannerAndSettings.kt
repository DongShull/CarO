package io.github.dongshull.caro.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.adb.AdbAuthState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 首页/投屏页顶部显著的 ADB 授权状态倒计时提示条（改进 3）：
 * - 当车机正在等待 ADB 授权确认时，实时显示剩余倒计时与 [重新弹窗] / [重配钥匙] 按钮，防止弹窗被遮挡后用户无从下手；
 * - 检测到旧钥匙失效（换包名/重装）或 7 天复核期即将到期时，提示一键重配/保活；
 * - 授权一旦变为 APPROVED 自动收起并弹出 Toast 提示。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdbAuthWaitingBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val snap by app.localAdbManager.authSnapshot.collectAsState()
    var prevState by remember { mutableStateOf(snap.state) }

    LaunchedEffect(snap.state) {
        if (prevState != AdbAuthState.APPROVED &&
            (prevState == AdbAuthState.WAITING_APPROVAL || prevState == AdbAuthState.KEY_STALE) &&
            snap.state == AdbAuthState.APPROVED
        ) {
            Toast.makeText(context, "本机网络 ADB 授权已通过，高德避让与蓝牙哨兵已就绪", Toast.LENGTH_SHORT).show()
        }
        prevState = snap.state
    }

    if (!snap.needsAttention) return

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val headline = when {
        snap.state == AdbAuthState.WAITING_APPROVAL ->
            "车机屏幕正在等待 ADB 授权确认（剩余 ${snap.waitingRemainingSec} 秒）"
        snap.state == AdbAuthState.KEY_STALE ->
            "检测到应用重装或包名变更，旧 ADB 钥匙已失效"
        snap.expiryWarning ->
            "车机 ADB 钥匙即将满 7 天复核期（第 ${snap.daysSinceFirstApproval} 天）"
        else -> snap.statusMessage
    }
    val subline = when {
        snap.state == AdbAuthState.WAITING_APPROVAL ->
            "若车机系统弹窗被遮挡或错过，可点右侧「重新弹窗」或「重配钥匙」重发；60 秒未确认将自动重配钥匙重发。"
        snap.state == AdbAuthState.KEY_STALE ->
            "点击「重配钥匙」生成全新 RSA 钥匙并重新授权，即可恢复高德避让、仪表歌名与蓝牙唤醒哨兵。"
        else ->
            "CarO 已每 24 小时自动发送轻量保活心跳；若车机 ROM 强制 7 天绝对过期，可点「重配钥匙」提前续签。"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Palette.WarnBackground)
            .border(1.dp, Palette.WarnBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = headline,
            color = Palette.Warn,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = subline,
            color = Palette.Text2,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ActionButton(
                text = "重新弹窗",
                kind = ActionKind.PRIMARY,
                onClick = {
                    app.localAdbManager.requestAuthorization(rekeyFirst = false, reason = "提示条重新弹窗") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    }
                },
            )
            ActionButton(
                text = "重配钥匙",
                kind = ActionKind.NORMAL,
                onClick = {
                    app.localAdbManager.rekeyAndRequestAuthorization(reason = "提示条重配钥匙") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    }
                },
            )
        }
    }
}

/**
 * 设置页：本机网络 ADB 授权状态、7 天有效期保活心跳与蓝牙唤醒哨兵管理卡片（改进 3 / 5 / 6）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdbAuthAndSentinelSettingsSection() {
    val context = LocalContext.current
    val app = context.applicationContext as? CaroApp ?: return
    val auth by app.localAdbManager.authSnapshot.collectAsState()
    val sentinel by app.localAdbManager.sentinelStatus.collectAsState()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    LaunchedEffect(Unit) {
        app.localAdbManager.refreshSentinelStatus()
    }

    val authBadgeText = when (auth.state) {
        AdbAuthState.APPROVED -> "已授权"
        AdbAuthState.WAITING_APPROVAL -> "等待确认 ${auth.waitingRemainingSec}s"
        AdbAuthState.KEY_STALE -> "钥匙已失效"
        AdbAuthState.NOT_APPROVED -> "未授权"
        AdbAuthState.ADB_OFF -> "ADB 未开启"
        AdbAuthState.UNKNOWN -> "未检测"
    }
    val authBadgeTone = when (auth.state) {
        AdbAuthState.APPROVED -> BadgeTone.POSITIVE
        AdbAuthState.WAITING_APPROVAL, AdbAuthState.KEY_STALE, AdbAuthState.NOT_APPROVED -> BadgeTone.WARN
        else -> BadgeTone.NEUTRAL
    }

    val keepaliveDesc = buildString {
        if (auth.lastKeepaliveAtMs > 0L) {
            append("上次保活心跳：").append(formatTime(auth.lastKeepaliveAtMs))
            append(if (auth.lastKeepaliveOk == true) "（正常）" else "（失败）")
            if (auth.daysSinceFirstApproval > 0) {
                append(" · 已连续运行第 ").append(auth.daysSinceFirstApproval).append(" 天")
            }
        } else {
            append("每 24 小时自动发送一次极轻量保活心跳（<100ms），持续刷新车机 ADB 7 天授权滚动窗口。")
        }
        if (auth.keyFingerprint.isNotEmpty()) {
            append(" · 钥匙指纹 ").append(auth.keyFingerprint)
        }
    }

    GroupRow(spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RowTitle("本机网络 ADB 授权与 7 天保活")
            StatusBadge(authBadgeText, authBadgeTone)
        }
        RowDescription(
            text = auth.statusMessage.ifBlank { "用于静默控制高德避让、仪表歌名、无障碍恢复与蓝牙唤醒哨兵。" },
            color = Palette.Text2,
        )
        RowDescription(text = keepaliveDesc)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ActionButton(
                text = if (auth.isWaiting) "等待确认 (${auth.waitingRemainingSec}s)" else "一键 ADB 授权",
                kind = ActionKind.PRIMARY,
                enabled = !auth.isWaiting,
                onClick = {
                    app.localAdbManager.requestAuthorization(rekeyFirst = false, reason = "设置页一键授权") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    }
                },
            )
            ActionButton(
                text = "重新配钥匙",
                kind = ActionKind.NORMAL,
                enabled = !auth.isWaiting,
                onClick = {
                    app.localAdbManager.rekeyAndRequestAuthorization(reason = "设置页重新配钥匙") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    }
                },
            )
            ActionButton(
                text = "立即保活心跳",
                kind = ActionKind.NORMAL,
                onClick = {
                    app.localAdbManager.runKeepaliveNow("设置页手动心跳") { _, msg ->
                        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                    }
                },
            )
        }
    }

    val sentinelBadgeText = when {
        sentinel.busy -> "检查中…"
        sentinel.running && sentinel.pid != null -> "运行中 PID ${sentinel.pid}"
        else -> "未注入"
    }
    val sentinelBadgeTone = if (sentinel.running) BadgeTone.POSITIVE else BadgeTone.NEUTRAL
    val sentinelInjectedTime = if (sentinel.lastInjectedAtMs > 0L) {
        "上次注入：${formatTime(sentinel.lastInjectedAtMs)} · 白名单 ${sentinel.watchedMacCount} 台手机"
    } else {
        "尚未注入（授权通过或投屏成功后会自动注入）"
    }

    GroupRow(spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RowTitle("蓝牙唤醒哨兵（防划掉自动拉活）")
            StatusBadge(sentinelBadgeText, sentinelBadgeTone)
        }
        RowDescription(
            text = sentinel.lastMessage.ifBlank { "通过本机 ADB 注入轻量守护进程，即使 CarO 被从最近任务划掉，手机连上车机蓝牙也会自动拉起 CarO 恢复投屏。" },
            color = if (sentinel.lastWarn) Palette.Warn else Palette.Text2,
        )
        RowDescription(text = sentinelInjectedTime)
        RowDescription(
            text = "边界说明：哨兵随车机断电自动结束，重启后的唤醒由「开机自动打开」或蓝牙监听覆盖；若车机重启前曾手动划掉 CarO，重启后打开一次 CarO 即可重新注入哨兵。",
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionButton(
                text = if (sentinel.busy) "注入中…" else "手动重新注入",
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
            Spacer(Modifier.width(4.dp))
            ActionButton(
                text = "刷新状态",
                kind = ActionKind.NORMAL,
                enabled = !sentinel.busy,
                onClick = { app.localAdbManager.refreshSentinelStatus() },
            )
        }
    }
}

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(epochMs))
