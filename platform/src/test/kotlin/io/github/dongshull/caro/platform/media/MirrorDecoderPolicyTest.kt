package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.platform.media.DecoderCatalog.Candidate
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MirrorDecoderPolicyTest {
    private val qcom = Candidate("OMX.qcom.video.decoder.avc", true, false, false, swappedSupported = true)
    private val soft = Candidate("c2.android.avc.decoder", false, true, false)
    private val native = Candidate("other.hw", true, true, false)
    private val policy = MirrorDecoderPolicy()

    @Test fun portraitTrialGoesAfterNativeButBeforeSoftware() {
        val candidates = listOf(native, soft, qcom)
        assertEquals(listOf(native, qcom, soft), policy.order(candidates, 1320, 2232))
        assertEquals(candidates, policy.order(candidates, 2232, 1320))
        assertTrue(policy.isTrial(qcom))
        assertFalse(policy.isTrial(native))
    }

    @Test fun rejectedDecoderStaysOutOnlyForThisSizeAndSession() {
        val candidates = listOf(soft, qcom)
        policy.reject(qcom, 1320, 2232)
        assertEquals(listOf(soft), policy.order(candidates, 1320, 2232))
        assertEquals(qcom, policy.order(candidates, 1080, 2400).first())
        assertEquals(qcom, MirrorDecoderPolicy().order(candidates, 1320, 2232).first())
    }

    @Test fun noTrialWithoutSwappedSupportOrOnOtherHardware() {
        val unsupported = Candidate(qcom.name, true, false, false)
        val other = Candidate("other.hw", true, false, false, swappedSupported = true)
        val candidates = listOf(soft, unsupported, other)
        assertEquals(candidates, policy.order(candidates, 1320, 2232))
        assertTrue(policy.order(emptyList(), 1320, 2232).isEmpty())
    }

    @Test fun backlogNeedsDepthAndAgeAndDoesNotFloodPhone() {
        assertFalse(policy.requestRefresh(1000, 5, 500))
        assertFalse(policy.requestRefresh(1000, 67, 149))
        assertTrue(policy.requestRefresh(1000, 6, 150))
        assertFalse(policy.requestRefresh(4499, 67, 900))
        assertTrue(policy.requestRefresh(4500, 67, 900))
    }
}
