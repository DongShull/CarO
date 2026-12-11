package io.github.dongshull.caro.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.device.LocalDeviceProfile

internal enum class TotemMode { IDLE, PLUGGED_READY, CONNECTING, PROJECTING, WARNING }

/** 两段弧分别代表手机和车机，首帧就绪时闭合。状态文字由调用方提供。 */
@Composable
internal fun CockpitLinkTotem(
    mode: TotemMode,
    wired: Boolean,
    modifier: Modifier = Modifier,
    diameter: Dp = if (LocalCompact.current) 88.dp else 112.dp,
    accent: Color = if (mode == TotemMode.WARNING) Palette.Warn else Palette.Accent,
    centerContent: (@Composable (Modifier, Color) -> Unit)? = null,
) {
    val animationsEnabled = LocalDeviceProfile.current.enableUiAnimations
    val targetGap = when (mode) {
        TotemMode.IDLE, TotemMode.WARNING -> 38f
        TotemMode.PLUGGED_READY -> 26f
        TotemMode.CONNECTING -> 15f
        TotemMode.PROJECTING -> 0f
    }
    val gap = remember { Animatable(if (mode == TotemMode.PROJECTING && animationsEnabled) 15f else targetGap) }
    LaunchedEffect(targetGap, animationsEnabled) {
        if (animationsEnabled) gap.animateTo(targetGap, tween(240)) else gap.snapTo(targetGap)
    }

    val track = accent.copy(alpha = 0.14f)
    Box(modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val stroke = (size.minDimension * 0.045f).coerceAtLeast(2.dp.toPx())
            val radius = (size.minDimension / 2f - stroke * 1.55f).coerceAtLeast(0f)
            if (radius == 0f) return@Canvas
            val topLeft = center - Offset(radius, radius)
            val bounds = Size(2 * radius, 2 * radius)
            val currentGap = if (animationsEnabled) gap.value else targetGap
            drawCircle(track, radius, style = Stroke(stroke * 2.3f))
            if (currentGap < 1f) {
                drawCircle(accent, radius, style = Stroke(stroke))
            } else {
                drawArc(accent, -90f + currentGap / 2f, 180f - currentGap, false, topLeft, bounds,
                    style = Stroke(stroke, cap = StrokeCap.Round))
                drawArc(accent.copy(alpha = if (mode == TotemMode.IDLE) 0.55f else 0.82f),
                    90f + currentGap / 2f, 180f - currentGap, false, topLeft, bounds,
                    style = Stroke(stroke, cap = StrokeCap.Round))
            }
        }
        val glyphModifier = Modifier.size(diameter * 0.35f)
        if (centerContent != null) {
            centerContent(glyphModifier, accent)
        } else {
            val centerGlyph = when {
                mode == TotemMode.WARNING -> Glyphs.Alert
                mode == TotemMode.PROJECTING -> Glyphs.Check
                wired -> Glyphs.Plug
                else -> Glyphs.CarLink
            }
            Icon(centerGlyph, contentDescription = null, tint = accent, modifier = glyphModifier)
        }
    }
}
