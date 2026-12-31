package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleWheelKeysTest {

    private val keys = VendorWheelKeys(
        normalized = mapOf(
            501 to NeutralKey.VOICE_ASSISTANT,
            502 to NeutralKey.VOICE_ASSISTANT,
            510 to NeutralKey.PLAY_PAUSE,
            520 to NeutralKey.END_CALL,
        ),
        pairedVoiceKeys = setOf(501, 502),
        pairedVoiceDedupeMillis = 1_500L,
        shortPressVoiceKeys = setOf(501),
        passThroughKeys = setOf(530),
        labels = mapOf(510 to "厂商播放键"),
    )

    @Test
    fun vendorCodeTranslatesToNeutralKeyAndUnknownStaysNull() {
        assertEquals(NeutralKey.PLAY_PAUSE, keys.neutralOf(510))
        assertEquals(NeutralKey.END_CALL, keys.neutralOf(520))
        assertNull(keys.neutralOf(85))
        assertNull(keys.neutralOf(0))
    }

    @Test
    fun voiceKeysIncludePairedLongPressCodes() {
        assertTrue(keys.isVoiceKey(501))
        assertTrue(keys.isVoiceKey(502))
        assertFalse(keys.isVoiceKey(510))
        assertFalse(keys.isVoiceKey(85))
    }

    @Test
    fun labelFallsBackToNullForUnlabelledCodes() {
        assertEquals("厂商播放键", keys.labelOf(510))
        assertNull(keys.labelOf(85))
    }

    @Test
    fun vendorLogNotesAndBroadcastLabelCarryVehicleWording() {
        val table = keys.copy(
            pairedVoiceDedupeNote = "厂商配对语音键去重",
            passThroughNote = "厂商直通",
        )
        assertEquals("厂商配对语音键去重", table.pairedVoiceDedupeNote)
        assertEquals("厂商直通", table.passThroughNote)
        val broadcast = VendorKeyBroadcast(action = "vendor.call.CLOSE", allowedRawKeys = setOf(520), label = "厂商挂断广播")
        assertEquals("厂商挂断广播", broadcast.label)
        assertEquals("车型广播", VendorKeyBroadcast(action = "vendor.x", allowedRawKeys = emptySet()).label)
    }

    private val wheelKeys = object : VehicleWheelKeys {
        override val keys: VendorWheelKeys = this@VehicleWheelKeysTest.keys
        override val broadcasts = listOf(
            VendorKeyBroadcast(action = "vendor.call.CLOSE", allowedRawKeys = setOf(520, 521)),
            VendorKeyBroadcast(action = "vendor.media.MODE", allowedRawKeys = emptySet(), keycodeExtra = null, fixedKey = NeutralKey.NEXT),
        )
    }

    @Test
    fun broadcastWithAllowedRawCodeBecomesNeutralKey() {
        assertEquals(NeutralKey.END_CALL, wheelKeys.translateBroadcast("vendor.call.CLOSE", rawKeyCode = 520))
    }

    @Test
    fun broadcastWithCodeOutsideAllowListIsRejected() {
        // 510 在键码表里，但不在放行名单里：外部应用伪造的广播不能注入任意键。
        assertNull(wheelKeys.translateBroadcast("vendor.call.CLOSE", rawKeyCode = 510))
        assertNull(wheelKeys.translateBroadcast("vendor.call.CLOSE", rawKeyCode = null))
        assertNull(wheelKeys.translateBroadcast("vendor.call.CLOSE", rawKeyCode = 85))
    }

    @Test
    fun unknownActionIsRejected() {
        assertNull(wheelKeys.translateBroadcast("android.intent.action.MEDIA_BUTTON", rawKeyCode = 520))
    }

    @Test
    fun broadcastWithoutKeyCodeUsesFixedKey() {
        assertEquals(NeutralKey.NEXT, wheelKeys.translateBroadcast("vendor.media.MODE", rawKeyCode = null))
    }

    @Test
    fun neutralKeyCarriesStandardAndroidKeycode() {
        assertEquals(85, NeutralKey.PLAY_PAUSE.androidKeyCode)
        assertEquals(231, NeutralKey.VOICE_ASSISTANT.androidKeyCode)
        assertEquals(6, NeutralKey.END_CALL.androidKeyCode)
    }
}
