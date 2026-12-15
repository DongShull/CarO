package io.github.dongshull.caro.byd

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HiCarCapabilityRegistryTest {
    @BeforeTest
    fun reset() {
        HiCarCapabilityRegistry.resetForTest()
    }

    @Test
    fun containsOfficialTypesAndUpdatesDynamicallyFrom514And506() {
        val initial = HiCarCapabilityRegistry.entries.value
        val types = initial.map { it.type }.toSet()
        for (expected in listOf(2, 17, 500, 501, 502, 503, 504, 505, 506, 507, 508, 509, 510, 511, 512, 513, 514, 515, 516, 517, 518, 519, 521, 522, 523, 528, 529, 530, 531, 532, 533, 535, 537, 555, 556)) {
            assertTrue(expected in types, "missing official HiCar DATA TYPE $expected")
        }
        for (entry in initial) {
            assertTrue(entry.whatIsIt.isNotBlank(), "blank whatIsIt for ${entry.type}")
            assertTrue(entry.valueMeaning.isNotBlank(), "blank valueMeaning for ${entry.type}")
            assertTrue(entry.translationRule.isNotBlank(), "blank translationRule for ${entry.type}")
            assertTrue(entry.missingSignal.isNotBlank(), "blank missingSignal for ${entry.type}")
            assertTrue(entry.impact.isNotBlank(), "blank impact for ${entry.type}")
        }

        // 514 响应动态驱动 515/516/517 状态
        HiCarCapabilityRegistry.applyMetaDataAbilities(
            mapOf("MEDIA" to false, "CALL" to true, "NAVIGATION" to false, "WEATHER" to true),
            """{"ResponseAAData":{"MEDIA":false,"CALL":true}}""",
        )
        val byType = HiCarCapabilityRegistry.entries.value.associateBy { it.type }
        assertEquals(HiCarCapabilityRegistry.Availability.AVAILABLE, byType.getValue(514).state)
        assertEquals(HiCarCapabilityRegistry.Availability.PHONE_NOT_OPENED, byType.getValue(515).state)
        assertEquals(HiCarCapabilityRegistry.Availability.WAITING, byType.getValue(516).state)
        assertEquals(HiCarCapabilityRegistry.Availability.PHONE_NOT_OPENED, byType.getValue(517).state)
        assertEquals(HiCarCapabilityRegistry.Availability.WAITING, byType.getValue(530).state)

        // 车机提供 506 档位后自动切换为 AVAILABLE
        HiCarCapabilityRegistry.update(
            506,
            HiCarCapabilityRegistry.Availability.AVAILABLE,
            "raw=4(D档)->drivingMode=0->ACK 100000",
            stepRaw = "raw=4(D档)",
            stepTranslated = "drivingMode=0(行车)",
            stepSend = "已发送 {\"drivingMode\":0}",
            stepAck = "ACK errorCode=100000",
        )
        val entry506 = HiCarCapabilityRegistry.entries.value.first { it.type == 506 }
        assertEquals(HiCarCapabilityRegistry.Availability.AVAILABLE, entry506.state)
        assertEquals("raw=4(D档)", entry506.stepRaw)
        assertEquals("drivingMode=0(行车)", entry506.stepTranslated)
        assertTrue(HiCarCapabilityRegistry.isPlugged(506))

        // 拔出 506 插头开关后阻断传给手机，并触发回调；一键全部插通恢复
        val events = mutableListOf<Pair<Int, Boolean>>()
        val listener: (Int, Boolean) -> Unit = { t, p -> events += t to p }
        HiCarCapabilityRegistry.addPlugListener(listener)
        HiCarCapabilityRegistry.setPlugged(506, false)
        assertEquals(false, HiCarCapabilityRegistry.isPlugged(506))
        val unplugged506 = HiCarCapabilityRegistry.entries.value.first { it.type == 506 }
        assertEquals(false, unplugged506.plugged)
        assertTrue("已阻断" in unplugged506.stepSend)
        HiCarCapabilityRegistry.plugAll()
        assertTrue(HiCarCapabilityRegistry.isPlugged(506))
        assertEquals(listOf(506 to false, 506 to true), events)
        HiCarCapabilityRegistry.removePlugListener(listener)
    }
}
