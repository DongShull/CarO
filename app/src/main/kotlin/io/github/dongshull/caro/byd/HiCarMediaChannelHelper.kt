package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.input.MediaKeys
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.core.session.SessionEvent
import io.github.dongshull.caro.platform.media.MediaKeyForwarder

/**
 * 华为 HiCar 509（物理快捷键）、555（媒体控制）、556（媒体播放状态及支持的播控指令）
 * 共享键码翻译表与 556/515 对照格式化工具（纯 Kotlin，供有线/无线控制器共用）。
 *
 * 【509 键码一对一翻译表（方向盘键 → HiCar 509 KEYCODE）】
 * 来源：docs/huawei-hicar/02-types-2-509.md（华为官方 physical-shortcut-key-0000001153290432）
 * 1. KEYCODE_BACK (4) -> "BACK"（返回）
 * 2. KEYCODE_CALL (5) / KEYCODE_BYD_DIAL_ANSWER (313) / KEYCODE_HEADSETHOOK (79) -> "TEL"（打开联系人/电话）
 * 3. KEYCODE_MEDIA_PLAY_PAUSE (85) / KEYCODE_BYD_PLAY_PAUSE (353) / KEYCODE_BYD_PLAY_PAUSE_DILINK3 (331)
 *    / KEYCODE_MEDIA_PLAY (126) / KEYCODE_MEDIA_PAUSE (127) -> "MEDIA"（打开上次使用的音乐应用）
 * 4. 导航快捷键（标准 KEYCODE_NAVIGATE_NEXT / 厂商导航键，比亚迪方向盘暂无独立物理导航键码）-> "NAVIGATION"（打开上次使用的地图应用）
 *
 * 【555 媒体控制一对一翻译表（方向盘媒体键 → HiCar 555 command）】
 * 来源：华为开发者联盟《HUAWEI HiCar SDK API 参考 - 媒体控制指令》（DATA_TYPE_MEDIA_CONTROL=555）
 * 1. KEYCODE_MEDIA_NEXT (87) -> "playNext"
 * 2. KEYCODE_MEDIA_PREVIOUS (88) -> "playPrevious"
 * 3. KEYCODE_MEDIA_PLAY (126) -> "play"
 * 4. KEYCODE_MEDIA_PAUSE (127) -> "pause"
 * 5. KEYCODE_MEDIA_PLAY_PAUSE (85) -> 结合最近 515 播放态：playing==true -> "pause"，否则 -> "play"
 */
internal object HiCarMediaChannelHelper {
    data class Last515Snapshot(
        val title: String? = null,
        val artist: String? = null,
        val rawStatus: Int? = null,
        val playing: Boolean = false,
    ) {
        fun describe(): String =
            "515(Name=${title ?: "-"}, Artist=${artist ?: "-"}, Status=${rawStatus ?: "absent"}, playing=$playing)"
    }

    fun sendNavigationKey(
        source: String,
        keyCode: Int,
        virtual: (Int) -> List<SessionOutput>?,
        input: (HiSightInput) -> List<SessionOutput>,
    ): List<SessionOutput> {
        val action = mapKeyCodeTo550Action(keyCode) ?: return emptyList()
        val packet = virtual(action)
        val outputs = packet ?: listOf(HiSightInput.Key.Action.DOWN, HiSightInput.Key.Action.UP).flatMap {
            MediaKeys.sendNow(source, HiSightInput.Key(it, keyCode, 0), input)
        }
        val channel = when {
            packet != null -> "550 module=1 type=10 payload=0000000$action 已提交"
            outputs.isNotEmpty() -> "UIBC DOWN/UP 已提交"
            else -> "UIBC 未立即写出"
        }
        val raw = "$source keyCode=$keyCode"
        val translated = "action=$action ${virtualKeyActionLabel(action)}"
        Log.i("CarO-Keys", "$raw → $translated → $channel")
        HiCarCapabilityRegistry.update(
            550, HiCarCapabilityRegistry.Availability.WAITING, "$raw → $translated → $channel",
            missingSignal = "手机执行结果待确认", stepRaw = raw, stepTranslated = translated,
            stepSend = channel, stepAck = "未确认手机执行结果",
        )
        return outputs
    }

    /** 方向盘/系统返回与主页键 → 550 VIRTUAL_KEY_EVENT 官方动作码（0=Back / 1=Home）；无对应返回 null。 */
    fun mapKeyCodeTo550Action(resolvedKeyCode: Int): Int? = when (resolvedKeyCode) {
        MediaKeyForwarder.KEYCODE_BACK -> 0
        MediaKeyForwarder.KEYCODE_HOME -> 1
        else -> null
    }

    /** 550 VIRTUAL_KEY_EVENT 动作码中文/英文标签（HiCarConst：0=Back / 1=Home / 2=Recent / 3=QuickSetting）。 */
    fun virtualKeyActionLabel(actionCode: Int): String = when (actionCode) {
        0 -> "Back(返回)"
        1 -> "Home(主页)"
        2 -> "Recent(多任务)"
        3 -> "QuickSetting(快捷设置)"
        else -> "未知($actionCode)"
    }

    /** 方向盘键码（原始或归一化后）→ 509 官方 KEYCODE 字符串；无对应返回 null。 */
    fun mapWheelKeyTo509(rawKeyCode: Int, resolvedKeyCode: Int): String? {
        return when (resolvedKeyCode) {
            MediaKeyForwarder.KEYCODE_BACK -> "BACK"
            MediaKeyForwarder.KEYCODE_CALL,
            MediaKeyForwarder.KEYCODE_HEADSETHOOK,
            -> "TEL"
            MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE,
            MediaKeyForwarder.KEYCODE_MEDIA_PLAY,
            MediaKeyForwarder.KEYCODE_MEDIA_PAUSE,
            -> "MEDIA"
            else -> when (rawKeyCode) {
                MediaKeyForwarder.KEYCODE_BYD_DIAL_ANSWER -> "TEL"
                MediaKeyForwarder.KEYCODE_BYD_PLAY_PAUSE,
                MediaKeyForwarder.KEYCODE_BYD_PLAY_PAUSE_DILINK3,
                -> "MEDIA"
                else -> null
            }
        }
    }

    /** 方向盘媒体键（归一化后）→ 555 官方 command 字符串；无对应返回 null。 */
    fun mapWheelKeyTo555Command(resolvedKeyCode: Int, last515Playing: Boolean): String? = when (resolvedKeyCode) {
        MediaKeyForwarder.KEYCODE_MEDIA_NEXT -> "playNext"
        MediaKeyForwarder.KEYCODE_MEDIA_PREVIOUS -> "playPrevious"
        MediaKeyForwarder.KEYCODE_MEDIA_PLAY -> "play"
        MediaKeyForwarder.KEYCODE_MEDIA_PAUSE -> "pause"
        MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE -> if (last515Playing) "pause" else "play"
        else -> null
    }

    fun loopModeLabel(loopMode: Int?): String = when (loopMode) {
        0 -> "0(顺序播放)"
        1 -> "1(单曲循环)"
        2 -> "2(列表循环)"
        3 -> "3(随机播放)"
        4 -> "4(自定义播放)"
        null -> "absent"
        else -> "$loopMode(未知)"
    }

    fun format556Summary(event: SessionEvent.MediaPlaybackStateReceived): String {
        fun b(v: Boolean?): String = v?.toString() ?: "absent"
        return "validCommands(prev=${b(event.isCanPlayPrevious)},next=${b(event.isCanPlayNext)}," +
            "play=${b(event.isCanPlay)},loop=${b(event.isCanLoopMode)},favor=${b(event.isCanFavor)},seek=${b(event.isCanSeek)}) " +
            "playbackState(loopMode=${loopModeLabel(event.loopMode)},isFavorite=${b(event.isFavorite)})"
    }
}
