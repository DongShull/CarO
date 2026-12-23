package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.session.SessionEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigationResponsesTest {
    @Test
    fun fusionHomeNeverSendsPhoneInputEvenWhenTheGridAlreadyReturned() {
        val returned = mutableListOf<String>()
        val keys = HiCarNavigationKeys(
            source = "test",
            returnHome = { source, _ -> returned += source },
            input = { error("unexpected UIBC") },
            virtual = { _, _ -> error("unexpected 550") },
            schedule = { _, _ -> error("unexpected timeout") },
        )
        assertTrue(keys.press(3, fusionActive = true, fusionSource = "calendar").isEmpty())
        assertTrue(keys.press(3, fusionActive = true, fusionSource = null).isEmpty())
        assertEquals(listOf("calendar"), returned)
    }

    @Test
    fun onlyLatestPressCanRetryOnce() {
        val responses = NavigationResponses()
        val first = responses.begin("Back")
        val second = responses.begin("Home")
        assertFalse(responses.expire(first))
        assertTrue(responses.expire(second))
        assertFalse(responses.expire(second))
    }

    @Test
    fun backgroundSignalCancelsButMalformedFrameDoesNot() {
        val responses = NavigationResponses()
        val ticket = responses.begin("Home")
        assertNull(responses.observe(SessionEvent.ScreenCastBackgroundChanged(null, "{}")))
        assertEquals("Home", responses.observe(SessionEvent.ScreenCastBackgroundChanged(true, """{"Background":true}""")))
        assertFalse(responses.expire(ticket))
    }

    @Test
    fun unchangedForegroundDoesNotCancelRetry() {
        val responses = NavigationResponses()
        fun app(name: String) = SessionEvent.ForegroundAppUpdated(1, "video", name, "{}")
        responses.observe(app("A"))
        val ticket = responses.begin("Back")
        assertNull(responses.observe(app("A")))
        assertEquals("Back", responses.observe(app("B")))
        assertFalse(responses.expire(ticket))
    }

    @Test
    fun packageChangeCancelsRetry() {
        val responses = NavigationResponses()
        fun change(raw: String) = SessionEvent.ControlDataHandled(537, "foreground", "received", raw)
        val ticket = responses.begin("Home")
        assertNull(responses.observe(change("{}")))
        assertEquals("Home", responses.observe(change("""{"AppPackage":"example.app","Status":1}""")))
        assertFalse(responses.expire(ticket))
    }
}
