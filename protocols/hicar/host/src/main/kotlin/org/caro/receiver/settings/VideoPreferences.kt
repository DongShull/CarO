package org.caro.receiver.settings

import android.content.Context
import androidx.core.content.edit
import org.caro.receiver.platform.media.VideoDecoder

/**
 * 画面相关的调试设置（单独一个 SharedPreferences 文件）。改动在下一次连接时生效。任意线程可读写。
 */
class VideoPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * 调试：按屏幕刷新的节拍上屏（同一次刷新最多放一帧新画面，每帧最多晚一个刷新周期），默认开。
     * 关掉就是出帧立即上屏，用来在真机上对比上屏帧数和流畅感。
     */
    var framePacing: Boolean
        get() = prefs.getBoolean(KEY_FRAME_PACING, true)
        set(value) = prefs.edit { putBoolean(KEY_FRAME_PACING, value) }

    /**
     * 调试：视频抖动缓冲（扣一帧再按平滑节拍上屏，吸收手机发帧抖动），默认开。
     * 关掉就和之前一样解出一帧马上交给上屏节拍。下次连接生效。
     */
    var jitterBuffer: Boolean
        get() = prefs.getBoolean(KEY_JITTER_BUFFER, true)
        set(value) = prefs.edit { putBoolean(KEY_JITTER_BUFFER, value) }

    var smallWirelessBuffer: Boolean
        get() = prefs.getBoolean("small_wireless_rcvbuf", true)
        set(value) = prefs.edit { putBoolean("small_wireless_rcvbuf", value) }

    /** 下一次连接的解码器选项。 */
    fun decoderOptions(): VideoDecoder.Options =
        VideoDecoder.Options(framePacing = framePacing, jitterBuffer = jitterBuffer)

    private companion object {
        const val FILE = "caro-video"
        const val KEY_FRAME_PACING = "debug_frame_pacing"
        const val KEY_JITTER_BUFFER = "debug_jitter_buffer"
    }
}
