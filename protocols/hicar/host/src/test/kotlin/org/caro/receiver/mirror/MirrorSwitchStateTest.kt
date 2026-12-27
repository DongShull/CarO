// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.mirror

import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.core.dmsdp.MirrorState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MirrorSwitchStateTest {
    private val phone = MirrorState(independent = false, canSwitch = true, secure = false, width = 360, height = 720)

    @Test
    fun unconfirmedOrDisallowedSwitchIsGreyAndDisabled() {
        for (state in listOf(null, phone.copy(canSwitch = false), phone.copy(secure = true))) {
            val button = MirrorSwitchState(state, blocked = false, waiting = false)
            assertEquals(R.string.mirror_enter, button.symbol)
            assertFalse(button.enabled)
            assertEquals(0xff868e97.toInt(), mirrorGlyphColor(button.symbol, button.enabled))
        }
    }

    @Test
    fun waitingKeepsDotsAndPermissionRestoresTheBlueSwitchInBothDirections() {
        for (independent in listOf(false, true)) {
            val state = phone.copy(independent = independent)
            val symbol = if (independent) R.string.mirror_exit else R.string.mirror_enter
            val waiting = MirrorSwitchState(state, blocked = false, waiting = true)
            assertEquals(R.string.mirror_wait, waiting.symbol)
            assertFalse(waiting.enabled)
            assertEquals(0xff868e97.toInt(), mirrorGlyphColor(waiting.symbol, waiting.enabled))
            assertFalse(MirrorSwitchState(state, blocked = true, waiting = false).enabled)
            assertFalse(MirrorSwitchState(state.copy(canSwitch = false), blocked = false, waiting = false).enabled)

            val ready = MirrorSwitchState(state, blocked = false, waiting = false)
            assertTrue(ready.enabled)
            assertEquals(symbol, ready.symbol)
            assertEquals(0xff54c5ff.toInt(), mirrorGlyphColor(ready.symbol, ready.enabled))
        }
    }
}
