package io.github.dongshull.caro.audio

import io.github.dongshull.caro.core.dmsdp.audio.AudioRoute
import io.github.dongshull.caro.platform.media.AudioUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioOutputLimitsTest {

    @Test
    fun lowRateMonoAndVoiceFocusRouteVoipWithoutReclassifyingMusicOrNavigation() {
        assertEquals(AudioRoute.MEDIA, AudioOutput.callPlaybackRoute(AudioRoute.MEDIA, 16_000, 1), "16k 单声道媒体不推断通话")
        assertEquals(AudioRoute.CALL, AudioOutput.callPlaybackRoute(AudioRoute.MEDIA, 16_000, 1, voiceFocus = true))
        assertEquals(AudioRoute.CALL, AudioOutput.callPlaybackRoute(AudioRoute.MEDIA, 32_000, 1, voiceFocus = true))
        assertEquals(AudioRoute.MEDIA, AudioOutput.callPlaybackRoute(AudioRoute.MEDIA, 48_000, 2, voiceFocus = true))
        assertEquals(AudioRoute.MEDIA, AudioOutput.callPlaybackRoute(AudioRoute.MEDIA, 32_000, 1))
        assertEquals(AudioRoute.NAVIGATION, AudioOutput.callPlaybackRoute(AudioRoute.NAVIGATION, 16_000, 1))
    }

    @Test
    fun callTuningKeepsVoiceBufferLowWithoutSpeedingUp() {
        val tuning = AudioOutput.CALL_TUNING
        assertEquals(960, tuning.startFramesFor(AudioUsage.CALL, 16_000))
        assertEquals(1_280, tuning.targetFramesFor(AudioUsage.CALL, 16_000))
        assertEquals(2_240, tuning.maxFrames(16_000))
        assertEquals(1.0, tuning.catchUpRateFor(AudioUsage.CALL, 16_000, 3_200))
    }

    private data class FakeStream(val id: String, val bornAt: Long, var lastActiveAt: Long = bornAt)

    @Test
    fun selectStreamToEvictPicksLeastRecentlyActiveStreamFirst() {
        val map = LinkedHashMap<String, FakeStream>()
        // 音乐流最早建，但持续在收包；僵尸流 s2 后来建，但最久没收包。
        map["music"] = FakeStream("music", bornAt = 100L, lastActiveAt = 9_000L)
        map["zombie1"] = FakeStream("zombie1", bornAt = 200L, lastActiveAt = 250L)
        map["zombie2"] = FakeStream("zombie2", bornAt = 300L, lastActiveAt = 200L)
        map["nav"] = FakeStream("nav", bornAt = 400L, lastActiveAt = 8_500L)

        val victim = AudioOutput.selectStreamToEvict(map, { it.lastActiveAt }, { it.bornAt })
        assertEquals("zombie2", victim, "应淘汰最久未收到音频包的一路，避免误杀正在播放的音乐流")
    }

    @Test
    fun selectStreamToEvictBreaksTieByEarliestBornTime() {
        val map = LinkedHashMap<String, FakeStream>()
        map["b"] = FakeStream("b", bornAt = 500L, lastActiveAt = 1_000L)
        map["a"] = FakeStream("a", bornAt = 200L, lastActiveAt = 1_000L)
        map["c"] = FakeStream("c", bornAt = 800L, lastActiveAt = 1_000L)

        val victim = AudioOutput.selectStreamToEvict(map, { it.lastActiveAt }, { it.bornAt })
        assertEquals("a", victim, "活跃时间相同时应淘汰最早创建的一路")
    }

    @Test
    fun selectStreamToEvictOnEmptyReturnsNull() {
        val map = LinkedHashMap<String, FakeStream>()
        assertNull(AudioOutput.selectStreamToEvict(map, { it.lastActiveAt }, { it.bornAt }))
    }

    @Test
    fun streamCapLoopNeverExceedsMaxActiveStreams() {
        val active = LinkedHashMap<String, FakeStream>()
        val evicted = ArrayList<String>()

        // 模拟异常手机反复开 25 个新会话且不结束，活跃媒体流持续刷新。
        val music = FakeStream("music", bornAt = 1L, lastActiveAt = 1L)
        active["music"] = music

        for (i in 1..25) {
            val now = i * 100L
            music.lastActiveAt = now
            while (active.size >= AudioOutput.MAX_ACTIVE_STREAMS) {
                val victimKey = AudioOutput.selectStreamToEvict(active, { it.lastActiveAt }, { it.bornAt })!!
                active.remove(victimKey)
                evicted.add(victimKey)
            }
            active["s-$i"] = FakeStream("s-$i", bornAt = now, lastActiveAt = now)
            assertTrue(active.size <= AudioOutput.MAX_ACTIVE_STREAMS, "活跃流数绝不应超过上限 ${AudioOutput.MAX_ACTIVE_STREAMS}")
        }

        assertEquals(AudioOutput.MAX_ACTIVE_STREAMS, active.size)
        assertTrue("music" in active, "持续活跃的主媒体流不应被僵尸流挤掉")
        assertEquals(26 - AudioOutput.MAX_ACTIVE_STREAMS, evicted.size)
        assertFalse("music" in evicted)
    }

    @Test
    fun boundedSessionSetEnforcesLruCapAndRemovesExplicitly() {
        val set = BoundedSessionSet(AudioOutput.MAX_UNSUPPORTED_SESSIONS)
        for (i in 1..AudioOutput.MAX_UNSUPPORTED_SESSIONS) {
            set.add("sess-$i")
        }
        assertEquals(AudioOutput.MAX_UNSUPPORTED_SESSIONS, set.size)

        // 访问 sess-1 使其成为最近使用，下一次淘汰应淘汰 sess-2 而非 sess-1。
        assertTrue("sess-1" in set)
        set.add("sess-overflow")

        assertEquals(AudioOutput.MAX_UNSUPPORTED_SESSIONS, set.size)
        assertTrue("sess-1" in set, "最近访问过的会话应保留在 LRU 中")
        assertFalse("sess-2" in set, "最久未访问的会话应被淘汰")
        assertTrue("sess-overflow" in set)

        // stopSession 显式移除后应腾出槽位。
        set.remove("sess-overflow")
        assertFalse("sess-overflow" in set)
        assertEquals(AudioOutput.MAX_UNSUPPORTED_SESSIONS - 1, set.size)

        set.clear()
        assertEquals(0, set.size)
    }
}
