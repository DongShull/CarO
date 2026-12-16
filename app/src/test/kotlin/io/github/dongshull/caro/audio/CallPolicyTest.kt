package io.github.dongshull.caro.audio

import kotlin.test.*
import io.github.dongshull.caro.core.dmsdp.audio.PhoneCallPhase
import io.github.dongshull.caro.platform.media.AudioFocusPolicy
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
    @Test fun returnsToVoice() {
        val policy = VoiceRecovery()
        assertEquals(5000L, policy.delay())
        assertTrue(policy.healthy(false, true, 200))
    }
    @Test fun boundedProbes() {
        val policy = VoiceRecovery()
        assertEquals(listOf(5000L, 10000L, null, null, null), (0..4).map {
            policy.attempts = it
            policy.delay()
        })
    }
    @Test fun echoIsNotHealth() {
        assertFalse(VoiceRecovery().healthy(true, true, 200))
        assertFalse(VoiceRecovery().healthy(false, false, 200))
    }
    @Test fun silenceGrace() {
        assertTrue(callGraceRemaining(10000, 11000) > 0)
        assertEquals(0L, callGraceRemaining(10000, 12000))
        assertTrue(callGraceRemaining(21000, 12000) > 0)
    }

    @Test fun restoreAudioModeNeverRetainsCommunicationMode() {
        assertEquals(android.media.AudioManager.MODE_NORMAL, AudioOutput.sanitizeRestoreAudioMode(android.media.AudioManager.MODE_IN_COMMUNICATION))
        assertEquals(android.media.AudioManager.MODE_NORMAL, AudioOutput.sanitizeRestoreAudioMode(android.media.AudioManager.MODE_NORMAL))
        assertEquals(android.media.AudioManager.MODE_RINGTONE, AudioOutput.sanitizeRestoreAudioMode(android.media.AudioManager.MODE_RINGTONE))
    }

    @Test fun callWatchdogRunsPeriodicallyOnlyWhileCallIsNotIdle() {
        assertNull(nextCallWatchdogDelayMs(PhoneCallPhase.IDLE))
        for (phase in listOf(PhoneCallPhase.RINGING, PhoneCallPhase.ACTIVE, PhoneCallPhase.WECHAT_ACTIVE)) {
            assertEquals(
                AudioFocusPolicy.STUCK_CALL_WATCHDOG_INTERVAL_MS,
                nextCallWatchdogDelayMs(phase),
                phase.name,
            )
        }
    }
}
