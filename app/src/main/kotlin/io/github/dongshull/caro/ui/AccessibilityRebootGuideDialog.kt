package io.github.dongshull.caro.ui

import android.app.ActivityOptions
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.dongshull.caro.AppIntents
import io.github.dongshull.caro.input.AccessibilityRecoveryStore
import io.github.dongshull.caro.input.CaroWheelKeyService

/**
 * 车机整机重启后无障碍授权丢失引导卡（改进 4）：
 * - 引导车主一键拉起 BYD 无障碍设置页并开关一次 CarO（2 秒完成）；
 * - 持续监听 [CaroWheelKeyService.connected] StateFlow，一旦绑定成功立即自动收起、拉回 CarO 界面并 Toast「方向盘按键已激活」；
 * - 每个开机/点火周期最多自动弹出 1 次，手动关闭后本周期不再打扰。
 */
@Composable
internal fun AccessibilityRebootGuideDialog(
    autoLaunchSettingsOnAppear: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val connected by CaroWheelKeyService.connected.collectAsState()
    var launchedSettings by remember { mutableStateOf(false) }

    LaunchedEffect(autoLaunchSettingsOnAppear) {
        if (autoLaunchSettingsOnAppear && !launchedSettings) {
            launchedSettings = CaroWheelKeyService.openAccessibilitySettings(context)
        }
    }

    LaunchedEffect(connected) {
        if (connected) {
            Toast.makeText(context, "方向盘按键已激活", Toast.LENGTH_SHORT).show()
            if (launchedSettings) {
                runCatching {
                    val pi = AppIntents.openApp(context)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val opts = ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(
                                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                            )
                            .toBundle()
                        pi.send(context, 0, null, null, null, null, opts)
                    } else {
                        pi.send()
                    }
                }
            }
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = {
            AccessibilityRecoveryStore.markDismissedThisBoot(context)
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.86f)
                .clip(RoundedCornerShape(18.dp))
                .background(Palette.Raised)
                .border(1.dp, Palette.CardBorder, RoundedCornerShape(18.dp))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "车机重启后需重新激活方向盘按键",
                    color = Palette.Text,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
                StatusBadge("2 秒完成", BadgeTone.WARN)
            }
            Text(
                text = "车机整机重启后，系统安全策略会清除第三方无障碍绑定（此为车机 ROM 行为，非 CarO 故障）。请点击下方按钮前往无障碍页面，开关一次「CarO」即可恢复方向盘切歌、语音与挂断键；开启后 CarO 会自动返回并提示。",
                color = Palette.Text2,
                fontSize = 14.sp,
                lineHeight = 21.sp,
            )
            if (launchedSettings) {
                Text(
                    text = "已打开系统无障碍页，正在等待检测到绑定成功…",
                    color = Palette.Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            ) {
                ActionButton(
                    text = "本周期不再提示",
                    kind = ActionKind.NORMAL,
                    onClick = {
                        AccessibilityRecoveryStore.markDismissedThisBoot(context)
                        onDismiss()
                    },
                )
                ActionButton(
                    text = "立即前往无障碍页",
                    kind = ActionKind.PRIMARY,
                    onClick = {
                        val opened = CaroWheelKeyService.openAccessibilitySettings(context)
                        launchedSettings = opened
                        if (!opened) {
                            Toast.makeText(context, "未能打开系统无障碍页面，请在车机设置中手动开启 CarO 无障碍", Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
        }
    }
}
