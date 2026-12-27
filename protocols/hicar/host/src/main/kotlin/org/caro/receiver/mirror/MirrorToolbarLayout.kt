// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

/** 窄窗均分五个热区。宽窗把四键留在左侧，三点对齐窗口中心。 */
internal class MirrorToolbarLayout private constructor(val keyWidth: Int, val inset: Int, val dragIndex: Int) {
    // 拖动区每向右多排一个按钮，其中心就向右偏一格。三点始终对齐窗口中心。
    val dotsOffset = (2 - dragIndex) * keyWidth

    companion object {
        fun fit(width: Int, preferredKey: Int, maxInset: Int): MirrorToolbarLayout {
            // 窗口中心和第四键右缘之间至少留一格，避免拖动时误触停止。
            if (width / 2 >= maxInset + 5 * preferredKey) {
                return MirrorToolbarLayout(preferredKey, maxInset, dragIndex = 4)
            }
            // 先保证触摸宽度，再把除不尽的像素分到两端，避免中间一格偏宽。
            val margin = ((width - 5 * preferredKey) / 2).coerceIn(0, maxInset)
            val key = (width - 2 * margin) / 5
            return MirrorToolbarLayout(key, (width - 5 * key) / 2, dragIndex = 2)
        }
    }
}
