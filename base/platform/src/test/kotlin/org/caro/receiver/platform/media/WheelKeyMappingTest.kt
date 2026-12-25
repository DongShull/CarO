package org.caro.receiver.platform.media

import org.caro.receiver.projection.api.ProjectionInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WheelKeyMappingTest {
    @Test fun autoVideoRebind() {
        MediaKeyForwarder.configureVendorLabels(VendorKeyTestData.labels)
        val f = MediaKeyForwarder().apply {
            vendorKeys = VendorKeyTestData.keys
            ready = true
            customBindings = mapOf(WheelAction.NEXT to WheelKey(294))
        }
        assertTrue(WheelKey(294).displayLabel().contains("全景360键"))
        assertEquals(87, f.onKey(294, true, 0, 1).keys.single().keyCode)
        assertTrue(f.onKey(294, false, 0, 2).handled)
    }

    @Test
    fun wheelKeyRoundTripsAndMatches() {
        val key = WheelKey(keyCode = 305, scanCode = 300, device = "simulate-keys")
        val parsed = WheelKey.parse(key.serialize())
        assertEquals(key, parsed)
        assertTrue(key.matches(305, 300, "simulate-keys"))
        assertFalse(key.matches(305, 301, "simulate-keys"))
        assertFalse(key.matches(305, 300, "other-device"))
        assertTrue(WheelKey(353).matches(353, 505, "simulate-keys"), "未记录扫描码与设备时按 keyCode 兜底匹配")
        assertNull(WheelKey.parse(""))
        assertNull(WheelKey.parse("not-a-number"))
    }

    @Test
    fun protectedKeysAreBlockedAndConflictsDetected() {
        assertTrue(WheelKeyPolicy.isProtectedKey(3, WheelAction.PLAY_PAUSE), "HOME 受保护")
        assertTrue(WheelKeyPolicy.isProtectedKey(24, WheelAction.NEXT), "音量+ 受保护")
        assertTrue(WheelKeyPolicy.isProtectedKey(25, WheelAction.PREVIOUS), "音量- 受保护")
        assertTrue(WheelKeyPolicy.isProtectedKey(26, WheelAction.VOICE_ASSIST), "电源键受保护")
        assertTrue(WheelKeyPolicy.isProtectedKey(4, WheelAction.PLAY_PAUSE), "非返回动作不能占 BACK")
        assertFalse(WheelKeyPolicy.isProtectedKey(4, WheelAction.NAV_BACK), "返回动作允许绑 BACK")
        assertFalse(WheelKeyPolicy.isProtectedKey(305, WheelAction.VOICE_ASSIST))

        val bound = WheelKey(305, 300, "simulate-keys")
        val map = mapOf(WheelAction.PLAY_PAUSE to bound)
        assertEquals(WheelAction.PLAY_PAUSE, WheelKeyPolicy.conflictFor(map, WheelAction.VOICE_ASSIST, bound))
        assertNull(WheelKeyPolicy.conflictFor(map, WheelAction.PLAY_PAUSE, bound))
    }

    @Test
    fun doubleVoiceDetectorTriggersOnlyOnQuickDoubleTap() {
        val detector = DoubleVoiceDetector(windowMillis = 600L, cooldownMillis = 1_500L)
        assertFalse(detector.onVoiceDown(1_000L), "第一下不触发")
        assertTrue(detector.onVoiceDown(1_350L), "350ms 内第二下命中双击")
        assertFalse(detector.onVoiceDown(1_600L), "冷却期内不重复触发")
        assertFalse(detector.onVoiceDown(3_200L), "冷却后重新计第一下")
        assertFalse(detector.onVoiceDown(4_000L), "超过 600ms 窗口不算双击")
        assertTrue(detector.onVoiceDown(4_300L), "以 4000ms 为首击，300ms 后再按命中双击")
    }

    @Test
    fun forwarderSupportsVendorPlayPauseCustomBindingsAndDoubleVoice() {
        val f = MediaKeyForwarder().apply {
            vendorKeys = VendorKeyTestData.keys
            ready = true
            mediaKeysEnabled = true
            voiceKeysEnabled = true
            callKeysEnabled = true
        }
        // 内置比亚迪 353 / 331 播放暂停键自动归一化为 KEYCODE_MEDIA_PLAY_PAUSE (85)
        val vendorPlay = f.onKey(VendorKeyTestData.PLAY_PAUSE, down = true, repeatCount = 0, eventTime = 100L)
        assertTrue(vendorPlay.handled)
        assertEquals(1, vendorPlay.keys.size)
        assertEquals(ProjectionInput.Key.Action.DOWN, vendorPlay.keys.single().action)
        assertEquals(MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE, vendorPlay.keys.single().keyCode)
        assertEquals(0L, vendorPlay.keys.single().metaState)
        val vendorPlayUp = f.onKey(VendorKeyTestData.PLAY_PAUSE, down = false, repeatCount = 0, eventTime = 150L)
        assertTrue(vendorPlayUp.handled)
        assertEquals(1, vendorPlayUp.keys.size)
        assertEquals(ProjectionInput.Key.Action.UP, vendorPlayUp.keys.single().action)
        assertEquals(MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE, vendorPlayUp.keys.single().keyCode)
        assertEquals(0L, vendorPlayUp.keys.single().metaState)

        // 自定义映射：将比亚迪 MODE 键 (305/300) 映射为下一首 (87)
        f.customBindings = mapOf(WheelAction.NEXT to WheelKey(305, 300, "simulate-keys"))
        val customDown = f.onKey(305, 300, "simulate-keys", down = true, repeatCount = 0, eventTime = 300L)
        assertTrue(customDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_MEDIA_NEXT, customDown.keys.single().keyCode)
        assertTrue(f.onKey(305, 300, "simulate-keys", down = false, repeatCount = 0, eventTime = 340L).handled)

        // 仅长按语音模式：忽略比亚迪短按语音 304，转发长按语音 312
        f.voiceLongPressOnly = true
        assertFalse(f.onKey(VendorKeyTestData.VOICE, down = true, repeatCount = 0, eventTime = 500L).handled)
        val longVoice = f.onKey(VendorKeyTestData.VOICE_LONG, down = true, repeatCount = 0, eventTime = 600L)
        assertTrue(longVoice.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_VOICE_ASSIST, longVoice.keys.single().keyCode)
        f.onKey(VendorKeyTestData.VOICE_LONG, down = false, repeatCount = 0, eventTime = 650L)

        // 双击语音模式（单击不拦截小迪 / 双击发 Type 2 唤小艺）：
        // 第 1 下不拦截（handled=false，哪怕无障碍与窗口同时间戳重复送入也不吞键），550ms 内第 2 下拦截并命中 deferredVoiceTrigger。
        f.voiceLongPressOnly = false
        f.doublePressVoice = true
        val tap1 = f.onKey(VendorKeyTestData.VOICE, down = true, repeatCount = 0, eventTime = 3_000L)
        assertFalse(tap1.handled, "单击第 1 下必须放行原车小迪")
        assertFalse(tap1.deferredVoiceTrigger)
        assertEquals(0, tap1.singleVoicePendingRawKey)
        val tap1DupWindow = f.onKey(VendorKeyTestData.VOICE, down = true, repeatCount = 0, eventTime = 3_000L)
        assertFalse(tap1DupWindow.handled, "双入口同时间戳首击也不得拦截原车小迪")
        assertFalse(f.onKey(VendorKeyTestData.VOICE, down = false, repeatCount = 0, eventTime = 3_050L).handled)
        val tap2 = f.onKey(VendorKeyTestData.VOICE, down = true, repeatCount = 0, eventTime = 3_420L)
        assertTrue(tap2.handled, "550ms 内第 2 下命中双击并拦截")
        assertTrue(tap2.deferredVoiceTrigger)
        assertEquals(0, tap2.singleVoicePendingRawKey)
        assertTrue(f.onKey(VendorKeyTestData.VOICE, down = false, repeatCount = 0, eventTime = 3_470L).handled)
    }

    @Test
    fun wheelNavBindingsRespectProjectionForegroundAndReleaseSymmetrically() {
        val f = MediaKeyForwarder().apply {
            ready = true
            mediaKeysEnabled = false
            voiceKeysEnabled = false
            callKeysEnabled = false
            navigationKeysActive = false
            customBindings = mapOf(
                WheelAction.NAV_BACK to WheelKey(289),
                WheelAction.NAV_HOME to WheelKey(305),
            )
        }
        assertEquals(WheelAction.NAV_HOME, WheelAction.fromId("nav_home"))
        assertTrue(WheelKeyPolicy.isProtectedKey(3, WheelAction.NAV_HOME), "系统 HOME 仍受保护防全局劫持")
        assertFalse(WheelKeyPolicy.isProtectedKey(305, WheelAction.NAV_HOME), "方向盘空闲物理键允许绑定返回主页")

        // 不在投屏画面前台时，方向盘导航键交还车机
        assertFalse(f.onKey(289, down = true, repeatCount = 0, eventTime = 100L).handled)
        assertFalse(f.onKey(305, down = true, repeatCount = 0, eventTime = 120L).handled)

        // 进入投屏画面前台后，返回键和主页键正常拦截并输出标准 BACK / HOME 键码
        f.navigationKeysActive = true
        val backDown = f.onKey(289, down = true, repeatCount = 0, eventTime = 200L)
        assertTrue(backDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_BACK, backDown.keys.single().keyCode)
        assertTrue(f.onKey(289, down = false, repeatCount = 0, eventTime = 240L).handled)

        // 融合主页按下后立刻切回融合网格（navigationKeysActive 随即变 false），松手 UP 仍必须对称吃掉
        val homeDown = f.onKey(305, down = true, repeatCount = 0, eventTime = 300L)
        assertTrue(homeDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_HOME, homeDown.keys.single().keyCode)
        f.navigationKeysActive = false
        val homeUp = f.onKey(305, down = false, repeatCount = 0, eventTime = 340L)
        assertTrue(homeUp.handled, "按下已被拦截时，即使立刻离屏，配对抬起也必须对称消费")
        assertEquals(ProjectionInput.Key.Action.UP, homeUp.keys.single().action)
        assertEquals(MediaKeyForwarder.KEYCODE_HOME, homeUp.keys.single().keyCode)
        // 再次按下则已交还车机
        assertFalse(f.onKey(305, down = true, repeatCount = 0, eventTime = 400L).handled)
    }

    @Test
    fun presetsMatchAndDropToCustomOnAnyOverride() {
        for (preset in WheelKeyPreset.BASE_PRESETS) {
            assertEquals(preset, WheelKeyPreset.fromId(preset.id))
            assertEquals(preset, WheelKeyPreset.match(preset.config), "预设 ${preset.id} 必须匹配自身快照")
            for ((action, key) in preset.config.customBindings) {
                assertFalse(
                    WheelKeyPolicy.isProtectedKey(key.keyCode, action),
                    "预设 ${preset.id} 的绑定 $action -> $key 不得触犯系统保护键规则",
                )
                assertFalse(
                    key.keyCode == MediaKeyForwarder.KEYCODE_BACK,
                    "预设 ${preset.id} 不得默认劫持车机系统返回键 KEYCODE_BACK(4)",
                )
            }
        }
        val tweakedSwitch = WheelKeyPreset.PHONE_FIRST.config.copy(callKeysEnabled = false)
        assertNull(WheelKeyPreset.match(tweakedSwitch), "修改任一开关后应自动识别为自定义")
        val relearnedKey = WheelKeyPreset.PHONE_FIRST.config.copy(
            customBindings = WheelKeyPreset.PHONE_FIRST.config.customBindings + (WheelAction.NAV_HOME to WheelKey(305)),
        )
        assertNull(WheelKeyPreset.match(relearnedKey), "重学自定义按键后应自动识别为自定义")
    }

    @Test
    fun extendedNavAnd509ShortcutActionsRespectActiveStateAndUnmappedAutoModePassesThrough() {
        MediaKeyForwarder.configureVendorLabels(VendorKeyTestData.labels)
        val f = MediaKeyForwarder().apply {
            vendorKeys = VendorKeyTestData.keys
            ready = true
            mediaKeysEnabled = true
            voiceKeysEnabled = true
            callKeysEnabled = true
            navigationKeysActive = true
            shortcutKeysActive = false
        }
        // 未自定义绑定时，模式键 289 默认放行不写死拦截
        assertFalse(f.onKey(VendorKeyTestData.AUTO_MODE, down = true, repeatCount = 0, eventTime = 10L).handled)
        assertTrue(WheelKey(VendorKeyTestData.AUTO_MODE).displayLabel().contains("模式键"))

        // APP_SWITCH(187) 仅允许绑定给多任务 NAV_RECENT
        assertFalse(WheelKeyPolicy.isProtectedKey(MediaKeyForwarder.KEYCODE_APP_SWITCH, WheelAction.NAV_RECENT))
        assertTrue(WheelKeyPolicy.isProtectedKey(MediaKeyForwarder.KEYCODE_APP_SWITCH, WheelAction.PLAY_PAUSE))

        // 绑定 550 多任务 / 快捷设置 与 509 地图直达
        f.customBindings = mapOf(
            WheelAction.NAV_RECENT to WheelKey(301),
            WheelAction.NAV_QUICK_SETTINGS to WheelKey(302),
            WheelAction.SHORTCUT_NAV to WheelKey(303),
            WheelAction.FAST_FORWARD to WheelKey(306),
        )
        val recentDown = f.onKey(301, down = true, repeatCount = 0, eventTime = 100L)
        assertTrue(recentDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_APP_SWITCH, recentDown.keys.single().keyCode)
        assertTrue(f.onKey(301, down = false, repeatCount = 0, eventTime = 120L).handled)

        val quickDown = f.onKey(302, down = true, repeatCount = 0, eventTime = 150L)
        assertTrue(quickDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_QUICK_SETTINGS, quickDown.keys.single().keyCode)
        assertTrue(f.onKey(302, down = false, repeatCount = 0, eventTime = 170L).handled)

        val ffDown = f.onKey(306, down = true, repeatCount = 0, eventTime = 180L)
        assertTrue(ffDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_MEDIA_FAST_FORWARD, ffDown.keys.single().keyCode)
        assertTrue(f.onKey(306, down = false, repeatCount = 0, eventTime = 190L).handled)

        // shortcutKeysActive = false（如在设置页或车机其他应用）时不拦截 509 直达键
        assertFalse(f.onKey(303, down = true, repeatCount = 0, eventTime = 200L).handled)

        // 进入 CarO 前台后拦截，按下后即便切离前台，配对抬起仍对称吃掉
        f.shortcutKeysActive = true
        val navShortcutDown = f.onKey(303, down = true, repeatCount = 0, eventTime = 250L)
        assertTrue(navShortcutDown.handled)
        assertEquals(MediaKeyForwarder.KEYCODE_SHORTCUT_NAV, navShortcutDown.keys.single().keyCode)
        f.shortcutKeysActive = false
        val navShortcutUp = f.onKey(303, down = false, repeatCount = 0, eventTime = 280L)
        assertTrue(navShortcutUp.handled)
        assertEquals(ProjectionInput.Key.Action.UP, navShortcutUp.keys.single().action)
        assertEquals(MediaKeyForwarder.KEYCODE_SHORTCUT_NAV, navShortcutUp.keys.single().keyCode)
    }
}
