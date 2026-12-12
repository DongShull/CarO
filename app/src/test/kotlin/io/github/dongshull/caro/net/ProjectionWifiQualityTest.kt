package io.github.dongshull.caro.net

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectionWifiQualityTest {
    @Test
    fun weakSignalNeedsEverySampleBelowThreshold() {
        assertTrue(ProjectionWifiQuality.isWeakSignal(listOf(-82, -90)))
        assertFalse(ProjectionWifiQuality.isWeakSignal(listOf(-82, -70)))
        assertFalse(ProjectionWifiQuality.isWeakSignal(emptyList()))
    }
}
