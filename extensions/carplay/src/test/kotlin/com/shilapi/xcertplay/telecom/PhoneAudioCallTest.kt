package com.shilapi.xcertplay.telecom

import org.junit.After
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneAudioCallTest {
    @After
    fun endCall() {
        PhoneAudioCall.end()
    }

    @Test
    fun lateConnectionAfterCancellationDoesNotBecomeActive() {
        val timedOut = PhoneAudioCall.expect()
        PhoneAudioCall.end(timedOut)

        PhoneAudioCall.create(timedOut.id)

        assertFalse(PhoneAudioCall.isActive())
    }

    @Test
    fun staleCallbacksCannotCompleteOrCancelTheNextRequest() {
        val timedOut = PhoneAudioCall.expect()
        PhoneAudioCall.end(timedOut)
        val next = PhoneAudioCall.expect()

        PhoneAudioCall.failed(timedOut.id)
        PhoneAudioCall.create(timedOut.id)
        assertTrue(next.created.count == 1L)
        assertFalse(PhoneAudioCall.isActive())

        PhoneAudioCall.create(next.id)
        PhoneAudioCall.end(timedOut)
        assertTrue(next.created.count == 0L)
        assertTrue(PhoneAudioCall.isActive(next))
    }

    @Test
    fun replacingAnActiveCallClearsItsOwnership() {
        val previous = PhoneAudioCall.expect()
        val previousConnection = PhoneAudioCall.create(previous.id)
        assertTrue(PhoneAudioCall.isActive(previous))

        val next = PhoneAudioCall.expect()
        assertFalse(PhoneAudioCall.isActive())
        PhoneAudioCall.create(next.id)
        PhoneAudioCall.released(previousConnection)

        assertTrue(PhoneAudioCall.isActive(next))
    }
}
