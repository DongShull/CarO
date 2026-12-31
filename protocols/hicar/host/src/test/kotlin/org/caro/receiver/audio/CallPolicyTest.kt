package org.caro.receiver.audio

import kotlin.test.*
import org.caro.receiver.core.dmsdp.audio.PhoneCallPhase
import org.caro.receiver.platform.media.AudioFocusPolicy
import org.caro.receiver.platform.media.MicCapture

class CallPolicyTest {
    @Test fun onlyClassicWithPlayingMediaDelaysVideo() {
        assertEquals(700, alignmentDelay(true, 1, false, 700))
        assertEquals(0, alignmentDelay(false, 1, false, 700))
        assertEquals(0, alignmentDelay(true, 0, false, 700))
        assertEquals(0, alignmentDelay(true, 1, true, 700))
    }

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

    @Test fun hangupModeMismatchRetriesAtMostThreeTimesAndStopsOnNewCallOrSuccess() {
        val tasks = ArrayDeque<() -> Unit>()
        val retry = ModeRestoreRetry { delay, task -> assertEquals(750L, delay); tasks.add(task) }
        var attempts = 0
        var idle = true
        fun start(stuck: Boolean) = retry.schedule({ idle }) { attempts++; stuck }
        start(true)
        start(true)
        repeat(3) { tasks.removeFirst()() }
        assertTrue(tasks.isEmpty())
        assertEquals(3, attempts)
        start(false)
        tasks.removeFirst()()
        assertTrue(tasks.isEmpty())
        start(true)
        idle = false
        tasks.removeFirst()()
        assertEquals(4, attempts)
    }
}
