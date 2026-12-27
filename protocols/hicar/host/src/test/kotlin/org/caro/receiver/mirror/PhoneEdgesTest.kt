// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneEdgesTest {
    @Test
    fun widthRequiresThePreviousPortraitRatioAndARotatedStream() {
        assertEquals(600, PhoneEdges.centeredWidth(2400, 1200, .5f))
        assertEquals(2400, PhoneEdges.centeredWidth(2400, 1200, 0f))
        assertEquals(2400, PhoneEdges.centeredWidth(2400, 1200, .7f))
        assertEquals(1200, PhoneEdges.centeredWidth(1200, 2400, .5f))
    }

    @Test
    fun onlyStableSymmetricEdgesRestorePortraitAndWideContentRestoresImmediately() {
        val edges = PhoneEdges(.25f)
        fun check(range: IntRange) = edges.observe { x, _ -> x in range }
        repeat(4) {
            assertFalse(check(0..95))
            assertFalse(check(8..87))
            assertFalse(check(36..55))
            assertFalse(check(40..59))
            assertFalse(check(36..59))
            assertFalse(check(36..59))
            assertFalse(edges.observe { _, _ -> false })
        }
        assertFalse(check(36..59))
        assertFalse(check(36..59))
        assertTrue(check(36..59))
        assertTrue(edges.observe { _, _ -> false })
        assertFalse(check(0..95))
    }

    @Test
    fun returningFromBubbleKeepsPortraitUnlessWideContentHasReappeared() {
        val edges = PhoneEdges(.25f, wasPortrait = true)
        repeat(3) { assertTrue(edges.missingFrame()) }
        assertTrue(edges.observe { x, _ -> x in 36..59 })
        assertFalse(edges.observe { x, _ -> x in 10..85 })
    }

    @Test
    fun missingFrameInterruptsPortraitConfirmation() {
        val edges = PhoneEdges(.25f)
        fun portraitFrame() = edges.observe { x, _ -> x in 36..59 }
        repeat(2) { assertFalse(portraitFrame()) }
        assertFalse(edges.missingFrame())
        repeat(2) { assertFalse(portraitFrame()) }
        assertTrue(portraitFrame())
    }
}
