package io.github.dongshull.caro.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticDecisionLogTest {

    @Test
    fun deduplicatorSuppressesRepeatedIdenticalSnapshotsAndEmitsOnChange() {
        val dedup = DiagnosticDeduplicator()
        assertTrue(dedup.shouldEmit("auth", "通过 4/6"))
        assertFalse(dedup.shouldEmit("auth", "通过 4/6"))
        assertTrue(dedup.shouldEmit("auth", "通过 6/6"))
        assertFalse(dedup.shouldEmit("auth", "通过 6/6"))
        assertTrue(dedup.shouldEmit("theme", "深色"))
        dedup.clear()
        assertTrue(dedup.shouldEmit("auth", "通过 6/6"))
    }

    @Test
    fun maskAddressHidesMiddleOctetsAndHandlesEmpty() {
        assertEquals("无", DiagnosticDecisionLog.maskAddress(null))
        assertEquals("无", DiagnosticDecisionLog.maskAddress("   "))
        val masked = DiagnosticDecisionLog.maskAddress("AA:BB:CC:DD:EE:FF")
        assertFalse("BB:CC:DD" in masked)
        assertTrue(masked.startsWith("AA:"))
        assertTrue(masked.endsWith(":FF"))
    }
}
