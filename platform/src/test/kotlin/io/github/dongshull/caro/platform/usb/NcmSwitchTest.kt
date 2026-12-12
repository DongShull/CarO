package io.github.dongshull.caro.platform.usb

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NcmSwitchTest {
    private val phone = UsbDeviceDescription(HuaweiPhone.VENDOR_HUAWEI, 1, 0, emptyList())
    private val ncm = phone.copy(productId = 2, interfaces = listOf(
        UsbInterfaceDescription(0, 0, 0, 2, 13, 0, emptyList()),
        UsbInterfaceDescription(1, 1, 1, 10, 0, 0, listOf(
            UsbEndpointDescription(0, 0x81, 2, 512),
            UsbEndpointDescription(1, 0x02, 2, 512),
        )),
    ))

    @Test
    fun stalePathCanBeReusedAfterDisappearanceOrDescriptorChange() {
        val initial = mapOf("phone" to phone, "stale" to ncm)
        val replacement = ncm.copy(productId = 3)
        for (observed in listOf(emptyMap(), mapOf("stale" to replacement))) {
            val tracker = NcmSwitch("phone", phone, initial, 200)
            assertNull(tracker.candidate(mapOf("stale" to ncm), 0))
            assertNull(tracker.candidate(observed, 200))
            val reused = mapOf("stale" to (observed["stale"] ?: ncm))
            tracker.candidate(reused, 400)
            assertEquals("stale", tracker.candidate(reused, 600))
        }
    }

    @Test
    fun waitsForOrdinaryPhoneToLeaveAndForOneStableCandidate() {
        val tracker = NcmSwitch("phone", phone, mapOf("phone" to phone, "stale" to ncm), 200)
        val ncmOnly = mapOf("stale" to ncm, "candidate" to ncm)
        assertNull(tracker.candidate(ncmOnly + ("phone" to phone), 0))
        assertNull(tracker.candidate(ncmOnly + ("other" to ncm), 200))
        assertNull(tracker.candidate(ncmOnly, 400))
        assertNull(tracker.candidate(ncmOnly, 599))
        assertEquals("candidate", tracker.candidate(ncmOnly, 600))
    }

    @Test
    fun detachAllowsIdenticalDescriptorsAtReusedPath() {
        val tracker = NcmSwitch("phone", phone, mapOf("stale" to ncm), 200)
        tracker.detached("stale", ncm)
        val reused = mapOf("stale" to ncm)
        assertNull(tracker.candidate(reused, 0))
        assertEquals("stale", tracker.candidate(reused, 200))
    }
}
