package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.byd.MirrorPresentation
import io.github.dongshull.caro.core.session.MirrorSize
import kotlin.math.roundToInt

/** 悬在 CarO 首页上，只有标题栏能拖动，画面内的手势全部交给原 ProjectionView。 */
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
    var editing by remember(state.attempt, state.needsResolution, state.secure) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val bar = 44.dp
        val width = with(density) { state.display.width.toDp() }.coerceAtMost(maxWidth)
        val height = with(density) { state.display.height.toDp() }.coerceAtMost((maxHeight - bar).coerceAtLeast(1.dp))
        val dx = with(density) { ((maxWidth - width) / 2).toPx() }
        val dy = with(density) { ((maxHeight - height - bar) / 2).toPx().coerceAtLeast(0f) }
        var drag by remember(state.attempt, dx, dy) { mutableStateOf(Offset.Zero) }
        val panel = if (state.fullscreen) Modifier.fillMaxSize() else Modifier
            .align(Alignment.Center)
            .offset { IntOffset(drag.x.roundToInt(), drag.y.roundToInt()) }
            .size(width, height + bar)
        Box(panel.background(Color.Black).then(
            if (state.secure) Modifier.pointerInput(Unit) { detectTapGestures { } } else Modifier,
        )) {
            val video = if (state.fullscreen) Modifier.fillMaxSize() else Modifier.align(Alignment.BottomCenter).size(width, height)
            Box(video, contentAlignment = Alignment.Center) {
                if (state.secure) {
                    Text("手机正在显示受保护内容", color = Color.White)
                } else {
                    content()
                }
            }
            if (!state.secure && (!state.fullscreen || state.canToggle)) {
                Row(
                    Modifier.align(Alignment.TopEnd)
                        .then(if (state.fullscreen) Modifier else Modifier.fillMaxWidth())
                        .height(bar).background(Color(0xED202631)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!state.fullscreen) {
                        Box(
                            Modifier.weight(1f).fillMaxHeight().pointerInput(dx, dy) {
                                detectDragGestures { change, delta ->
                                    change.consume()
                                    drag = Offset((drag.x + delta.x).coerceIn(-dx, dx), (drag.y + delta.y).coerceIn(-dy, dy))
                                }
                            },
                            contentAlignment = Alignment.Center,
                        ) { Text("⠿  镜像", color = Color.White, maxLines = 1) }
                    }
                    if (state.needsResolution) {
                        TextButton(onClick = { editing = true }) { Text("填分辨率", color = Color.White) }
                    } else {
                        if (!state.fullscreen && overlayPermissionMissing && onRequestOverlayPermission != null) {
                            TextButton(onClick = onRequestOverlayPermission) {
                                Text("开悬浮窗", color = Color(0xFFFFD166))
                            }
                        }
                        TextButton(enabled = state.canToggle, onClick = { action(state.attempt, null) }) {
                            Text(if (state.fullscreen) "退出全屏" else "全屏",
                                color = if (state.canToggle) Color.White else Color.Gray)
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
