package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals

class DecoderCatalogTest {

    @Test
    fun sortCandidatesRanksKnownCapabilitiesBeforeBrokenFallbackCandidates() {
        val brokenHw = DecoderCatalog.Candidate(
            name = "omx.broken.hw",
            hardware = true,
            sizeSupported = false,
            lowLatency = false,
            capabilitiesKnown = false,
        )
        val knownSwNoSize = DecoderCatalog.Candidate(
            name = "c2.android.avc.decoder",
            hardware = false,
            sizeSupported = false,
            lowLatency = false,
            capabilitiesKnown = true,
        )
        val knownHwSupported = DecoderCatalog.Candidate(
            name = "c2.qti.avc.decoder",
            hardware = true,
            sizeSupported = true,
            lowLatency = true,
            capabilitiesKnown = true,
        )
        val knownSwSupported = DecoderCatalog.Candidate(
            name = "omx.google.h264.decoder",
            hardware = false,
            sizeSupported = true,
            lowLatency = false,
            capabilitiesKnown = true,
        )

        val sorted = DecoderCatalog.sortCandidates(
            listOf(brokenHw, knownSwNoSize, knownSwSupported, knownHwSupported),
        )
        assertEquals(
            listOf("c2.qti.avc.decoder", "omx.google.h264.decoder", "c2.android.avc.decoder", "omx.broken.hw"),
            sorted.map { it.name },
        )
    }
}
