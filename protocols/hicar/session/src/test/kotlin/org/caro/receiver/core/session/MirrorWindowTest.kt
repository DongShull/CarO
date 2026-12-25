package org.caro.receiver.core.session

import org.caro.receiver.projection.api.MirrorSize

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorWindowTest {
    private val screen = MirrorSize(1920, 1080)
    private val bounds = MirrorSize(810, 810)
    private val phone = MirrorSize(1200, 2400)
    private val request = MirrorMessage.parse("""{"stateCode":6,"stateData":""}""")

    @Test fun sizeReplyPreservesOriginalResolutionAndStringifiesData() {
        val window = MirrorWindow(screen, bounds, phone)
        assertNull(request.data)
        assertEquals(
            """{"stateCode":6,"stateData":"{\"width\":405,\"height\":810,\"resolutionWidth\":1200,\"resolutionHeight\":2400}"}""",
            window.receive(request),
        )
        assertEquals(MirrorSize(405, 810), window.display)
    }

    @Test fun observedSequenceWaitsForRealDimensionsAndDisablesFullscreen() {
        val window = MirrorWindow(screen, bounds, null)
        assertNull(window.receive(request))
        repeat(3) { assertNull(window.receive(MirrorMessage.parse("""{"stateCode":4,"stateData":""}"""))) }
        assertFalse(window.allowEnter)
        assertTrue(window.waiting)
        assertEquals(MirrorSize(810, 456), window.display)
        val response = MirrorMessage.parse(requireNotNull(window.supplyResolution(phone)))
        assertEquals(6, response.code)
        assertEquals(phone, MirrorSize.read(response.data, "resolutionWidth", "resolutionHeight"))
        assertFalse(window.waiting)
        assertNull(window.supplyResolution(phone))
    }

    @Test fun orientationAndExitUseRequestedSizeWithoutChangingPhoneResolution() {
        val window = MirrorWindow(screen, bounds, phone)
        fun exchange(code: Int, size: MirrorSize): MirrorMessage {
            val result = window.receive(MirrorMessage.parse(MirrorMessage.reply(code, size)))
            return MirrorMessage.parse(requireNotNull(result))
        }
        val resized = exchange(1, MirrorSize(2400, 1200))
        assertEquals(MirrorSize(810, 405), MirrorSize.read(resized.data))
        assertNull(resized.data?.get("resolutionWidth"))
        window.receive(MirrorMessage(2, null))
        assertEquals(screen, window.display)
        exchange(3, MirrorSize(320, 640))
        assertEquals(MirrorSize(320, 640), window.display)
        assertEquals(phone, window.resolution)
        assertNull(window.receive(MirrorMessage.parse("""{"stateCode":1,"stateData":"{\"width\":-5,\"height\":10}"}""")))
        assertEquals(MirrorSize(320, 640), window.display)
    }

    @Test fun secureAndPermissionNotificationsAreOneWay() {
        val window = MirrorWindow(screen, bounds, phone)
        for (code in listOf(4, 8, 7, 10)) assertNull(window.receive(MirrorMessage(code, null)))
        assertFalse(window.allowEnter)
        assertFalse(window.allowExit)
        for (code in listOf(5, 9)) assertNull(window.receive(MirrorMessage(code, null)))
        assertTrue(window.allowEnter && window.allowExit)
        for (show in listOf(true, false)) {
            assertNull(window.receive(MirrorMessage.parse("""{"stateCode":11,"stateData":"{\"show\":$show}"}""")))
            assertEquals(show, window.secure)
        }
        assertEquals("""{"stateCode":10,"stateData":""}""", MirrorMessage.reply(10))
    }
}
