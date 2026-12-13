package io.github.dongshull.caro.startup

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.dongshull.caro.ui.RootLogoGreen

/** 双弧转向并汇成品牌标记，动画完成后由宿主直接显示首页。 */
@Composable
internal fun LaunchAnimation(onFinished: () -> Unit) {
    val rooted by RootLogoStatus.detected.collectAsState()
    val timeline = remember { Animatable(0f) }
    val onComplete = rememberUpdatedState(onFinished)
    LaunchedEffect(Unit) {
        timeline.animateTo(DURATION_MS.toFloat(), tween(DURATION_MS, easing = LinearEasing))
        onComplete.value()
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(160.dp)) {
            val time = timeline.value
            val outer = progress(time, start = 45f, end = 910f)
            val middle = progress(time, start = 200f, end = 1050f)
            val dot = progress(time, start = 720f, end = 1160f)
            val scale = size.minDimension / 298f
            val blue = Color(0xFF4D6BFE)
            val middleColor = if (rooted == true) RootLogoGreen else Color(0xFF2E54D4)

            val outerRadius = (116f + (1f - outer) * 12f) * scale
            if (outer > 0f) {
                drawArc(
                    color = blue,
                    startAngle = -50f + (1f - outer) * 120f,
                    sweepAngle = -260f * outer,
                    useCenter = false,
                    topLeft = center - Offset(outerRadius, outerRadius),
                    size = Size(outerRadius * 2, outerRadius * 2),
                    style = Stroke(36f * scale, cap = StrokeCap.Round),
                )
            }

            val middleRadius = (64f - (1f - middle) * 12f) * scale
            if (middle > 0f) {
                drawArc(
                    color = middleColor,
                    startAngle = -48f - (1f - middle) * 120f,
                    sweepAngle = -264f * middle,
                    useCenter = false,
                    topLeft = center - Offset(middleRadius, middleRadius),
                    size = Size(middleRadius * 2, middleRadius * 2),
                    style = Stroke(26f * scale, cap = StrokeCap.Round),
                )
            }
            if (dot > 0f) drawCircle(blue, radius = 22f * scale * dot)
        }
    }
}

private fun progress(time: Float, start: Float, end: Float): Float =
    FastOutSlowInEasing.transform(((time - start) / (end - start)).coerceIn(0f, 1f))

private const val DURATION_MS = 1_600
