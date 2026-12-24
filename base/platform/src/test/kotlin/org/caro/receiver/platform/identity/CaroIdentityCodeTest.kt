package org.caro.receiver.platform.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CaroIdentityCodeTest {

    private val baseMaterials = CaroIdentityCode.Materials(
        serial = "SN-ABC-123",
        androidId = "abcdef0123456789",
        widevineId = "WIDEVINE-DEVICE-ID",
        board = "dilink",
        hardware = "vendor",
        model = "DiLink4",
    )

    @Test
    fun sameMaterialsAlwaysProduceSameLongAndShortId() {
        val a = CaroIdentityCode.compute(baseMaterials)
        val b = CaroIdentityCode.compute(baseMaterials)
        assertEquals(a, b)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a.longId), a.longId)
        assertTrue(Regex("^[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$").matches(a.shortId), a.shortId)
    }

    @Test
    fun normalizationIgnoresCaseAndWhitespace() {
        val a = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(
                serial = "  sn-abc-123 ",
                androidId = "ABCDEF0123456789",
                widevineId = "widevine-device-id",
                board = "  DiLink ",
                hardware = "VENDOR ",
                model = " dilink4 ",
            ),
        )
        val b = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(
                serial = "SN-ABC-123",
                androidId = "abcdef0123456789",
                widevineId = "Widevine-Device-Id",
                board = "dilink",
                hardware = "vendor",
                model = "DiLink4",
            ),
        )
        assertEquals(a, b)
    }

    @Test
    fun missingLayersAreSkippedAndRecordedWithoutAffectingOthers() {
        val onlyAndroid = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(androidId = "abcdef0123456789", board = "board", hardware = "hw", model = "m"),
        )
        assertFalse(onlyAndroid.degraded)
        assertEquals(
            listOf(
                CaroIdentityCode.Layer.ANDROID_ID,
                CaroIdentityCode.Layer.BOARD_HARDWARE_MODEL,
            ),
            onlyAndroid.layers,
        )
        assertFalse(onlyAndroid.layersSummary.contains("序列号"))

        val withSerial = CaroIdentityCode.compute(
            CaroIdentityCode.Materials(serial = "SN-ABC-123", androidId = "abcdef0123456789"),
        )
        assertEquals(
            listOf(CaroIdentityCode.Layer.SERIAL, CaroIdentityCode.Layer.ANDROID_ID),
            withSerial.layers,
        )
        assertNotEquals(onlyAndroid.longId, withSerial.longId)
    }

    @Test
    fun allPrimaryIdsMissingUsesPersistedRandomFallbackAndMarksDegraded() {
        val materials = CaroIdentityCode.Materials(serial = null, androidId = " ", widevineId = "   ", board = "b", hardware = "h", model = "m")
        val a = CaroIdentityCode.compute(materials, fallbackId = "6f1a2b3c-1111-2222-3333-444455556666")
        val b = CaroIdentityCode.compute(materials, fallbackId = "6f1a2b3c-1111-2222-3333-444455556666")
        val other = CaroIdentityCode.compute(materials, fallbackId = "7a8b9c0d-1111-2222-3333-444455556666")
        assertTrue(a.degraded)
        assertEquals(listOf(CaroIdentityCode.Layer.RANDOM_FALLBACK), a.layers)
        assertEquals(a, b)
        assertNotEquals(a.longId, other.longId)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a.longId))
        assertTrue(Regex("^[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}$").matches(a.shortId))
    }

    @Test
    fun fallbackMissingWhenAllPrimaryMissingFailsLoudly() {
        assertFailsWith<IllegalArgumentException> {
            CaroIdentityCode.compute(CaroIdentityCode.Materials(), fallbackId = " ")
        }
    }

    @Test
    fun shortAlphabetHasNoConfusingCharactersAndShortIdUsesOnlyAlphabet() {
        assertEquals(32, CaroIdentityCode.SHORT_ALPHABET.length)
        for (c in listOf('0', 'O', '1', 'I')) {
            assertFalse(c in CaroIdentityCode.SHORT_ALPHABET, "字母表不应包含易混字符 $c")
        }
        for (i in 1..200) {
            val r = CaroIdentityCode.compute(
                CaroIdentityCode.Materials(serial = "serial-$i", androidId = "android-$i"),
            )
            val letters = r.shortId.replace("-", "")
            assertEquals(8, letters.length)
            assertTrue(letters.all { it in CaroIdentityCode.SHORT_ALPHABET })
            assertEquals(4, r.shortId.indexOf('-'))
        }
    }

    @Test
    fun longIdAndShortIdDeriveFromTheSameHash() {
        val result = CaroIdentityCode.compute(baseMaterials)
        assertTrue(result.longId.matches(Regex("[0-9a-f]+")))
        assertTrue(result.shortId.matches(Regex("[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}")))
        // 相同主原料改辅助 Build 字段也会改变哈希（固定顺序拼接）；车型标签不参与本函数。
        val changedBoard = CaroIdentityCode.compute(baseMaterials.copy(board = "other-board"))
        assertNotEquals(result.longId, changedBoard.longId)
    }
}
