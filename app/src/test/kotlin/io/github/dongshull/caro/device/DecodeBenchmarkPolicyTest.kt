package io.github.dongshull.caro.device

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecodeBenchmarkPolicyTest {
    @Test
    fun syntheticP95AllowsPipelineSlackButStillRequiresAllFrames() {
        assertTrue(DecodeBenchmark.accepts(true, true, 60, 60, 60, 0, 30_000, 28_000))
        assertFalse(DecodeBenchmark.accepts(true, true, 60, 60, 60, 0, 50_000, 28_000), "超出 1.5 倍容差仍判失败")
        assertFalse(DecodeBenchmark.accepts(true, true, 60, 60, 58, 2, 10_000, 28_000), "丢帧必须失败")
        assertFalse(DecodeBenchmark.accepts(true, false, 60, 60, 60, 0, 10_000, 28_000), "EOS 未到必须失败")
    }
}
