package io.github.gcbond.openhc.hotpatch

import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HotPatchKeyringTest {

    @Test
    fun parsePublicKeysSupportsMultipleKeysAndIgnoresMalformedEntries() {
        val kp1 = HotPatchCrypto.generateEd25519KeyPair()
        val kp2 = HotPatchCrypto.generateEd25519KeyPair()
        val spec = "v1:${kp1.publicKeyBase64};" +
            "bad-entry-without-colon," +
            "tooShort:AAAA;" +
            "v2:${kp2.publicKeyBase64}"
        val parsed = HotPatchKeyring.parsePublicKeys(spec)
        assertEquals(2, parsed.size)
        assertTrue(parsed["v1"]!!.contentEquals(kp1.publicKey))
        assertTrue(parsed["v2"]!!.contentEquals(kp2.publicKey))
    }

    @Test
    fun parsePublicKeysReturnsEmptyOnBlankSpec() {
        assertTrue(HotPatchKeyring.parsePublicKeys("   ").isEmpty())
    }
}
