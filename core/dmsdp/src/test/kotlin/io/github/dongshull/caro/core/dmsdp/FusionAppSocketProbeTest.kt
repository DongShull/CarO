package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FusionAppSocketProbeTest {

    private val key = ByteArray(16) { (0x10 + it).toByte() }
    private val iv12 = ByteArray(12) { (0xA0 + it).toByte() }

    private fun buildFrame(type: Int, len: Int, iv: ByteArray, ct: ByteArray): ByteArray {
        val out = ByteArray(8 + iv.size + ct.size)
        out[0] = (type ushr 24).toByte()
        out[1] = (type ushr 16).toByte()
        out[2] = (type ushr 8).toByte()
        out[3] = type.toByte()
        out[4] = (len ushr 24).toByte()
        out[5] = (len ushr 16).toByte()
        out[6] = (len ushr 8).toByte()
        out[7] = len.toByte()
        System.arraycopy(iv, 0, out, 8, iv.size)
        System.arraycopy(ct, 0, out, 8 + iv.size, ct.size)
        return out
    }

    @Test
    fun decryptsAesGcmFrameSplitAcrossTcpChunksAndObservesJson() {
        val plain = """{"Apps":[{"packageName":"com.huawei.hmos.maps.app","name":"花瓣地图"}]}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv12))
        val ct = cipher.doFinal(plain.encodeToByteArray())
        val frame = buildFrame(type = 528, len = ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(key)
        val part1 = probe.feed(frame, 0, 15)
        assertTrue(part1.frames.isEmpty())
        assertTrue(part1.rawChunkBase64.isNotEmpty())
        assertEquals(15, part1.bufferedBytes)

        val part2 = probe.feed(frame, 15, frame.size - 15)
        assertEquals(1, part2.frames.size)
        val parsed = part2.frames.single()
        assertEquals(528, parsed.frameType)
        assertEquals(ct.size, parsed.frameLen)
        assertEquals(Base64.encode(iv12), parsed.ivBase64)

        val gcmAttempt = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }
        assertTrue(gcmAttempt.succeeded)
        assertTrue(gcmAttempt.looksLikeText)
        assertEquals(plain, gcmAttempt.plaintextText)
        assertNotNull(gcmAttempt.jsonObservation)
        assertTrue("Apps:array(1" in gcmAttempt.jsonObservation!!)
        assertTrue("packageName" in gcmAttempt.jsonObservation!!)
    }

    @Test
    fun decryptsAesCtrJ0OneWhenLenIncludes12ByteIv() {
        val plain = """[{"pkg":"com.example.music","title":"音乐"}]"""
        val iv16 = ByteArray(16).also {
            System.arraycopy(iv12, 0, it, 0, 12)
            it[15] = 1
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
        val ct = cipher.doFinal(plain.encodeToByteArray())
        val frame = buildFrame(type = 528, len = 12 + ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(key)
        val report = probe.feed(frame)
        assertEquals(1, report.frames.size)
        val parsed = report.frames.single()
        assertEquals("含12B_IV", parsed.lenMeaning)

        val gcm = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }
        assertFalse(gcm.succeeded)
        assertNotNull(gcm.error)

        val ctr = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_CTR_J0_ONE }
        assertTrue(ctr.succeeded)
        assertTrue(ctr.looksLikeText)
        assertEquals(plain, ctr.plaintextText)
    }

    @Test
    fun wrongKeyStillRecordsAllAttemptsWithoutThrowing() {
        val wrongKey = ByteArray(16) { 0x7F }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv12))
        val ct = cipher.doFinal("""{"k":"v"}""".encodeToByteArray())
        val frame = buildFrame(type = 528, len = ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(wrongKey)
        val report = probe.feed(frame)
        assertEquals(1, report.frames.size)
        val parsed = report.frames.single()
        assertEquals(FusionAppSocketProbe.CipherMode.DEFAULT_ORDER.size, parsed.attempts.size)
        assertFalse(parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }.succeeded)
        assertEquals(Base64.encode(frame), parsed.rawFrameBase64)
        probe.clear()
    }
}
