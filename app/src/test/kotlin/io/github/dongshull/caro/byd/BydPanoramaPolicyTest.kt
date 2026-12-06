package io.github.dongshull.caro.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BydPanoramaPolicyTest {

    @Test
    fun parsesRawPanoramaValuesCorrectly() {
        assertTrue(BydPanoramaPolicy.parseActive(1))
        assertTrue(BydPanoramaPolicy.parseActive(2))
        assertFalse(BydPanoramaPolicy.parseActive(0))
        assertFalse(BydPanoramaPolicy.parseActive(-1))
        assertTrue(BydPanoramaPolicy.parseActive(true))
        assertFalse(BydPanoramaPolicy.parseActive(false))
        assertFalse(BydPanoramaPolicy.parseActive(null))
        assertFalse(BydPanoramaPolicy.parseActive("unexpected"))
    }

    @Test
    fun throttlesWithinIntervalAndDetectsStateTransitions() {
        val policy = BydPanoramaPolicy(minIntervalMs = 1_000L)
        assertNull(policy.cachedIfThrottled(0L))

        val first = policy.recordQueryResult(1_000L, 0)
        assertFalse(first.active)
        assertFalse(first.stateChanged)

        // 1 秒节流期内直接返回缓存
        assertEquals(false, policy.cachedIfThrottled(1_500L))
        assertNull(policy.cachedIfThrottled(2_000L))

        val activated = policy.recordQueryResult(2_000L, 1)
        assertTrue(activated.active)
        assertTrue(activated.stateChanged)

        assertEquals(true, policy.cachedIfThrottled(2_999L))
        val exited = policy.recordQueryResult(3_000L, 0)
        assertFalse(exited.active)
        assertTrue(exited.stateChanged)
    }
}
