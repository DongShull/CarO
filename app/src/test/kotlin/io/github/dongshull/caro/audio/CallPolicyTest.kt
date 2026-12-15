package io.github.dongshull.caro.audio

import kotlin.test.*
import io.github.dongshull.caro.platform.media.MicCapture

class CallPolicyTest {
    @Test fun confirmedTransition() {
        val steps = mutableListOf("mode")
        assertTrue(confirmedMode(3, 3) {
            MicCapture.openWithEffects({ steps += "record"; 42 }) { session ->
                assertEquals(42, session)
                steps += "effects"
            }
        })
        assertEquals(listOf("mode", "record", "effects"), steps)
    }

    @Test fun rejectedTransition() {
        assertFalse(confirmedMode(3, 0) { fail() })
        assertNull(MicCapture.openWithEffects<Int>({ null }) { fail() })
    }
}
