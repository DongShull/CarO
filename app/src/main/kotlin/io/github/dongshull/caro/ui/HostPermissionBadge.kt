package io.github.dongshull.caro.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.dongshull.caro.R
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.startup.HeadUnitAuthChecker

/**
 * 宿主机信息卡片右上角的权限徽章：
 * - 聚合检测 CarO 需要的车机权限，全部就绪显示绿色「权限已授权」，有缺失显示琥珀色「权限未授权」；
 * - 点击弹出统一的权限授权引导弹窗，逐项列出所有权限并提供一键授权/系统深链接跳转。
 */
@Composable
internal fun HostPermissionBadge(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val compact = LocalCompact.current
    val a11yConnected by CaroWheelKeyService.connected.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var showDialog by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val owner = findLifecycleOwner(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val report = remember(context, a11yConnected, refreshTick) {
        HeadUnitAuthChecker.inspect(context)
    }
    val granted = report.allGranted
    val shape = RoundedCornerShape(percent = 50)
    val interactionSource = remember { MutableInteractionSource() }
    val background = if (granted) Palette.PositiveBackground else Palette.WarnBackground
    val border = if (granted) Palette.PositiveBorder else Palette.WarnBorder
    val foreground = if (granted) Palette.Positive else Palette.Warn
    val label = stringResource(
        if (granted) R.string.host_info_permissions_granted else R.string.host_info_permissions_missing,
    )

    Row(
        modifier
            .pressScale(interactionSource, pressedScale = 0.95f)
            .clip(shape)
            .background(background)
            .border(1.dp, border, shape)
            .dpadFocusRing(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = stringResource(R.string.host_info_permissions_open),
            ) {
                Log.i("CarO-UI", "点击宿主机权限徽章：${if (granted) "已授权" else "未授权"}")
                showDialog = true
            }
            .padding(horizontal = if (compact) 8.dp else 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (granted) Glyphs.Check else Glyphs.Alert,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = label,
            style = UiType.footer(compact).copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = foreground,
            maxLines = 1,
        )
    }

    if (showDialog) {
        HeadUnitAuthDialog(
            onDismiss = {
                showDialog = false
                refreshTick++
            },
        )
    }
}
