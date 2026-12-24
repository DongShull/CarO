package org.caro.receiver.platform.media

import org.caro.receiver.core.hisight.HiSightInput
import org.caro.receiver.platform.media.MediaKeyForwarder.Command
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 媒体键转发：哪些键转、按下抬起怎么配对、自动重复和重复入口、播放控制命令合成。 */
class MediaKeyForwarderTest {
    @Test fun autoVideo360KeyAlwaysPassesThroughAndNeverMapsToPlayPause() {
        val f = ready()
        val down = f.onKey(294, true, 0, 1)
        val up = f.onKey(294, false, 0, 2)
        assertFalse(down.handled)
        assertFalse(up.handled)
        assertTrue(down.keys.isEmpty())
        assertTrue(up.keys.isEmpty())
        assertTrue(down.note.contains("全景放行"))
        // 289 模式键未实测，同样未映射放行
        val mode289 = f.onKey(289, true, 0, 3)
        assertFalse(mode289.handled)
        assertTrue(mode289.keys.isEmpty())
        assertTrue(mode289.note.contains("未映射放行"))
        // 未投屏(ready=false)时同样放行 294 给原车系统
        f.ready = false
        assertFalse(f.onKey(294, true, 0, 4).handled)
        assertFalse(f.onKey(294, false, 0, 5).handled)
    }

    private fun ready() = MediaKeyForwarder().apply { ready = true }

    /** 发给手机的按键写成「下87」「上87」，修饰位都必须是 0。 */
    private fun MediaKeyForwarder.Result.sent(): List<String> = keys.map {
        assertEquals(0L, it.metaState)
        (if (it.action == HiSightInput.Key.Action.DOWN) "下" else "上") + it.keyCode
    }

    @Test
    fun steeringWheelKeysMapToTheSameAndroidKeyCodes() {
        val f = ready()
        var t = 1000L
        for (code in listOf(85, 86, 87, 88, 89, 90, 126, 127)) {
            val down = f.onKey(code, down = true, repeatCount = 0, eventTime = ++t)
            val up = f.onKey(code, down = false, repeatCount = 0, eventTime = ++t)
            assertTrue(down.handled && up.handled, "键码 $code")
            assertEquals(listOf("下$code"), down.sent())
            assertEquals(listOf("上$code"), up.sent())
        }
    }

    @Test
    fun otherKeysAndNoConnectionGoBackToTheSystem() {
        val f = ready()
        for (code in listOf(4, 24, 25, 79, 19)) {
            assertFalse(f.onKey(code, true, 0, 1).handled, "键码 $code 不是媒体键")
        }
        val idle = MediaKeyForwarder()
        assertFalse(idle.onKey(87, true, 0, 1).handled, "没有连接时车机自己的媒体照常")
        assertFalse(idle.onCommand(Command.NEXT).handled)
        assertTrue(idle.onKey(87, true, 0, 1).keys.isEmpty())
    }

    @Test
    fun autoRepeatIsSwallowedNotForwarded() {
        val f = ready()
        assertEquals(listOf("下87"), f.onKey(87, true, 0, 10).sent())
        val repeat = f.onKey(87, true, 1, 11)
        assertTrue(repeat.handled)
        assertEquals(emptyList(), repeat.sent())
        assertEquals(listOf("上87"), f.onKey(87, false, 0, 12).sent())
    }

    @Test
    fun missingUpIsPatchedAndOrphanUpGoesBackToTheSystem() {
        val f = ready()
        f.onKey(88, true, 0, 10)
        // 超过短间隔重复按下抑制阈值（默认 180ms）仍未抬起时，判定为上次丢了抬起，先补抬起再按下。
        assertEquals(listOf("上88", "下88"), f.onKey(88, true, 0, 300).sent(), "上一次没抬起：先补抬起")
        assertEquals(listOf("上88"), f.onKey(88, false, 0, 320).sent())
        val orphan = f.onKey(88, false, 0, 340)
        assertFalse(orphan.handled, "按下给了系统的抬起交还系统")
        assertEquals(emptyList(), orphan.sent())
    }

    @Test
    fun shortIntervalDownWithoutUpIsSuppressedAsAutoRepeat() {
        val f = ready()
        // 比亚迪长按不发 KEY_REPEAT（repeatCount 恒为 0），短阈值内连续收到同一键 ACTION_DOWN 视为自动重复。
        assertEquals(listOf("下87"), f.onKey(87, true, 0, 1_000).sent())
        val dup1 = f.onKey(87, true, 0, 1_080)
        assertTrue(dup1.handled)
        assertEquals(emptyList(), dup1.sent(), "80ms 内重复按下应按自动重复忽略")
        val dup2 = f.onKey(87, true, 0, 1_160)
        assertTrue(dup2.handled)
        assertEquals(emptyList(), dup2.sent(), "连续短间隔按住期间继续抑制")
        // 松手后补抬起一次，之后立即再次按下应正常转发。
        assertEquals(listOf("上87"), f.onKey(87, false, 0, 1_200).sent())
        assertEquals(listOf("下87"), f.onKey(87, true, 0, 1_250).sent())
        assertEquals(listOf("上87"), f.onKey(87, false, 0, 1_280).sent())

        // 阈值可配置：收窄为 150ms 时，150ms 边界之外按补抬起再按下处理。
        f.repeatSuppressMillis = 150L
        assertEquals(listOf("下88"), f.onKey(88, true, 0, 2_000).sent())
        assertEquals(emptyList(), f.onKey(88, true, 0, 2_149).sent())
        assertEquals(listOf("上88", "下88"), f.onKey(88, true, 0, 2_300).sent())
    }

    @Test
    fun sameEventFromBothEntriesIsForwardedOnce() {
        val f = ready()
        assertEquals(listOf("下87"), f.onKey(87, true, 0, 500).sent())
        val again = f.onKey(87, true, 0, 500)
        assertTrue(again.handled)
        assertEquals(emptyList(), again.sent())
        assertEquals(listOf("上87"), f.onKey(87, false, 0, 600).sent())
        assertEquals(emptyList(), f.onKey(87, false, 0, 600).sent())
    }

    @Test
    fun commandsAreSynthesizedAsAPress() {
        val f = ready()
        val expected = mapOf(
            Command.PLAY to 126, Command.PAUSE to 127, Command.PLAY_PAUSE to 85,
            Command.NEXT to 87, Command.PREVIOUS to 88, Command.STOP to 86,
        )
        for ((command, code) in expected) {
            val r = f.onCommand(command)
            assertTrue(r.handled)
            assertEquals(listOf("下$code", "上$code"), r.sent(), "$command")
        }
        // 这个键正按着时（按键事件那边会发抬起），命令不再合成。
        f.onKey(87, true, 0, 1)
        assertEquals(emptyList(), f.onCommand(Command.NEXT).sent())
    }

    @Test
    fun losingTheConnectionForgetsPressedKeys() {
        val f = ready()
        f.onKey(87, true, 0, 1)
        f.ready = false
        assertFalse(f.onKey(87, false, 0, 2).handled, "连接没了：抬起交还系统，手机那边由连接收尾时抬起")
        f.ready = true
        assertEquals(listOf("下87"), f.onKey(87, true, 0, 3).sent(), "重新连上后不补抬起")
    }

    @Test
    fun labelsForLogs() {
        assertEquals("下一首(87)", MediaKeyForwarder.label(87))
        assertEquals("上一首(88)", MediaKeyForwarder.label(88))
        assertEquals("播放暂停(85)", MediaKeyForwarder.label(85))
        assertEquals("语音助手(231)", MediaKeyForwarder.label(MediaKeyForwarder.KEYCODE_VOICE_ASSIST))
        assertEquals("快捷助手(219)", MediaKeyForwarder.label(MediaKeyForwarder.KEYCODE_ASSIST))
        assertEquals("接听电话(5)", MediaKeyForwarder.label(MediaKeyForwarder.KEYCODE_CALL))
        assertEquals("挂断电话(6)", MediaKeyForwarder.label(MediaKeyForwarder.KEYCODE_ENDCALL))
        assertEquals("通话/耳机键(79)", MediaKeyForwarder.label(MediaKeyForwarder.KEYCODE_HEADSETHOOK))
    }

    @Test
    fun voiceAndCallKeysAreOptInAndCompleteUpIfDisabledMidPress() {
        val f = ready()
        // 默认不拦截语音键和通话键，避免抢占车机自带语音与蓝牙通话。
        for (code in listOf(
            MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
            MediaKeyForwarder.KEYCODE_ASSIST,
            MediaKeyForwarder.KEYCODE_CALL,
            MediaKeyForwarder.KEYCODE_ENDCALL,
            MediaKeyForwarder.KEYCODE_HEADSETHOOK,
        )) {
            assertFalse(f.onKey(code, down = true, repeatCount = 0, eventTime = 100L).handled, "默认不转发 $code")
        }

        // 开启语音键与通话键后照常转发按下与抬起。
        f.voiceKeysEnabled = true
        f.callKeysEnabled = true
        var t = 200L
        for (code in listOf(231, 219, 5, 6, 79)) {
            val down = f.onKey(code, down = true, repeatCount = 0, eventTime = ++t)
            val up = f.onKey(code, down = false, repeatCount = 0, eventTime = ++t)
            assertTrue(down.handled && up.handled, "开启后应转发 $code")
            assertEquals(listOf("下$code"), down.sent())
            assertEquals(listOf("上$code"), up.sent())
        }

        // 按下途中关闭开关时，匹配的抬起仍会补发，不卡键；之后的新按下不再转发。
        assertEquals(listOf("下231"), f.onKey(231, down = true, repeatCount = 0, eventTime = ++t).sent())
        f.voiceKeysEnabled = false
        val release = f.onKey(231, down = false, repeatCount = 0, eventTime = ++t)
        assertTrue(release.handled)
        assertEquals(listOf("上231"), release.sent())
        assertFalse(f.onKey(231, down = true, repeatCount = 0, eventTime = ++t).handled)

        // 单独关闭音乐键时，媒体命令和切歌键不再拦截，通话键仍可正常转发。
        f.mediaKeysEnabled = false
        assertFalse(f.onKey(87, down = true, repeatCount = 0, eventTime = ++t).handled)
        assertFalse(f.onCommand(Command.NEXT).handled)
        assertEquals(listOf("下5"), f.onKey(5, down = true, repeatCount = 0, eventTime = ++t).sent())
    }

    @Test
    fun bydPrivateSteeringKeysNormalizeAndDedupPairedVoiceEvents() {
        val f = ready().apply {
            voiceKeysEnabled = true
            callKeysEnabled = true
        }
        // 比亚迪长按语音键先发 328，0.5 秒后再发 312：应归一化为 231 且 1.5 秒内去重不双发。
        val down1 = f.onKey(MediaKeyForwarder.KEYCODE_BYD_CARPLAY_VOICE_LONG, down = true, repeatCount = 0, eventTime = 1_000L)
        assertTrue(down1.handled)
        assertEquals(listOf("下231"), down1.sent())
        val up1 = f.onKey(MediaKeyForwarder.KEYCODE_BYD_CARPLAY_VOICE_LONG, down = false, repeatCount = 0, eventTime = 1_100L)
        assertEquals(listOf("上231"), up1.sent())

        val pairedDup = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE_LONG, down = true, repeatCount = 0, eventTime = 1_500L)
        assertTrue(pairedDup.handled)
        assertEquals(emptyList(), pairedDup.sent(), "1.5 秒内的配对语音键不应重复发送")

        // 超过 1.5 秒后的新按键恢复正常转发。
        val nextPress = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 3_000L)
        assertEquals(listOf("下231"), nextPress.sent())
        f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 3_100L)

        // 比亚迪接听键(313) -> CALL(5)，挂断广播(314 / 309) -> ENDCALL(6)。
        assertEquals(listOf("下5"), f.onKey(MediaKeyForwarder.KEYCODE_BYD_DIAL_ANSWER, true, 0, 4_000L).sent())
        assertEquals(listOf("上5"), f.onKey(MediaKeyForwarder.KEYCODE_BYD_DIAL_ANSWER, false, 0, 4_100L).sent())
        assertEquals(listOf("下6", "上6"), f.onSyntheticPress(MediaKeyForwarder.KEYCODE_BYD_HANG_UP).sent())
        assertEquals(listOf("下6", "上6"), f.onSyntheticPress(MediaKeyForwarder.KEYCODE_BYD_MULTIPLEXING).sent())
    }

    @Test
    fun blockCarVoiceDuringProjectionConsumesAllVoicePressesWhenProjecting() {
        val f = ready().apply {
            voiceKeysEnabled = true
            doublePressVoice = true
            blockCarVoiceDuringProjection = true
        }
        // 双击模式下首次按下语音键：不发给手机，但必须吃掉（handled=true），且日志明确标记「已屏蔽原车语音」、不安排放行小迪。
        val firstDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_000L)
        assertTrue(firstDown.handled)
        assertFalse(firstDown.deferredVoiceTrigger)
        assertEquals(0, firstDown.singleVoicePendingRawKey)
        assertEquals(emptyList(), firstDown.sent())
        assertTrue(firstDown.note?.contains("已屏蔽原车语音") == true)
        val firstUp = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_080L)
        assertTrue(firstUp.handled)
        assertEquals(emptyList(), firstUp.sent())
        assertTrue(firstUp.note?.contains("已屏蔽原车语音") == true)

        // 第二次按下仍在双击窗口内：命中双击唤醒手机语音助手，且同样吃掉物理事件不唤醒原车语音。
        val secondDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_300L)
        assertTrue(secondDown.handled)
        assertTrue(secondDown.deferredVoiceTrigger)
        assertEquals(0, secondDown.singleVoicePendingRawKey)
        assertTrue(secondDown.note?.contains("已屏蔽原车语音") == true)
        val secondUp = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_380L)
        assertTrue(secondUp.handled)
        assertEquals(emptyList(), secondUp.sent())

        // 仅长按模式下的短按：同样吃掉（handled=true），不交还车机唤醒「你好小迪」。
        f.doublePressVoice = false
        f.voiceLongPressOnly = true
        val shortDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 5_000L)
        assertTrue(shortDown.handled)
        assertEquals(emptyList(), shortDown.sent())
        assertTrue(shortDown.note?.contains("已屏蔽原车语音") == true)
        val shortUp = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 5_100L)
        assertTrue(shortUp.handled)
        assertEquals(emptyList(), shortUp.sent())

        // 退出投屏（ready = false）后不拦截原车语音。
        f.ready = false
        val idleDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 9_000L)
        assertFalse(idleDown.handled)
        assertEquals(emptyList(), idleDown.sent())
    }

    @Test
    fun togglingBlockCarVoiceMidHoldNeverCreatesOrphanDownOrUp() {
        val f = ready().apply {
            voiceKeysEnabled = false
            blockCarVoiceDuringProjection = true
        }
        // DOWN 被屏蔽吃掉，中途关掉屏蔽开关或退出投屏，配对 UP 必须同样吃掉（无孤立 UP 泄漏给车机）。
        assertTrue(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_000L).handled)
        f.blockCarVoiceDuringProjection = false
        f.ready = false
        assertTrue(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_100L).handled)

        // 反之：DOWN 放行给车机，中途打开屏蔽开关，配对 UP 必须继续放行给车机（无孤立 DOWN 卡死车机）。
        f.ready = true
        f.blockCarVoiceDuringProjection = false
        assertFalse(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 2_000L).handled)
        f.blockCarVoiceDuringProjection = true
        assertFalse(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 2_100L).handled)
    }

    @Test
    fun phoneVoice505ActiveBlocksVoiceKeysAndCancelsSingleTapPassThrough() {
        // 回归 [P1-5]：手机 505 语音助手已唤醒时，方向盘语音键必须拦截，不能同时放行原车小迪。
        val f = ready().apply {
            voiceKeysEnabled = true
            doublePressVoice = true
            blockCarVoiceDuringProjection = false
            phoneVoiceActive = true
        }
        val down = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_000L)
        assertTrue(down.handled)
        assertEquals(emptyList(), down.sent())
        assertFalse(down.deferredVoiceTrigger)
        assertTrue(down.note.orEmpty().contains("505 语音已唤醒"), down.note)

        val up = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_060L)
        assertTrue(up.handled)
        assertEquals(emptyList(), up.sent())

        // 语音键未开启转发时，505 已唤醒同样吃键防止重复唤醒原车小迪。
        val notForwarding = ready().apply {
            voiceKeysEnabled = false
            phoneVoiceActive = true
        }
        val blocked = notForwarding.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 2_000L)
        assertTrue(blocked.handled)
        assertEquals(emptyList(), blocked.sent())
        assertTrue(blocked.note.orEmpty().contains("505 语音已唤醒"), blocked.note)
    }

    @Test
    fun doubleTapVoicePassesSingleTapToXiaoDiAndTriggersOnSecondTapWithin550ms() {
        val f = ready().apply {
            voiceKeysEnabled = true
            doublePressVoice = true
            blockCarVoiceDuringProjection = false
        }
        // 单击：DOWN 与 UP 都不拦截（handled=false），交给原车小迪，且不安排模拟放行。
        val firstDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_000L)
        assertFalse(firstDown.handled)
        assertFalse(firstDown.deferredVoiceTrigger)
        assertEquals(0, firstDown.singleVoicePendingRawKey)
        assertFalse(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_060L).handled)

        // 超过 550ms 的慢按：仍视为新首击，不拦截不触发。
        val slowDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 1_700L)
        assertFalse(slowDown.handled)
        assertFalse(slowDown.deferredVoiceTrigger)
        assertFalse(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 1_750L).handled)

        // 480ms 内第 2 下（在 550ms 窗口内）：命中双击、拦截并触发 Type 2。
        val hitDown = f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = true, repeatCount = 0, eventTime = 2_180L)
        assertTrue(hitDown.handled)
        assertTrue(hitDown.deferredVoiceTrigger)
        assertTrue(f.onKey(MediaKeyForwarder.KEYCODE_BYD_VOICE, down = false, repeatCount = 0, eventTime = 2_230L).handled)
    }
}
