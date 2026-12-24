package org.caro.receiver.platform.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorOverlayPhysicsTest {

    private val bounds = MirrorOverlayPhysics.Bounds(left = 24, top = 48, right = 1896, bottom = 966)

    @Test
    fun initialPositionSnapsTopLeft() {
        assertEquals(24 to 48, MirrorOverlayPhysics.initialPosition(bounds))
    }

    @Test
    fun snapsToNearestEdgeWithoutFling() {
        val leftSnap = MirrorOverlayPhysics.computeSnapTarget(
            currentX = 300,
            currentY = 120,
            velocityXPxPerSec = 100f,
            velocityYPxPerSec = 0f,
            winW = 426,
            winH = 850,
            bounds = bounds,
        )
        assertEquals(MirrorOverlayPhysics.SnapEdge.LEFT, leftSnap.edge)
        assertEquals(24, leftSnap.x)
        assertFalse(leftSnap.isFling)

        val rightSnap = MirrorOverlayPhysics.computeSnapTarget(
            currentX = 1100,
            currentY = 120,
            velocityXPxPerSec = 0f,
            velocityYPxPerSec = 0f,
            winW = 426,
            winH = 850,
            bounds = bounds,
        )
        assertEquals(MirrorOverlayPhysics.SnapEdge.RIGHT, rightSnap.edge)
        assertEquals(1896 - 426, rightSnap.x)
    }

    @Test
    fun fastHorizontalFlingThrowsToOppositeEdgeAndClampsVertical() {
        val thrownRight = MirrorOverlayPhysics.computeSnapTarget(
            currentX = 200,
            currentY = 50,
            velocityXPxPerSec = 1800f,
            velocityYPxPerSec = 2000f,
            winW = 426,
            winH = 850,
            bounds = bounds,
        )
        assertTrue(thrownRight.isFling)
        assertEquals(MirrorOverlayPhysics.SnapEdge.RIGHT, thrownRight.edge)
        assertEquals(1896 - 426, thrownRight.x)
        // Clamped within vertical safe area (966 - 850 = 116).
        assertEquals(116, thrownRight.y)
    }
}
