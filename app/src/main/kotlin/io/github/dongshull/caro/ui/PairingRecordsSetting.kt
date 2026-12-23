package io.github.dongshull.caro.ui

import android.widget.Toast
import io.github.dongshull.caro.byd.HiCarDataGrants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.core.auth.TrustedPeer
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.trust.FileTrustStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

@Composable
internal fun PairingRecordsSetting() {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val grants = remember(context) { HiCarDataGrants(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val directory = remember(context) {
        File(context.noBackupFilesDir, FileTrustStore.DIRECTORY_NAME)
    }
    var peers by remember { mutableStateOf<List<TrustedPeer>?>(null) }
    var selected by remember { mutableStateOf<TrustedPeer?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    fun showResult(message: Int) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    GroupRow {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowHeader(
                title = stringResource(R.string.settings_pairings_row_title),
                help = stringResource(R.string.settings_pairings_row_hint),
                summary = stringResource(R.string.settings_pairings_row_summary),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            ActionButton(
                text = stringResource(R.string.settings_pairings),
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            peers = withContext(Dispatchers.IO) { FileTrustStore.open(directory).pairedPeers() }
                        } catch (e: IOException) {
                            Log.w("CarO-Trust", "读取配对记录失败：${e.message}")
                            showResult(R.string.settings_pairings_read_failed)
                        } finally {
                            busy = false
                        }
                    }
                },
            )
        }
    }

    val current = peers
    if (confirming) {
        val targetPeer = selected
        val targetLabel = if (targetPeer == null) {
            stringResource(R.string.settings_pairings_clear_all_target, current?.size ?: 0)
        } else {
            val index = current?.indexOf(targetPeer)?.takeIf { it >= 0 }?.plus(1) ?: 1
            stringResource(R.string.settings_pairings_delete_target, index, targetPeer.tailSuffix())
        }
        DialogCard(
            title = stringResource(
                if (selected == null) R.string.settings_pairings_clear_all_dialog_title
                else R.string.settings_pairings_delete_dialog_title,
            ),
            onDismiss = { confirming = false },
            buttons = {
                ActionButton(stringResource(android.R.string.cancel), onClick = { confirming = false })
                ActionButton(
                    stringResource(
                        if (selected == null) R.string.settings_pairings_clear_all_btn
                        else R.string.settings_pairings_delete,
                    ),
                    kind = ActionKind.DANGER,
                    onClick = {
                        val peer = selected
                        confirming = false
                        peers = null
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    FileTrustStore.open(directory).removePairedPeers(peer)
                                    grants.revoke(peer)
                                    val count = io.github.dongshull.caro.settings.WirelessPreferences(context).forgetPhones(peer)
                                    Log.i("CarO-Trust", "删除配对，全清=${peer == null}，同步移除自动拨号 $count 台")
                                }
                                showResult(R.string.settings_pairings_deleted)
                            } catch (e: IOException) {
                                Log.w("CarO-Trust", "删除配对记录失败：${e.message}")
                                showResult(R.string.settings_pairings_delete_failed)
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val warningShape = RoundedCornerShape(12.dp)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(warningShape)
                        .background(Palette.WarnBackground)
                        .border(1.dp, Palette.WarnBorder, warningShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Glyphs.Alert,
                        contentDescription = null,
                        tint = Palette.Warn,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = targetLabel,
                            style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                            color = Palette.Warn,
                        )
                        Text(
                            text = stringResource(
                                if (selected == null) R.string.settings_pairings_clear_all_hint
                                else R.string.settings_pairings_delete_one_hint,
                            ),
                            style = UiType.footer(compact),
                            color = Palette.Text2,
                        )
                    }
                }
                DialogText(stringResource(R.string.settings_pairings_confirm_extra), color = Palette.Text2)
            }
        }
    } else if (current != null) {
        DialogCard(
            title = stringResource(R.string.settings_pairings_row_title),
            onDismiss = { peers = null },
            buttons = {
                ActionButton(stringResource(R.string.settings_pairings_close), onClick = { peers = null })
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (current.isEmpty()) {
                    val emptyShape = RoundedCornerShape(12.dp)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(emptyShape)
                            .background(Palette.Card)
                            .border(1.dp, Palette.CardBorder, emptyShape)
                            .padding(vertical = 22.dp, horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.settings_pairings_empty),
                            style = UiType.rowTitle(compact),
                            color = Palette.Text2,
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.settings_pairings_list_summary, current.size),
                        style = UiType.footer(compact),
                        color = Palette.Muted,
                    )
                    current.forEachIndexed { index, peer ->
                        val rowShape = RoundedCornerShape(12.dp)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .background(Palette.Card)
                                .border(1.dp, Palette.CardBorder, rowShape)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Palette.Tint),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${index + 1}",
                                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                                    color = Palette.Accent,
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = stringResource(R.string.settings_pairings_phone_title, index + 1),
                                    style = UiType.rowTitle(compact).copy(fontWeight = FontWeight.SemiBold),
                                    color = Palette.Text,
                                )
                                Text(
                                    text = stringResource(R.string.settings_pairings_phone_suffix, peer.tailSuffix()),
                                    style = UiType.footer(compact),
                                    color = Palette.Muted,
                                )
                            }
                            var granted by remember(peer) { mutableStateOf(grants.has(peer)) }
                            if (granted) {
                                ActionButton(
                                    text = "撤销数据授权",
                                    onClick = {
                                        grants.revoke(peer)
                                        granted = false
                                        Log.i("CarO-Trust", "531 已撤销所选配对手机的数据访问记忆")
                                        Toast.makeText(context, "已清除授权记忆，下次请求时重新询问", Toast.LENGTH_LONG).show()
                                    },
                                )
                            }
                            ActionButton(
                                text = stringResource(R.string.settings_pairings_delete),
                                kind = ActionKind.DANGER,
                                onClick = {
                                    selected = peer
                                    confirming = true
                                },
                            )
                        }
                    }
                    if (current.size > 1) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            ActionButton(
                                text = stringResource(R.string.settings_pairings_clear_all),
                                kind = ActionKind.DANGER,
                                onClick = {
                                    selected = null
                                    confirming = true
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun TrustedPeer.tailSuffix(): String =
    authId.takeLast(3).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
