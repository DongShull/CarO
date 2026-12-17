package io.github.dongshull.caro.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = {
                Text(stringResource(if (selected == null) R.string.settings_pairings_clear_all else R.string.settings_pairings_delete_one))
            },
            text = { Text(stringResource(R.string.settings_pairings_confirm)) },
            dismissButton = {
                ActionButton(stringResource(android.R.string.cancel), onClick = { confirming = false })
            },
            confirmButton = {
                ActionButton(
                    stringResource(R.string.settings_pairings_delete),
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
        )
    } else if (current != null) {
        AlertDialog(
            onDismissRequest = { peers = null },
            title = { Text(stringResource(R.string.settings_pairings)) },
            text = {
                if (current.isEmpty()) {
                    Text(stringResource(R.string.settings_pairings_empty))
                } else {
                    Column(
                        Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        current.forEachIndexed { index, peer ->
                            val suffix = peer.authId.takeLast(3).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
                            ActionButton(
                                stringResource(R.string.settings_pairings_phone, index + 1, suffix),
                                onClick = {
                                    selected = peer
                                    confirming = true
                                },
                            )
                        }
                        ActionButton(
                            stringResource(R.string.settings_pairings_clear_all),
                            kind = ActionKind.DANGER,
                            onClick = {
                                selected = null
                                confirming = true
                            },
                        )
                    }
                }
            },
            confirmButton = {
                ActionButton(stringResource(R.string.settings_pairings_close), onClick = { peers = null })
            },
        )
    }
}
