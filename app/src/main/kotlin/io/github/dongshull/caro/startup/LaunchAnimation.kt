package io.github.dongshull.caro.startup

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.dongshull.caro.R
import io.github.dongshull.caro.ui.RootLogoGreen
import io.github.dongshull.caro.ui.caroLogoResource

/** 首页一直参与布局，顶层标记沿实测的顶栏 Logo 矩形落位。 */
@Composable
internal fun LaunchTransition(
    animate: Boolean,
    content: @Composable (markModifier: Modifier, launching: Boolean) -> Unit,
) {
    val timeline = remember { Animatable(0f) }
    var launching by remember { mutableStateOf(animate) }
    var target by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(launching) {
        if (launching) {
            timeline.animateTo(DURATION_MS.toFloat(), tween(DURATION_MS, easing = LinearEasing))
            launching = false
        }
    }

    Box(
        Modifier.fillMaxSize().then(
            if (launching) Modifier.background(colorResource(R.color.caro_launch_background)) else Modifier,
        ),
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = if (launching) progress(timeline.value, 1000f, 1490f) else 1f
        }) {
            val markModifier = if (launching) {
                Modifier.onGloballyPositioned { coordinates ->
                    target = Rect(coordinates.positionInRoot(), coordinates.size.toSize())
                }.graphicsLayer { alpha = 0f }
            } else Modifier
            content(markModifier, launching)
        }
        if (launching) {
            LaunchMark(time = { timeline.value }, target = { target })
        }
    }
}

@Composable
private fun LaunchMark(time: () -> Float, target: () -> Rect?) {
    val rooted by RootLogoStatus.detected.collectAsState()
    val initialMark = painterResource(R.drawable.caro_launch_symbol)
    val settledMark = painterResource(caroLogoResource())
    var origin by remember { mutableStateOf(Offset.Zero) }

    Canvas(
        Modifier.fillMaxSize()
            .onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            },
    ) {
        val elapsed = time()
        val start = Rect(center - Offset(70.dp.toPx(), 80.dp.toPx()), Size(140.dp.toPx(), 160.dp.toPx()))
        val destination = target()
        val drift = progress(elapsed, 990f, 1450f)
        val bounds = if (destination == null) start else lerp(start, destination.translate(-origin), drift)
        val settled = progress(elapsed, 820f, 1020f)
        val trace = 1f - progress(elapsed, 0f, 280f) * 0.82f
        val baseAlpha = trace * (1f - settled)
        val overlayAlpha = if (destination == null) 1f - progress(elapsed, 1200f, 1550f) else 1f

        fun fitted(intrinsic: Size): Rect {
            val factor = ContentScale.Fit.computeScaleFactor(intrinsic, bounds.size)
            val fitted = Size(intrinsic.width * factor.scaleX, intrinsic.height * factor.scaleY)
            return Rect(bounds.center - Offset(fitted.width / 2, fitted.height / 2), fitted)
        }

        if (baseAlpha > 0f) {
            val rect = fitted(initialMark.intrinsicSize)
            translate(rect.left, rect.top) {
                with(initialMark) { draw(rect.size, alpha = baseAlpha * overlayAlpha) }
            }
        }
        if (elapsed > 0f && settled < 1f) {
            val rect = fitted(settledMark.intrinsicSize)
            val scale = rect.height / 280f
            val pivot = rect.topLeft + Offset(141f * scale, 140f * scale)
            val alpha = (1f - settled) * overlayAlpha
            val blue = Color(0xFF4D6BFE)
            val middleColor = if (rooted == true) RootLogoGreen else Color(0xFF2E54D4)
            val outer = progress(elapsed, 25f, 725f)
            val middle = progress(elapsed, 145f, 810f)
            val dot = progress(elapsed, 560f, 850f)

            fun arc(radius: Float, startAngle: Float, sweep: Float, width: Float, fraction: Float, color: Color) {
                if (fraction <= 0f) return
                val pixels = radius * scale
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweep * fraction,
                    useCenter = false,
                    topLeft = pivot - Offset(pixels, pixels),
                    size = Size(pixels * 2, pixels * 2),
                    alpha = alpha,
                    style = Stroke(width * scale, cap = StrokeCap.Round),
                )
            }
            arc(116f + (1f - outer) * 12f, -50f + (1f - outer) * 120f, -260f, 36f, outer, blue)
            arc(64f - (1f - middle) * 12f, -48f - (1f - middle) * 120f, -264f, 26f, middle, middleColor)
            if (dot > 0f) drawCircle(blue, radius = 22f * scale * dot, center = pivot, alpha = alpha)
        }
        if (settled > 0f) {
            val rect = fitted(settledMark.intrinsicSize)
            translate(rect.left, rect.top) {
                with(settledMark) { draw(rect.size, alpha = settled * overlayAlpha) }
            }
        }
    }
}

private fun progress(time: Float, start: Float, end: Float): Float =
    FastOutSlowInEasing.transform(((time - start) / (end - start)).coerceIn(0f, 1f))

private const val DURATION_MS = 1_600
