package org.caro.receiver.platform.media

/** 平台转发器测试用的厂商键码样例（任意私有键码，验证平台只按数据表转发，不内置任何车型键码）。 */
internal object VendorKeyTestData {
    const val VOICE = 701
    const val VOICE_LONG = 702
    const val CARPLAY_VOICE = 703
    const val CARPLAY_VOICE_LONG = 704
    const val ANSWER = 705
    const val HANG_UP = 706
    const val MULTIPLEXING = 707
    const val PLAY_PAUSE_DILINK3 = 708
    const val PLAY_PAUSE = 709
    const val AUTO_MODE = 289
    const val AUTO_VIDEO = 294

    val labels: Map<Int, String> = mapOf(
        AUTO_MODE to "模式键",
        AUTO_VIDEO to "全景360键",
        VOICE to "厂商语音键",
        VOICE_LONG to "厂商语音键",
        CARPLAY_VOICE to "厂商语音键",
        CARPLAY_VOICE_LONG to "厂商语音键",
        ANSWER to "厂商接听键",
        HANG_UP to "厂商挂断键",
        MULTIPLEXING to "厂商挂断键",
        PLAY_PAUSE to "厂商播放键",
        PLAY_PAUSE_DILINK3 to "厂商播放键",
    )

    val keys: VendorKeyTable = VendorKeyTable(
        normalized = mapOf(
            VOICE to MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
            VOICE_LONG to MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
            CARPLAY_VOICE to MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
            CARPLAY_VOICE_LONG to MediaKeyForwarder.KEYCODE_VOICE_ASSIST,
            ANSWER to MediaKeyForwarder.KEYCODE_CALL,
            HANG_UP to MediaKeyForwarder.KEYCODE_ENDCALL,
            MULTIPLEXING to MediaKeyForwarder.KEYCODE_ENDCALL,
            PLAY_PAUSE to MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE,
            PLAY_PAUSE_DILINK3 to MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE,
        ),
        pairedVoiceKeys = setOf(VOICE, VOICE_LONG, CARPLAY_VOICE, CARPLAY_VOICE_LONG),
        pairedVoiceDedupeMillis = 1_500L,
        shortPressVoiceKeys = setOf(VOICE, CARPLAY_VOICE),
        passThroughKeys = setOf(AUTO_VIDEO),
        labels = labels,
        pairedVoiceDedupeNote = "厂商配对语音键去重，不重复转发",
        passThroughNote = "判定=全景放行、未消费、未发媒体键",
    )
}
