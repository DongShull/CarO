package io.github.dongshull.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.cockpitBackdrop(): Modifier = background(Palette.Background)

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
