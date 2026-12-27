// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MirrorToolbarLayoutTest {
    @Test
    fun allFourControlsAndDragHandleFitEvenAtMinimumWidth() {
        for (width in 156..640) {
            val layout = MirrorToolbarLayout.fit(width, 40, 8)
            val key = layout.keyWidth
            val gap = width - 2 * layout.inset - 4 * key
            assertTrue(key >= 31 && gap >= key)
            val start = layout.inset + layout.dragIndex * key
            val dots = start + gap / 2 + layout.dotsOffset
            assertTrue(dots >= start + key / 2 && dots <= start + gap - key / 2)
            assertEquals(width / 2, dots)
        }
    }

    @Test
    fun portraitWindowSpacesAllFiveTargetsEvenlyAcrossDensities() {
        for (key in listOf(40, 50, 60, 80, 110)) {
            val inset = key / 5
            val wide = 2 * (inset + 5 * key)
            for (width in 4 * key until wide) {
                val layout = MirrorToolbarLayout.fit(width, key, inset)
                val drag = width - layout.inset * 2 - layout.keyWidth * 4
                assertEquals(2, layout.dragIndex)
                assertEquals(0, layout.dotsOffset)
                assertTrue(drag in layout.keyWidth..layout.keyWidth + 1)
                assertTrue(layout.keyWidth >= minOf(width / 5, key))
            }
            for (width in listOf(wide, wide + 1, wide * 3)) {
                val layout = MirrorToolbarLayout.fit(width, key, inset)
                assertEquals(key, layout.keyWidth)
                assertEquals(inset, layout.inset)
                assertEquals(4, layout.dragIndex)
                assertEquals(-2 * key, layout.dotsOffset)
            }
        }
    }
}
