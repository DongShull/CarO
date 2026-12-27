// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.mirror.MirrorGlyph

private val Frame = Color(0xff0c1c26)

@Composable
internal fun MirrorGuide() {
    GroupRow(spacing = 12.dp) {
        WindowDiagram()
        Key(R.string.mirror_enter, R.string.mirror_guide_independent, Modifier.fillMaxWidth())
    }
}

@Composable
private fun WindowDiagram() {
    val actions = listOf(
        R.string.mirror_enter to R.string.mirror_enter,
        R.string.mirror_minimize to R.string.mirror_minimize,
        R.string.mirror_move to R.string.mirror_move,
        R.string.mirror_expand to R.string.mirror_guide_size,
        R.string.mirror_stop to R.string.mirror_stop,
    )
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            actions.forEach { (icon, label) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(label),
                        style = UiType.rowSummary(LocalCompact.current),
                        color = if (icon == R.string.mirror_enter) Palette.Accent else Palette.Text,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.width(1.dp).height(10.dp).background(Palette.Accent.copy(alpha = .55f)))
                }
            }
        }
        Column(Modifier.fillMaxWidth().background(Frame, RoundedCornerShape(14.dp))) {
            Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
                actions.forEach { (icon, _) ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Symbol(icon)
                    }
                }
            }
            Landscape()
            Box(Modifier.fillMaxWidth().height(12.dp)) {
                Symbol(R.string.mirror_resize, Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).size(12.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Key(R.string.mirror_exit, R.string.mirror_exit, Modifier.weight(1f))
            Key(R.string.mirror_restore, R.string.mirror_guide_restore, Modifier.weight(1.6f))
            Key(R.string.mirror_resize, R.string.mirror_guide_resize, Modifier.weight(1.6f))
        }
    }
}

@Composable
private fun Symbol(icon: Int, modifier: Modifier = Modifier) {
    val glyph = remember { MirrorGlyph() }
    Canvas(modifier.size(20.dp)) {
        drawIntoCanvas { glyph.draw(it.nativeCanvas, icon, center.x, center.y, size.minDimension / 24f) }
    }
}

// 用简化的远山标出手机画面，窗口外框仍保持实物颜色。
@Composable
private fun Landscape() {
    Canvas(Modifier.fillMaxWidth().padding(horizontal = 4.dp).height(54.dp).clip(RoundedCornerShape(9.dp))) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(listOf(Color(0xff76b5fa), Color(0xffd1efff))))
        drawCircle(Color(0xfffff5d4), h * .23f, Offset(w * .72f, h * .42f))
        drawPath(Path().apply {
            moveTo(0f, h * .35f)
            cubicTo(w * .22f, -h * .18f, w * .32f, h * 1.2f, w * .6f, h * .52f)
            cubicTo(w * .78f, h * .04f, w * .83f, h * .96f, w, h * .33f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }, Color(0xff508bd0))
        drawPath(Path().apply {
            moveTo(0f, h * .73f)
            cubicTo(w * .24f, h * .03f, w * .37f, h * 1.28f, w * .65f, h * .74f)
            cubicTo(w * .8f, h * .47f, w * .83f, h * .88f, w, h * .42f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }, Color(0xff2057a2))
    }
}

@Composable
private fun Key(icon: Int, label: Int, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val bubble = icon == R.string.mirror_restore
        val shape = if (bubble) CircleShape else RoundedCornerShape(7.dp)
        Box(
            Modifier.size(22.dp).background(if (bubble) Color(0xff2456b4) else Frame, shape),
            contentAlignment = Alignment.Center,
        ) { Symbol(icon) }
        Text(stringResource(label), style = UiType.rowDesc(LocalCompact.current), color = Palette.Text2)
    }
}
