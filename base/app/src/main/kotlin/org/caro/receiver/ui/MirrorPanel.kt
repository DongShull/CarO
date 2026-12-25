package org.caro.receiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import org.caro.receiver.platform.display.MirrorOverlayPhysics
import org.caro.receiver.vehicle.VehicleBridge
import org.caro.receiver.projection.api.MirrorPresentation
import org.caro.receiver.projection.api.MirrorSize
import org.caro.receiver.platform.log.Log
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * 镜像页内兜底承载面板（全屏态或未授悬浮窗权限时的兜底）：
 * - 小窗态采用原厂边框数值（左右 38dp / 上 32dp / 下 22dp，圆角 20dp，阴影 3dp，默认贴左上吸附）；
 * - 去掉黑方框与 44dp 常驻标题栏；浮动菜单条 3 秒自动隐藏，轻点边框唤出，拖动边框自由移动。
 */
@Composable
internal fun MirrorPanel(
    state: MirrorPresentation?,
    action: (Int, MirrorSize?) -> Unit,
    overlayPermissionMissing: Boolean = false,
    onRequestOverlayPermission: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (state == null) {
        content()
        return
    }
    val context = LocalContext.current
    val frameSpec = VehicleBridge.mirrorFrame(context)
    var editing by remember(state.attempt, state.needsResolution, state.secure) { mutableStateOf(false) }
    var menuVisible by remember(state.attempt, state.fullscreen) { mutableStateOf(!state.secure) }
    var menuPokeToken by remember(state.attempt) { mutableIntStateOf(0) }

    LaunchedEffect(menuVisible, menuPokeToken, state.fullscreen, state.secure, frameSpec.menuAutoHideMillis) {
        if (menuVisible && !state.fullscreen && !state.secure) {
            delay(frameSpec.menuAutoHideMillis)
            menuVisible = false
            Log.i("CarO-MirrorPanel", "页内镜像菜单显隐：visible=false reason=自动隐藏(${frameSpec.menuAutoHideMillis}ms)")
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val edgeMargin = MirrorOverlayPhysics.EDGE_MARGIN_DP.dp
        val width = with(density) { state.display.width.toDp() }.coerceAtMost((maxWidth - edgeMargin * 2).coerceAtLeast(64.dp))
        val height = with(density) { state.display.height.toDp() }.coerceAtMost((maxHeight - edgeMargin * 2).coerceAtLeast(64.dp))
        val maxDx = with(density) { (maxWidth - width - edgeMargin * 2).coerceAtLeast(0.dp).toPx() }
        val maxDy = with(density) { (maxHeight - height - edgeMargin * 2).coerceAtLeast(0.dp).toPx() }
        var drag by remember(state.attempt, maxDx, maxDy) { mutableStateOf(Offset.Zero) }
        val outerShape = RoundedCornerShape(frameSpec.cornerRadiusDp.dp)
        val innerShape = RoundedCornerShape(frameSpec.innerCornerRadiusDp.dp)

        LaunchedEffect(state.attempt, state.display, state.fullscreen) {
            if (!state.fullscreen) {
                Log.i(
                    "CarO-MirrorPanel",
                    "页内小窗渲染：display=${state.display} 边框(dp)=L/R:${frameSpec.horizontalBorderDp}," +
                        "T:${frameSpec.topBorderDp},B:${frameSpec.bottomBorderDp} " +
                        "圆角=${frameSpec.cornerRadiusDp}dp 阴影=${frameSpec.shadowElevationDp}dp " +
                        "overlayPermMissing=$overlayPermissionMissing",
                )
            }
        }

        val frameModifier = if (state.fullscreen) {
            Modifier.fillMaxSize().background(Color.Black)
        } else {
            Modifier
                .align(Alignment.TopStart)
                .padding(start = edgeMargin, top = edgeMargin)
                .offset { IntOffset(drag.x.roundToInt(), drag.y.roundToInt()) }
                .size(width, height)
                .shadow(frameSpec.shadowElevationDp.dp, outerShape, clip = false)
                .clip(outerShape)
                .background(Color(0xEC161B24))
                .border(1.dp, Color(0x30FFFFFF), outerShape)
                .pointerInput(maxDx, maxDy, state.secure) {
                    detectTapGestures {
                        if (!state.secure) {
                            menuVisible = !menuVisible
                            menuPokeToken++
                            Log.i("CarO-MirrorPanel", "页内镜像菜单显隐：visible=$menuVisible reason=点击边框")
                        }
                    }
                }
                .pointerInput(maxDx, maxDy) {
                    detectDragGestures(
                        onDragStart = {
                            if (!state.secure) {
                                menuVisible = true
                                menuPokeToken++
                            }
                        },
                        onDragEnd = {
                            val snappedX = if (drag.x <= maxDx / 2f) 0f else maxDx
                            drag = Offset(snappedX, drag.y.coerceIn(0f, maxDy))
                            menuPokeToken++
                        },
                    ) { change, delta ->
                        change.consume()
                        drag = Offset(
                            (drag.x + delta.x).coerceIn(0f, maxDx),
                            (drag.y + delta.y).coerceIn(0f, maxDy),
                        )
                    }
                }
        }

        Box(frameModifier.then(if (state.secure) Modifier.pointerInput(Unit) { detectTapGestures { } } else Modifier)) {
            val videoModifier = if (state.fullscreen) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxSize()
                    .padding(
                        start = frameSpec.horizontalBorderDp.dp,
                        end = frameSpec.horizontalBorderDp.dp,
                        top = frameSpec.topBorderDp.dp,
                        bottom = frameSpec.bottomBorderDp.dp,
                    )
                    .clip(innerShape)
            }
            Box(videoModifier, contentAlignment = Alignment.Center) {
                if (state.secure) {
                    Text("手机正在显示受保护内容", color = Color.White)
                } else {
                    content()
                }
            }

            val showMenu = !state.secure && (if (state.fullscreen) state.canToggle else menuVisible || state.needsResolution || overlayPermissionMissing)
            if (showMenu) {
                Row(
                    modifier = Modifier
                        .align(if (state.fullscreen) Alignment.TopEnd else Alignment.TopCenter)
                        .padding(top = 2.dp, end = if (state.fullscreen) 12.dp else 0.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xD71C222C))
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!state.fullscreen) {
                        Text("⠿", color = Color(0xD2FFFFFF), modifier = Modifier.padding(horizontal = 4.dp))
                    }
                    if (state.needsResolution) {
                        TextButton(onClick = { editing = true }) { Text("填分辨率", color = Color.White) }
                    } else {
                        if (!state.fullscreen && overlayPermissionMissing && onRequestOverlayPermission != null) {
                            TextButton(onClick = onRequestOverlayPermission) {
                                Text("开悬浮窗", color = Color(0xFFFFD166))
                            }
                        }
                        TextButton(
                            enabled = state.canToggle,
                            onClick = {
                                menuPokeToken++
                                action(state.attempt, null)
                            },
                        ) {
                            Text(
                                if (state.fullscreen) "退出全屏" else "全屏",
                                color = if (state.canToggle) Color.White else Color.Gray,
                            )
                        }
                    }
                }
            }
        }
    }
    if (editing) ResolutionDialog({ editing = false }) {
        editing = false
        action(state.attempt, it)
    }
}

@Composable
private fun ResolutionDialog(dismiss: () -> Unit, apply: (MirrorSize) -> Unit) {
    var width by remember { mutableStateOf("") }
    var height by remember { mutableStateOf("") }
    val w = width.toIntOrNull()
    val h = height.toIntOrNull()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("手机屏幕分辨率") },
        text = {
            Column {
                Text("手机未上报分辨率。请按手机当前屏幕方向填写实际像素，仅本次连接使用。")
                OutlinedTextField(width, { width = it.filter(Char::isDigit).take(5) }, label = { Text("宽度（像素）") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(height, { height = it.filter(Char::isDigit).take(5) }, label = { Text("高度（像素）") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
        },
        confirmButton = {
            TextButton(enabled = w != null && w > 0 && h != null && h > 0,
                onClick = { if (w != null && h != null) apply(MirrorSize(w, h)) }) { Text("应用") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
