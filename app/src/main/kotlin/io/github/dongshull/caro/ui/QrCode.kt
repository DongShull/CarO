package io.github.dongshull.caro.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import io.github.dongshull.caro.R

/** 二维码编码（ZXing，Apache-2.0）。纯逻辑，由 JVM 单元测试覆盖。 */
internal object QrCodes {
    /** 二维码标准最小静区：四周各留 4 个模块的空白。低于它扫码率会明显下降，不允许再收窄。 */
    const val QUIET_ZONE_MODULES = 4

    /**
     * 编成模块矩阵：一个模块一个点，四周留 [margin] 个模块的空白（扫码要有静区）。内容按 UTF-8 编码、不做 URL 编码，
     * 纠错等级 M（车机屏幕清楚，够用，码也不至于太密）。
     */
    fun encode(content: String, margin: Int = QUIET_ZONE_MODULES): BitMatrix {
        val hints = mapOf<EncodeHintType, Any>(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to margin,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        // 宽高给 0：按最小尺寸出，一个模块一个点，放大交给界面。
        return QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    }
}

/**
 * 显示二维码：白底黑块，不随深色模式反色（反色了很多手机扫不出来）。
 * 按可用尺寸等比铺满绘制（不再为凑整数像素留下过宽白边），静区由编码器固定为 4 个模块；
 * 编码失败时给出明确提示，不留空白方块。
 */
@Composable
internal fun QrCodeImage(content: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) { runCatching { QrCodes.encode(content) }.getOrNull() }
    val desc = stringResource(R.string.wireless_qr_description)
    if (matrix == null || matrix.width <= 0 || matrix.height <= 0) {
        Box(
            modifier = modifier
                .background(Palette.CardElevated)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.qr_encode_failed),
                style = UiType.footer(LocalCompact.current),
                color = Palette.Warn,
                textAlign = TextAlign.Center,
            )
        }
        return
    }
    val qrBg = Palette.QrBackground
    val qrFg = Palette.QrForeground
    Canvas(
        modifier = modifier
            .background(qrBg)
            .semantics { contentDescription = desc },
    ) {
        val cols = matrix.width
        val rows = matrix.height
        val cell = minOf(size.width / cols, size.height / rows)
        val left = (size.width - cell * cols) / 2f
        val top = (size.height - cell * rows) / 2f
        for (y in 0 until rows) {
            var x = 0
            while (x < cols) {
                if (matrix.get(x, y)) {
                    var run = 1
                    while (x + run < cols && matrix.get(x + run, y)) run++
                    drawRect(
                        color = qrFg,
                        topLeft = Offset(left + x * cell, top + y * cell),
                        size = Size(cell * run, cell),
                    )
                    x += run
                } else {
                    x++
                }
            }
        }
    }
}
