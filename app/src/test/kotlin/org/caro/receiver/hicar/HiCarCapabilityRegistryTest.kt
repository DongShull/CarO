package org.caro.receiver.hicar

import org.caro.receiver.ui.isIntegratedHiCarEntry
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
            528, 529, 530, 531, 532, 533, 535, 536, 537, 542, 545, 546, 550, 555, 556, 561,
        )
        assertEquals(42, types.size)
        assertEquals(expected, types)
        assertFalse(17 in types)
        assertFalse(512 in types)
        assertFalse(513 in types)
    }

    @Test
    fun integratedClassificationPartitionsAllEntriesCleanly() {
        HiCarCapabilityRegistry.resetForTest()
        val entries = HiCarCapabilityRegistry.entries.value
        val integrated = entries.filter(::isIntegratedHiCarEntry)
        val unsupported = entries.filterNot(::isIntegratedHiCarEntry)
        assertEquals(33, integrated.size)
        assertTrue(integrated.any { it.type == 523 })
        assertTrue(HiCarCapabilityRegistry.isPlugged(523))
        assertTrue(integrated.any { it.type == 542 })
        assertTrue(integrated.any { it.type == 545 })
        assertTrue(integrated.any { it.type == 508 })
        assertTrue(integrated.any { it.type == 509 })
        assertTrue(integrated.any { it.type == 511 })
        assertTrue(integrated.any { it.type == 521 })
        assertTrue(integrated.any { it.type == 522 })
        assertTrue(integrated.any { it.type == 528 })
        assertTrue(integrated.any { it.type == 529 })
        assertTrue(integrated.any { it.type == 532 })
        assertTrue(integrated.any { it.type == 533 })
        assertTrue(integrated.any { it.type == 546 })
        assertTrue(integrated.any { it.type == 555 })
        assertTrue(integrated.any { it.type == 556 })
        assertEquals(9, unsupported.size)
        assertEquals(42, integrated.size + unsupported.size)
        assertEquals(HiCarCapabilityRegistry.Availability.PHONE_NOT_OPENED, entries.first { it.type == 516 }.state)
        assertEquals(HiCarCapabilityRegistry.Availability.PHONE_NOT_OPENED, entries.first { it.type == 517 }.state)
        assertEquals(HiCarCapabilityRegistry.Availability.PHONE_NOT_OPENED, entries.first { it.type == 536 }.state)
        assertEquals(HiCarCapabilityRegistry.Availability.RESERVED, entries.first { it.type == 561 }.state)
        assertTrue(HiCarCapabilityRegistry.isPlugged(550))
        assertTrue(integrated.any { it.type == 550 })
        assertFalse(HiCarCapabilityRegistry.isPlugged(509))
        assertFalse(HiCarCapabilityRegistry.isPlugged(511))
        assertFalse(HiCarCapabilityRegistry.isPlugged(555))
        assertFalse(HiCarCapabilityRegistry.isPlugged(556))
        assertTrue(integrated.any { it.type == 506 })
        assertTrue(integrated.any { it.type == 501 })
        assertTrue(integrated.any { it.type == 502 })
        assertTrue(integrated.any { it.type == 2 })
        assertTrue(unsupported.any { it.type == 500 })
        assertTrue(unsupported.any { it.type == 510 })
        for (reservedType in 524..527) {
            val entry = entries.first { it.type == reservedType }
            assertEquals(HiCarCapabilityRegistry.Availability.RESERVED, entry.state)
            assertTrue("华为官方预留、无定义" in entry.whatIsIt)
        }
    }

    @Test
    fun markWrittenFor528And529KeepsWaitingUntilPhoneReplies() {
        HiCarCapabilityRegistry.resetForTest()
        for (type in listOf(528, 529)) {
            HiCarCapabilityRegistry.update(
                type,
                HiCarCapabilityRegistry.Availability.WAITING,
                "queued",
                stepSend = "等待写入 {}",
            )
            HiCarCapabilityRegistry.markWritten(type)
            val entry = HiCarCapabilityRegistry.entries.value.first { it.type == type }
            assertEquals(HiCarCapabilityRegistry.Availability.WAITING, entry.state)
            assertTrue(entry.stepSend.startsWith("已写入本地传输层"))
        }
    }

    @Test
    fun markWrittenOnlyPromotes501And503AndIgnoresBlockedOrUnpluggedEntries() {
        // 回归 [P1-13]：501/503 只有真正写入本地传输层后才从等待变为可用；514 等仍需等手机响应。
        HiCarCapabilityRegistry.resetForTest()
        for (type in listOf(501, 503)) {
            HiCarCapabilityRegistry.update(
                type,
                HiCarCapabilityRegistry.Availability.WAITING,
                "queued",
                stepSend = "等待写入 {}",
            )
            HiCarCapabilityRegistry.markWritten(type)
            val entry = HiCarCapabilityRegistry.entries.value.first { it.type == type }
            assertEquals(HiCarCapabilityRegistry.Availability.AVAILABLE, entry.state)
            assertTrue(entry.stepSend.startsWith("已写入本地传输层"))
        }
        for (type in listOf(514, 528, 529)) {
            HiCarCapabilityRegistry.update(
                type,
                HiCarCapabilityRegistry.Availability.WAITING,
                "queued",
                stepSend = "等待写入 {}",
            )
            HiCarCapabilityRegistry.markWritten(type)
            val entry = HiCarCapabilityRegistry.entries.value.first { it.type == type }
            assertEquals(HiCarCapabilityRegistry.Availability.WAITING, entry.state)
            assertTrue(entry.stepSend.startsWith("已写入本地传输层"))
        }
        // 已阻断（没有「等待写入」前缀）的条目不能被误标为已写入。
        HiCarCapabilityRegistry.update(
            501,
            HiCarCapabilityRegistry.Availability.WAITING,
            "blocked",
            stepSend = "已阻断（未接通或未生成报文，未发送）",
        )
        HiCarCapabilityRegistry.markWritten(501)
        val blocked = HiCarCapabilityRegistry.entries.value.first { it.type == 501 }
        assertEquals("已阻断（未接通或未生成报文，未发送）", blocked.stepSend)
        assertEquals(HiCarCapabilityRegistry.Availability.WAITING, blocked.state)
    }
}
