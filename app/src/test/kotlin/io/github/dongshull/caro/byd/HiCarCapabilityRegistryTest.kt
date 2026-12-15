package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class HiCarCapabilityRegistryTest {
    @Test
    fun registryMatchesExactOfficial36DataTypes() {
        val types = HiCarCapabilityRegistry.entries.value.map { it.type }
        val expected = listOf(
            2,
            500, 501, 502, 503, 504, 505, 506, 507, 508, 509, 510, 511,
            514, 515, 516, 517, 518, 519, 521, 522,
            523, 524, 525, 526, 527,
            528, 529, 530, 531, 532, 533, 535, 537, 555, 556,
        )
        assertEquals(36, types.size)
        assertEquals(expected, types)
        assertFalse(17 in types)
        assertFalse(512 in types)
        assertFalse(513 in types)
    }
}
