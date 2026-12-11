package io.github.dongshull.caro.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.device.LocalDeviceProfile
import kotlin.math.PI
import kotlin.math.sin

/** v0.3.36 待连接图形，等比绘制在首页连接环的图标位置。 */
@Composable
internal fun IdleConnectionGlyph(
    wired: Boolean,
    plugged: Boolean,
    accent: Color,
    modifier: Modifier,
) {
    val compact = LocalCompact.current
    val phaseState = if (LocalDeviceProfile.current.enableUiAnimations) {
        val transition = rememberInfiniteTransition(label = "totem_idle")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "idle_stream",
        )
    } else {
        null
    }
    val surfaceFill = accent.copy(alpha = 0.08f)
    val innerScreenBg = accent.copy(alpha = 0.08f)
    val mutedStroke = accent.copy(alpha = 0.70f)
    val softDetail = accent.copy(alpha = 0.28f)
    val routePath = remember { Path() }
    val chevronPath = remember { Path() }

    Canvas(modifier) {
        val phase = phaseState?.value ?: 0.5f
        val breath = (0.5f - 0.5f * kotlin.math.cos(phase * 2.0 * PI)).toFloat()
        val w = (if (compact) 244.dp else 296.dp).toPx()
        val h = (if (compact) 96.dp else 118.dp).toPx()
        val factor = minOf(size.width / w, size.height / h)
        if (factor <= 0f) return@Canvas
        val strokeThin = maxOf(1.5.dp.toPx(), 0.65.dp.toPx() / factor)
        val strokeStrong = maxOf(1.8.dp.toPx(), 0.8.dp.toPx() / factor)

        withTransform({
            translate((size.width - w * factor) * 0.5f, (size.height - h * factor) * 0.5f)
            scale(factor, factor, pivot = Offset.Zero)
        }) {
            // 1. 左侧：车机中控大屏硬件轮廓（含左侧 Dock + 地图导航曲线 + 右侧双卡片）
            val carLeft = w * 0.03f
            val carTop = h * 0.12f
            val carW = w * 0.39f
            val carH = h * 0.66f
            val carRadius = CornerRadius(11.dp.toPx(), 11.dp.toPx())
            val carBorder = if (!plugged) mutedStroke else accent.copy(alpha = 0.82f)

            drawRoundRect(
                color = surfaceFill,
                topLeft = Offset(carLeft, carTop),
                size = Size(carW, carH),
                cornerRadius = carRadius,
            )
            val bezel = 3.5.dp.toPx()
            drawRoundRect(
                color = innerScreenBg,
                topLeft = Offset(carLeft + bezel, carTop + bezel),
                size = Size(carW - bezel * 2, carH - bezel * 2),
                cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx()),
            )
            drawRoundRect(
                color = carBorder,
                topLeft = Offset(carLeft, carTop),
                size = Size(carW, carH),
                cornerRadius = carRadius,
                style = Stroke(width = strokeStrong),
            )

            // 中控屏内部：左侧细 Dock 栏 + 主导航区 + 右侧双小组件
            val pad = 7.dp.toPx()
            val dockW = 7.dp.toPx()
            val innerH = carH - pad * 2
            val innerTint = softDetail
            drawRoundRect(
                color = innerTint.copy(alpha = innerTint.alpha * 1.15f),
                topLeft = Offset(carLeft + pad, carTop + pad),
                size = Size(dockW, innerH),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            )
            val mapLeft = carLeft + pad + dockW + 4.dp.toPx()
            val remainW = carW - pad * 2 - dockW - 8.dp.toPx()
            val mapW = remainW * 0.58f
            drawRoundRect(
                color = innerTint,
                topLeft = Offset(mapLeft, carTop + pad),
                size = Size(mapW, innerH),
                cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
            )
            // 地图区极简导航路线
            routePath.rewind()
            routePath.moveTo(mapLeft + mapW * 0.24f, carTop + pad + innerH * 0.78f)
            routePath.quadraticTo(
                mapLeft + mapW * 0.34f,
                carTop + pad + innerH * 0.44f,
                mapLeft + mapW * 0.72f,
                carTop + pad + innerH * 0.28f,
            )
            drawPath(
                path = routePath,
                color = accent.copy(alpha = if (!plugged) 0.45f else 0.85f),
                style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round),
            )
            drawCircle(
                color = accent.copy(alpha = if (!plugged) 0.75f else 1f),
                radius = 2.4.dp.toPx(),
                center = Offset(mapLeft + mapW * 0.72f, carTop + pad + innerH * 0.28f),
            )

            val rightX = mapLeft + mapW + 4.dp.toPx()
            val rightW = remainW - mapW
            val cardH = (innerH - 4.dp.toPx()) * 0.5f
            drawRoundRect(
                color = innerTint,
                topLeft = Offset(rightX, carTop + pad),
                size = Size(rightW, cardH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            )
            drawRoundRect(
                color = innerTint.copy(alpha = innerTint.alpha * 0.72f),
                topLeft = Offset(rightX, carTop + pad + cardH + 4.dp.toPx()),
                size = Size(rightW, cardH),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            )

            // 中控悬浮底座线
            val standY = carTop + carH + 7.dp.toPx()
            drawLine(
                color = mutedStroke.copy(alpha = 0.55f),
                start = Offset(carLeft + carW * 0.24f, standY),
                end = Offset(carLeft + carW * 0.76f, standY),
                strokeWidth = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // 2. 右侧：手机硬件轮廓（含微缩内屏与状态条）
            val phoneW = w * 0.17f
            val phoneH = h * 0.76f
            val phoneLeft = w * 0.80f
            val phoneTop = (h - phoneH) * 0.5f
            val phoneRadius = CornerRadius(9.dp.toPx(), 9.dp.toPx())
            val phoneBorder = if (!plugged) mutedStroke else accent.copy(alpha = 0.85f)
            drawRoundRect(
                color = surfaceFill,
                topLeft = Offset(phoneLeft, phoneTop),
                size = Size(phoneW, phoneH),
                cornerRadius = phoneRadius,
            )
            val pBezel = 3.dp.toPx()
            drawRoundRect(
                color = innerScreenBg,
                topLeft = Offset(phoneLeft + pBezel, phoneTop + pBezel),
                size = Size(phoneW - pBezel * 2, phoneH - pBezel * 2),
                cornerRadius = CornerRadius(6.5.dp.toPx(), 6.5.dp.toPx()),
            )
            drawRoundRect(
                color = phoneBorder,
                topLeft = Offset(phoneLeft, phoneTop),
                size = Size(phoneW, phoneH),
                cornerRadius = phoneRadius,
                style = Stroke(width = strokeStrong),
            )
            // 顶部灵动听筒条 + 屏幕内极简卡片 + 底部手势条
            drawLine(
                color = mutedStroke,
                start = Offset(phoneLeft + phoneW * 0.34f, phoneTop + 7.dp.toPx()),
                end = Offset(phoneLeft + phoneW * 0.66f, phoneTop + 7.dp.toPx()),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawRoundRect(
                color = accent.copy(alpha = if (!plugged) 0.16f else 0.26f),
                topLeft = Offset(phoneLeft + 7.dp.toPx(), phoneTop + 16.dp.toPx()),
                size = Size(phoneW - 14.dp.toPx(), phoneH * 0.24f),
                cornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
            )
            drawRoundRect(
                color = softDetail,
                topLeft = Offset(phoneLeft + 7.dp.toPx(), phoneTop + 16.dp.toPx() + phoneH * 0.24f + 4.dp.toPx()),
                size = Size(phoneW - 14.dp.toPx(), phoneH * 0.18f),
                cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            )
            drawLine(
                color = if (!plugged) softDetail else accent.copy(alpha = 0.6f),
                start = Offset(phoneLeft + phoneW * 0.30f, phoneTop + phoneH - 6.dp.toPx()),
                end = Offset(phoneLeft + phoneW * 0.70f, phoneTop + phoneH - 6.dp.toPx()),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // 3. 中央互联通道（双平行流光信号轨）
            val linkLeft = carLeft + carW + 10.dp.toPx()
            val linkRight = phoneLeft - 10.dp.toPx()
            val midY = h * 0.47f
            val railGap = 7.dp.toPx()
            val topY = midY - railGap
            val botY = midY + railGap

            if (wired || plugged) {
                drawLine(
                    color = accent.copy(alpha = 0.28f + 0.35f * breath),
                    start = Offset(linkLeft, midY),
                    end = Offset(linkRight, midY),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                val plugX = linkRight - (linkRight - linkLeft) * phase
                val a = sin(phase * PI).toFloat().coerceIn(0f, 1f)
                drawCircle(accent.copy(alpha = a * 0.85f), 2.8.dp.toPx(), Offset(plugX, midY))
            } else {
                // 双平行无线轨 + 方向小箭标，克制且无歧义
                drawLine(
                    color = accent.copy(alpha = 0.22f + 0.18f * breath),
                    start = Offset(linkLeft, topY),
                    end = Offset(linkRight, topY),
                    strokeWidth = strokeThin,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = accent.copy(alpha = 0.14f + 0.12f * breath),
                    start = Offset(linkLeft, botY),
                    end = Offset(linkRight, botY),
                    strokeWidth = strokeThin,
                    cap = StrokeCap.Round,
                )
                // 上轨左向轻柔光点（手机 → 车机）
                val xTop = linkRight - (linkRight - linkLeft) * phase
                val aTop = sin(phase * PI).toFloat().coerceIn(0f, 1f)
                drawCircle(accent.copy(alpha = aTop * 0.22f), 5.5.dp.toPx(), Offset(xTop, topY))
                drawCircle(accent.copy(alpha = aTop * 0.9f), 2.5.dp.toPx(), Offset(xTop, topY))

                // 下轨右向微光点（车机 → 手机）
                val pBot = (phase + 0.5f) % 1f
                val xBot = linkLeft + (linkRight - linkLeft) * pBot
                val aBot = sin(pBot * PI).toFloat().coerceIn(0f, 1f) * 0.55f
                drawCircle(accent.copy(alpha = aBot), 2.dp.toPx(), Offset(xBot, botY))

                // 上轨末端极细左向箭头提示投屏方向
                val arrowSize = 3.2.dp.toPx()
                chevronPath.rewind()
                chevronPath.moveTo(linkLeft + arrowSize, topY - arrowSize)
                chevronPath.lineTo(linkLeft, topY)
                chevronPath.lineTo(linkLeft + arrowSize, topY + arrowSize)
                drawPath(
                    path = chevronPath,
                    color = accent.copy(alpha = 0.45f + 0.25f * breath),
                    style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}
