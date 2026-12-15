package io.github.dongshull.caro.core.dmsdp.audio

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 微信语音「一句话重复好几遍」的回归测试：同一路上用途在 2（通话）和 0（不带）之间抖动时，
 * 不能因此换声道（换声道就会重建播放器，同一份声音被两个播放器切开分别放）。
 */
class LaneRouteStickinessTest {

    @Test
    fun usageZeroKeepsTheLaneRoute() {
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.MEDIA, usage = 0, ageMillis = 60_000),
        )
    }

    @Test
    fun callTakesOverTheMediaLaneDuringSettle() {
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.MEDIA, AudioRoute.CALL, usage = 2, ageMillis = 1),
        )
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.MEDIA, AudioRoute.CALL, usage = 0, ageMillis = 1),
        )
    }

    @Test
    fun sameRouteStaysPut() {
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.CALL, usage = 2, ageMillis = 60_000),
        )
    }

    @Test
    fun freshLaneIgnoresUsageFlapping() {
        for (age in listOf(0L, 500L, 2_999L)) {
            assertEquals(
                AudioRoute.CALL,
                LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.MEDIA, usage = 0, ageMillis = age),
                "age=$age",
            )
        }
    }

    @Test
    fun settledLaneDoesSwitchWhenUsageReallyChanges() {
        assertEquals(
            AudioRoute.NAVIGATION,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.NAVIGATION, usage = 12, ageMillis = 10_000),
        )
        assertEquals(
            AudioRoute.VOICE,
            LaneRouteStickiness.route(AudioRoute.NAVIGATION, AudioRoute.VOICE, usage = 5, ageMillis = 10_000),
        )
    }

    @Test
    fun usageZeroAlwaysWinsOverTheSettleWindow() {
        assertEquals(
            AudioRoute.NAVIGATION,
            LaneRouteStickiness.route(AudioRoute.NAVIGATION, AudioRoute.MEDIA, usage = 0, ageMillis = 0),
        )
    }

    @Test
    fun settledNavigationOrVoiceLaneReleasesBackToMediaOnUsageZero() {
        assertEquals(
            AudioRoute.MEDIA,
            LaneRouteStickiness.route(AudioRoute.NAVIGATION, AudioRoute.MEDIA, usage = 0, ageMillis = 10_000),
        )
        assertEquals(
            AudioRoute.MEDIA,
            LaneRouteStickiness.route(AudioRoute.VOICE, AudioRoute.MEDIA, usage = 0, ageMillis = 10_000),
        )
    }
}
