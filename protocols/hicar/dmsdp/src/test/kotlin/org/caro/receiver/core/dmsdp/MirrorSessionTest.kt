// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.core.dmsdp

import org.caro.receiver.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MirrorSessionTest {
    private val phone = Phone()
    private val config = MirrorConfig(1600, 900, 600, 1200)
    private val initial = config.initialState

    private fun session(mirror: MirrorConfig? = config, trace: (String) -> Unit = {}) = encryptedSession(
        DmsdpConfig(
            Synthetic.host(), Synthetic.SELF_ID, Synthetic.MAC, Synthetic.LOCAL_IP, Synthetic.PHONE_IP,
            mirror = mirror, traceHiCar = trace,
        ),
    ).first

    private fun DmsdpSession.receive(json: String, module: Long = 1L) =
        feed(DmsdpChannel.CONTROL, phone.encryptedRecord(module, 546, json.toByteArray()))

    private fun DmsdpSession.code(value: Int) = receive("""{"stateCode":$value}""")

    private fun List<DmsdpOutput>.records() = sends(DmsdpChannel.CONTROL).map {
        DeviceRecords.parseAll(phone.openControlFrame(it)).single().also { r -> assertEquals(1L, r.module) }
    }

    private fun List<DmsdpOutput>.state() = assertIs<DmsdpEvent.MirrorChanged>(events().single()).state

    private fun List<DmsdpOutput>.assertReply(code: Int, data: String = "", index: Int? = null) {
        val records = records()
        val r = if (index == null) records.single() else records[index]
        assertEquals(546, r.type)
        val message = JsonCodec.parseObject(String(r.data), "镜像")
        assertEquals(JsonPrimitive(code), message["stateCode"])
        assertEquals(JsonPrimitive(data), message["stateData"])
    }

    @Test
    fun disabledAndUnrelatedMessagesRemainUnhandled() {
        val traces = mutableListOf<String>()
        val off = session(null) { traces += it }
        off.receive("""{"stateCode":6,"details":"private-window-content"}""")
        assertTrue(traces.none { "private-window-content" in it })
        assertIs<DmsdpEvent.UnhandledDeviceData>(off.code(6).single())
        for (command in MirrorCommand.entries) assertTrue(off.sendMirror(command).isEmpty())
        val on = session()
        val other = on.receive("""{"stateCode":6,"details":"private"}""", 2)
        assertIs<DmsdpEvent.UnhandledDeviceData>(other.single())
        assertTrue("private" !in other.toString())
        on.close()
        for (command in MirrorCommand.entries) assertTrue(on.sendMirror(command).isEmpty())
    }

    @Test
    fun sizeAndFirstFrameMayArriveInEitherOrder() {
        val session = session()
        assertTrue(session.sendMirror(MirrorCommand.FIRST_FRAME).isEmpty())
        assertTrue(session.sendMirror(MirrorCommand.ENTER).isEmpty())
        val opened = session.receive("""{"stateCode":"6"}""")
        assertEquals(MirrorState(false, false, false, 450, 900), opened.state())
        assertEquals(2, opened.records().size)
        opened.assertReply(6, """{"width":450,"height":900,"resolutionWidth":600,"resolutionHeight":1200}""", index = 0)
        opened.assertReply(10, index = 1)
        assertTrue(session.sendMirror(MirrorCommand.FIRST_FRAME).isEmpty())
        val duplicate = session.code(6)
        assertTrue(duplicate.events().isEmpty())
        assertEquals(1, duplicate.records().size)

        val other = session()
        other.code(6)
        other.sendMirror(MirrorCommand.FIRST_FRAME).assertReply(10)
    }

    @Test
    fun rotationDoesNotEnterAndExitWaitsForThePeer() {
        val session = session()
        session.code(6)
        assertTrue(session.sendMirror(MirrorCommand.ENTER).isEmpty())
        assertEquals(initial.copy(canSwitch = true), session.code(5).state())
        assertEquals(initial, session.code(4).state())
        session.code(5)
        val rotate = session.receive("""{"stateCode":1,"stateData":"{\"width\":1200,\"height\":600}"}""")
        rotate.assertReply(1, """{"width":1600,"height":800}""")
        assertEquals(MirrorState(false, true, false, 1600, 800), rotate.state())
        assertTrue(session.code(7).isEmpty())
        val enter = session.sendMirror(MirrorCommand.ENTER)
        val full = MirrorState(true, true, false, 2000, 1124)
        assertEquals(full, enter.state())
        enter.assertReply(2, """{"width":2000,"height":1124}""")
        assertTrue(session.sendMirror(MirrorCommand.ENTER).isEmpty())
        assertTrue(session.code(7).isEmpty())
        val request = session.sendMirror(MirrorCommand.EXIT)
        request.assertReply(3)
        assertTrue(request.events().isEmpty())
        assertEquals(full.copy(canSwitch = false), session.code(8).state())
        assertTrue(session.sendMirror(MirrorCommand.EXIT).isEmpty())
        assertEquals(full, session.code(9).state())
        session.sendMirror(MirrorCommand.EXIT).assertReply(3)
        assertTrue(session.receive("""{"stateCode":3,"stateData":{"width":-9,"height":600}}""").isEmpty())
        session.sendMirror(MirrorCommand.EXIT).assertReply(3)
        val confirmed = session.receive("""{"stateCode":3,"stateData":{"width":600,"height":1200}}""")
        confirmed.assertReply(3, """{"width":450,"height":900}""")
        assertEquals(initial.copy(canSwitch = true), confirmed.state())
        assertTrue(session.sendMirror(MirrorCommand.EXIT).isEmpty())
    }

    @Test
    fun phoneCanRequestFullSizeAndRepeatItWithoutOverridingRestrictions() {
        val session = session()
        session.code(5)
        assertTrue(session.sendMirror(MirrorCommand.ENTER).isEmpty())
        assertTrue(session.code(6).state().canSwitch)
        val full = session.code(2)
        full.assertReply(2, """{"width":2000,"height":1124}""")
        assertTrue(full.state().independent)
        session.code(8)
        assertTrue(session.code(2).events().isEmpty())
        assertTrue(session.code(5).isEmpty())
        assertTrue(session.code(6).events().isEmpty())
        assertTrue(session.sendMirror(MirrorCommand.EXIT).isEmpty())
        val changed = session.receive("""{"stateCode":1,"stateData":{"width":600,"height":1200}}""")
        assertTrue(changed.events().isEmpty())
        changed.assertReply(1, """{"width":2000,"height":1124}""")
    }

    @Test
    fun privacyFailsClosedAndSurvivesWindowChanges() {
        val session = session()
        val clear = """{"stateCode":"11","stateData":"{\"show\":false}"}"""
        assertTrue(session.receive("""{"stateCode":11,"stateData":{"show":true}}""").state().secure)
        session.code(5)
        assertEquals(initial.copy(secure = true), session.code(6).state())
        assertTrue(session.sendMirror(MirrorCommand.ENTER).isEmpty())
        assertTrue(session.code(2).state().secure)
        assertTrue(session.sendMirror(MirrorCommand.EXIT).isEmpty())
        for (invalid in listOf(
            """{"stateCode":11}""", """{"stateCode":11,"stateData":{"show":"false"}}""",
            """{"stateCode":11,"stateData":"broken"}""", """{"stateCode":11,"stateData":{"show":0}}""",
            """{"stateCode":""",
        )) {
            assertTrue(session.receive(clear).state().canSwitch)
            assertTrue(session.receive(invalid).state().secure)
        }
        assertTrue(session.receive(clear).state().canSwitch)
    }

    @Test
    fun restoreSizeUsesTheLastRotatedWindowOnceAndWaitsForFreshConfirmation() {
        val session = session()
        session.code(6)
        session.code(5)
        assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
        val rotated = session.receive("""{"stateCode":1,"stateData":{"width":1200,"height":600}}""").state()
        assertTrue(session.sendMirror(MirrorCommand.ENTER).state().independent)
        assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
        session.sendMirror(MirrorCommand.EXIT).assertReply(3)
        // 之前的窗口通知可能晚到，补尺寸之前的 7 不能确认还原。
        assertTrue(session.code(7).isEmpty())
        val retry = session.sendMirror(MirrorCommand.RESTORE_SIZE)
        retry.assertReply(3, """{"width":1600,"height":800}""")
        assertTrue(retry.events().isEmpty())
        assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
        assertEquals(rotated, session.code(7).state())
        assertTrue(session.code(7).isEmpty())
        assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
    }

    @Test
    fun exitRestrictionsAndPrivacyCancelBothPendingAndSentSizeRetries() {
        for (sent in listOf(false, true)) {
            for (privacy in listOf(false, true)) {
                val session = session()
                session.code(6)
                session.code(5)
                val full = session.sendMirror(MirrorCommand.ENTER).state()
                session.sendMirror(MirrorCommand.EXIT).assertReply(3)
                if (sent) session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":450,"height":900}""")
                fun restriction(on: Boolean) = if (privacy) {
                    session.receive("""{"stateCode":11,"stateData":{"show":$on}}""")
                } else {
                    session.code(if (on) 8 else 9)
                }
                assertEquals(full.copy(secure = privacy, canSwitch = false), restriction(true).state())
                assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
                assertEquals(full, restriction(false).state())
                assertTrue(session.code(7).isEmpty())
                assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
                // 手机重新放行后，车主可以发起新一轮还原。
                session.sendMirror(MirrorCommand.EXIT).assertReply(3)
                session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":450,"height":900}""")
            }
        }
    }

    @Test
    fun exitTimeoutAllowsRetryAndIgnoresLateWindowNotifications() {
        for (sent in listOf(false, true)) {
            val session = session()
            session.code(6)
            session.code(5)
            val full = session.sendMirror(MirrorCommand.ENTER).state()
            session.sendMirror(MirrorCommand.EXIT).assertReply(3)
            if (sent) session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":450,"height":900}""")

            assertTrue(session.sendMirror(MirrorCommand.CANCEL_EXIT).isEmpty())
            assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
            assertTrue(session.code(7).isEmpty())
            assertTrue(full.independent)
            assertTrue(session.code(7).isEmpty())

            session.sendMirror(MirrorCommand.EXIT).assertReply(3)
            assertTrue(session.code(7).isEmpty())
            session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":450,"height":900}""")
            assertEquals(initial.copy(canSwitch = true), session.code(7).state())
        }
    }

    @Test
    fun peerExitDimensionsTakePrecedenceEvenIfTheRetryWasAlreadySent() {
        for (sent in listOf(false, true)) {
            val session = session()
            session.code(6)
            session.code(5)
            session.sendMirror(MirrorCommand.ENTER)
            session.sendMirror(MirrorCommand.EXIT)
            if (sent) session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":450,"height":900}""")
            val confirmed = session.receive("""{"stateCode":3,"stateData":{"width":1200,"height":600}}""")
            confirmed.assertReply(3, """{"width":1600,"height":800}""")
            assertEquals(MirrorState(false, true, false, 1600, 800), confirmed.state())
            assertTrue(session.sendMirror(MirrorCommand.RESTORE_SIZE).isEmpty())
            assertTrue(session.code(7).isEmpty())
        }
    }

    @Test
    fun everyLayoutUsesTheWholeNegotiatedCanvasAndPreservesTheOriginalMirror() {
        for ((layout, size) in listOf(
            IndependentLayout.LARGE to (1600 to 900),
            IndependentLayout.STANDARD to (2000 to 1124),
            IndependentLayout.COMPACT to (2560 to 1440),
        )) {
            val cfg = MirrorConfig(1600, 900, 1200, 2320, layout)
            assertEquals(size, cfg.canvasWidth to cfg.canvasHeight)
            val session = session(cfg)
            session.code(6)
            session.code(5)
            val original = session.receive("""{"stateCode":1,"stateData":{"width":1200,"height":600}}""").state()
            val details = """{"width":${size.first},"height":${size.second}}"""
            val entered = session.sendMirror(MirrorCommand.ENTER)
            entered.assertReply(2, details)
            assertEquals(original.copy(independent = true, width = size.first, height = size.second), entered.state())
            session.code(2).assertReply(2, details)
            session.sendMirror(MirrorCommand.EXIT).assertReply(3)
            session.sendMirror(MirrorCommand.RESTORE_SIZE).assertReply(3, """{"width":1600,"height":800}""")
            assertEquals(original, session.code(7).state())
        }
    }

    @Test
    fun independentAreaOverridesOnlyTheExpandedCanvasAndIgnoresPhoneDimensions() {
        val area = IndependentArea(1764, 784)
        for ((layout, size) in listOf(
            IndependentLayout.LARGE to (1764 to 784),
            IndependentLayout.STANDARD to (2204 to 980),
            IndependentLayout.COMPACT to (2822 to 1254),
        )) {
            for ((pw, ph) in listOf(600 to 1200, 1800 to 3600)) {
                val cfg = MirrorConfig(1920, 1080, pw, ph, layout, area)
                assertEquals(540 to 1080, cfg.initialState.width to cfg.initialState.height)
                assertEquals(size, cfg.canvasWidth to cfg.canvasHeight)
                val s = session(cfg)
                s.code(6)
                s.code(5)
                s.sendMirror(MirrorCommand.ENTER).assertReply(2, """{"width":${size.first},"height":${size.second}}""")
            }
        }
    }

    @Test
    fun limitingEitherSidePreservesTheCanvasRatioInBothOrientations() {
        for ((area, expected) in listOf(
            IndependentArea(4800, 2400) to (3840 to 1920),
            IndependentArea(3000, 2400) to (2700 to 2160),
            IndependentArea(2400, 4800) to (1920 to 3840),
            IndependentArea(2400, 3000) to (2160 to 2700),
            IndependentArea(65535, 65535) to (2160 to 2160),
        )) {
            for (layout in IndependentLayout.entries) {
                val cfg = MirrorConfig(1600, 900, 600, 1200, layout, area)
                assertEquals(expected, cfg.canvasWidth to cfg.canvasHeight)
                assertEquals(area.width * cfg.canvasHeight, area.height * cfg.canvasWidth)
            }
        }
    }

    @Test
    fun sizingFitsPortraitBoundsWithoutIntegerOverflow() {
        val portrait = MirrorConfig(900, 1600, 1200, 600)
        assertEquals(MirrorState(false, false, false, 900, 450), portrait.initialState)
        val wide = MirrorConfig(60000, 50000, 60000, 60000)
        assertEquals(MirrorState(false, false, false, 50000, 50000), wide.initialState)
        assertEquals(448, MirrorConfig(1600, 900, 599, 1200).initialState.width)
    }

    @Test
    fun invalidDimensionsAreExcludedBeforeChangingState() {
        assertFailsWith<IllegalArgumentException> { IndependentArea(0, 720) }
        assertFailsWith<IllegalArgumentException> { IndependentArea(1280, 65536) }
        assertFailsWith<IllegalArgumentException> { MirrorConfig(0, 900, 600, 1200) }
        assertFailsWith<IllegalArgumentException> { MirrorConfig(1, 1, 65536, 0) }
        val session = session()
        session.code(6)
        for (width in listOf(0, -1, Int.MAX_VALUE)) {
            val request = buildJsonObject {
                put("stateCode", 1)
                put("stateData", buildJsonObject { put("width", width); put("height", 900) })
            }
            assertTrue(session.receive(request.toString()).isEmpty())
        }
        assertTrue(session.code(5).state().canSwitch)
    }
}
