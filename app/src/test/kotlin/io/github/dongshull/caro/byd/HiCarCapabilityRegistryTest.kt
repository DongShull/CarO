package io.github.dongshull.caro.byd

import io.github.dongshull.caro.ui.isIntegratedHiCarEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HiCarCapabilityRegistryTest {
    @Test
    fun registryIncludesMirrorAlongsideOriginalTypes() {
        val types = HiCarCapabilityRegistry.entries.value.map { it.type }
        val expected = listOf(
            2,
            500, 501, 502, 503, 504, 505, 506, 507, 508, 509, 510, 511,
            514, 515, 516, 517, 518, 519, 521, 522,
            523, 524, 525, 526, 527,
            528, 529, 530, 531, 532, 533, 535, 537, 546, 555, 556,
        )
        assertEquals(37, types.size)
        assertEquals(expected, types)
        assertFalse(17 in types)
        assertFalse(512 in types)
        assertFalse(513 in types)
    }

    @Test
    fun integratedClassificationPartitionsAllEntriesCleanly() {
        val entries = HiCarCapabilityRegistry.entries.value
        val integrated = entries.filter(::isIntegratedHiCarEntry)
        val unsupported = entries.filterNot(::isIntegratedHiCarEntry)
        assertEquals(19, integrated.size)
        assertTrue(integrated.any { it.type == 546 })
        assertEquals(18, unsupported.size)
        assertEquals(37, integrated.size + unsupported.size)
        assertTrue(integrated.any { it.type == 506 })
        assertTrue(integrated.any { it.type == 501 })
        assertTrue(integrated.any { it.type == 502 })
        assertTrue(integrated.any { it.type == 2 })
        assertTrue(unsupported.any { it.type == 500 })
        assertTrue(unsupported.any { it.type == 510 })
    }
}
