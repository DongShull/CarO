package org.caro.receiver.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.identity.DeviceIdentity
import org.caro.receiver.identity.DeviceIdentitySnapshot

/**
 * 设置 → 诊断页的设备身份码卡片：短 ID 大字展示、长 ID 小字展示、可分别复制；
 * 身份码为哈希派生不可逆，复制/显示不会暴露原始序列号或 Android ID。
 */
@Composable
internal fun DeviceIdentityCard() {
    val context = LocalContext.current
    val compact = LocalCompact.current
    var snapshot by remember { mutableStateOf(DeviceIdentity.peek()) }
    LaunchedEffect(context) {
        if (snapshot == null) {
            snapshot = withContext(Dispatchers.IO) {
                runCatching { DeviceIdentity.get(context.applicationContext) }.getOrNull()
            }
        }
    }
    val current: DeviceIdentitySnapshot = snapshot ?: return
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Palette.Card, shape)
            .border(1.dp, Palette.CardBorder, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                RowTitle(stringResource(R.string.settings_diag_identity_title))
                Text(
                    current.shortId,
                    style = UiType.value(compact).copy(
                        fontSize = if (compact) 20.sp else 24.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.5.sp,
                    ),
                    color = Palette.Text,
                )
                RowDescription(stringResource(R.string.settings_diag_identity_long_label, current.longId))
                RowDescription(
                    stringResource(
                        R.string.settings_diag_identity_meta,
                        current.vehicleId,
                        current.vehicleClass.summary,
                    ),
                )
                if (current.degraded) {
                    RowNote(stringResource(R.string.settings_diag_identity_degraded), warn = true)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ActionButton(
                    text = stringResource(R.string.settings_diag_identity_copy_short),
                    kind = ActionKind.NORMAL,
                    onClick = {
                        copyIdentityText(context, current.shortId, "identity_short")
                        Toast.makeText(
                            context,
                            context.getString(R.string.settings_diag_identity_copied_short, current.shortId),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
                ActionButton(
                    text = stringResource(R.string.settings_diag_identity_copy_long),
                    kind = ActionKind.NORMAL,
                    onClick = {
                        copyIdentityText(context, current.longId, "identity_long")
                        Toast.makeText(
                            context,
                            context.getString(R.string.settings_diag_identity_copied_long),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }
    }
}

private fun copyIdentityText(context: Context, text: String, label: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
