package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.device.LocalDeviceProfile

@Composable
internal fun Modifier.cockpitBackdrop(): Modifier {
    val base = Palette.Background
    if (!LocalDeviceProfile.current.enableUiEffects) return background(base)
    val primaryGlow = Palette.BridgeGlow
    val secondaryGlow = Palette.BridgeGlowSecondary
    return drawWithCache {
        val centerLight = Brush.radialGradient(
            colors = listOf(primaryGlow, Color.Transparent),
            center = Offset(size.width * 0.50f, size.height * 0.34f),
            radius = (size.maxDimension * 0.58f).coerceAtLeast(1f),
        )
        val cornerLight = Brush.radialGradient(
            colors = listOf(secondaryGlow, Color.Transparent),
            center = Offset(size.width * 0.90f, size.height * 0.04f),
            radius = (size.maxDimension * 0.44f).coerceAtLeast(1f),
        )
        onDrawBehind {
            drawRect(base)
            drawRect(centerLight)
            drawRect(cornerLight)
        }
    }
}

@Composable
internal fun Modifier.cockpitGlass(
    shape: RoundedCornerShape,
    stateTint: Color = Color.Transparent,
    stateRim: Color = Color.Transparent,
    projection: Boolean = false,
): Modifier {
    val colors = Palette.Glass
    val showReflection = LocalDeviceProfile.current.enableUiEffects
    val body = if (projection) colors.projectionBody else colors.body
    val fill = stateTint.copy(alpha = stateTint.alpha * colors.stateTintAlpha)
        .compositeOver(body.copy(alpha = 1f))
        .copy(alpha = body.alpha)
    return clip(shape).drawWithCache {
        if (size.minDimension <= 0f) return@drawWithCache onDrawBehind {}
        val thickness = 0.75.dp.toPx().coerceAtMost(size.minDimension)
        val inset = thickness / 2
        // All glass shapes have uniform corners. Inset the stroke to keep it inside the clip.
        val outline = shape.createOutline(size, layoutDirection, this)
        val radius = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        val rimRadius = CornerRadius((radius - inset).coerceAtLeast(0f))
        val rimSize = Size(size.width - thickness, size.height - thickness)
        val stroke = Stroke(thickness)
        val rimStops = colors.rim.map { (stop, color) -> stop to stateRim.compositeOver(color) }
        val rim = Brush.verticalGradient(*rimStops.toTypedArray())
        // Composite the depth stops into the tint once so the translucent body takes one draw.
        val bodyStops = colors.depth.map { (stop, color) -> stop to color.compositeOver(fill) }
        val bodyBrush = Brush.verticalGradient(*bodyStops.toTypedArray())
        val reflection = if (showReflection) Brush.radialGradient(
            *colors.reflection.toTypedArray(),
            center = Offset(size.width * 0.16f, 0f),
            radius = (size.height * 0.85f + size.width * 0.25f).coerceAtLeast(1f),
        ) else null
        val rimOrigin = Offset(inset, inset)
        onDrawBehind {
            drawRect(bodyBrush)
            reflection?.let { drawRect(it) }
            drawRoundRect(rim, rimOrigin, rimSize, rimRadius, style = stroke)
        }
    }
}
