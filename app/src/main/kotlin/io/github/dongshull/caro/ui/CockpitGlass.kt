package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.device.LocalDeviceProfile

@Composable
internal fun Modifier.cockpitBackdrop(): Modifier {
    val base = Palette.Background
    if (!LocalDeviceProfile.current.enableUiEffects) return background(base)
    val glow = if (Palette.dark) Color(0xFF202E40) else Color(0xFFD6E7F6)
    return drawWithCache {
        val ambientLight = Brush.radialGradient(
            colors = listOf(glow, base),
            center = Offset(size.width * 0.24f, 0f),
            radius = size.maxDimension.coerceAtLeast(1f),
        )
        onDrawBehind { drawRect(ambientLight) }
    }
}

@Composable
internal fun Modifier.cockpitGlass(
    shape: RoundedCornerShape,
    base: Color,
    edge: Color,
    overlay: Boolean = false,
): Modifier {
    val effectsEnabled = LocalDeviceProfile.current.enableUiEffects
    val dark = overlay || Palette.dark
    val fill = base.copy(alpha = if (!effectsEnabled) 1f else if (overlay) 0.95f else 0.88f)
    val surface = clip(shape).background(fill)
    if (!effectsEnabled) return surface.border(1.dp, edge, shape)

    val reflection = if (dark) Color(0x386FA9CB) else Color(0xEFFFFFFF)
    val edgeLight = if (dark) Color(0x78C5E8FC) else Color(0xFFFFFFFF)
    val rim = Brush.verticalGradient(0f to edgeLight, 0.42f to edge, 1f to edge)
    return surface
        .drawWithCache {
            val reflectionBrush = Brush.radialGradient(
                colors = listOf(reflection, Color.Transparent),
                center = Offset(size.width * 0.18f, 0f),
                radius = (size.maxDimension * 0.76f).coerceAtLeast(1f),
            )
            onDrawBehind { drawRect(reflectionBrush) }
        }
        .border(1.dp, rim, shape)
}
