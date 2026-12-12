package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp

/** 墨蓝炭黑座舱底色：右上品牌蓝微光 + 左下状态绿微光，层次来自色彩而不是大渐变。 */
@Composable
internal fun Modifier.cockpitBackdrop(): Modifier = background(Palette.Background).drawBehind {
    drawRect(
        Brush.radialGradient(
            colors = listOf(Palette.Tint, Color.Transparent),
            center = Offset(size.width * 0.78f, -size.height * 0.18f),
            radius = size.width * 0.80f,
        ),
    )
    drawRect(
        Brush.radialGradient(
            colors = listOf(Palette.PositiveBackground, Color.Transparent),
            center = Offset(-size.width * 0.12f, size.height * 1.12f),
            radius = size.width * 0.62f,
        ),
    )
}

@Composable
internal fun Modifier.cockpitPanel(
    shape: RoundedCornerShape,
    stateTint: Color = Color.Transparent,
    stateRim: Color = Color.Transparent,
    projection: Boolean = false,
): Modifier {
    val base = if (projection) Palette.Raised else Palette.Card
    return clip(shape)
        .background(stateTint.compositeOver(base))
        .border(1.dp, stateRim.compositeOver(Palette.CardBorder), shape)
}
