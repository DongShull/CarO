package io.github.dongshull.caro.ext.carplay

import io.github.dongshull.caro.projection.api.ProjectionSessionOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CarPlayBackendHelpersTest {

    @Test
    fun portraitScreenPreservesHeightWithoutLandscapeClamping() {
        val (w, h) = CarPlayBackendHelpers.negotiatedSize(
            ProjectionSessionOptions(widthPx = 1080, heightPx = 1920),
        )
        assertEquals(1072, w)
        assertEquals(1920, h)
    }

    @Test
    fun landscapeScreenClampsCleanlyTo16PxAlignment() {
        val (w, h) = CarPlayBackendHelpers.negotiatedSize(
            ProjectionSessionOptions(widthPx = 1920, heightPx = 1080),
        )
        assertEquals(1920, w)
        assertEquals(1072, h)
    }

    @Test
    fun errorLocalizationRemovesDiPlayBrandAndTranslatesCommonErrors() {
        val loc = CarPlayBackendHelpers.localizeError(
            "Could not establish WIFI_P2P hotspot: Allow precise Location for DiPlay in the head unit's app permissions",
        )
        assertFalse(loc.contains("DiPlay", ignoreCase = true))
        assertTrue(loc.contains("精确") || loc.contains("定位"))

        val fallback = CarPlayBackendHelpers.localizeError("DiPlay custom transport notice")
        assertFalse(fallback.contains("DiPlay"))
        assertTrue(fallback.contains("CarO"))
    }

    @Test
    fun wirelessRetryBackoffStopsAtMaxAttempts() {
        assertEquals(2_000L, CarPlayBackendHelpers.retryDelayMillis(0))
        assertEquals(4_000L, CarPlayBackendHelpers.retryDelayMillis(1))
        assertEquals(30_000L, CarPlayBackendHelpers.retryDelayMillis(4))
        assertNull(CarPlayBackendHelpers.retryDelayMillis(5))
        assertFalse(CarPlayBackendHelpers.isRecoverableFailure("Allow precise Location permission"))
        assertTrue(CarPlayBackendHelpers.isRecoverableFailure("connection reset by peer"))
    }
}
