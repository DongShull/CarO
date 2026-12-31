package org.caro.receiver.audio

import android.content.Context

/** 发布构建不记录音频数据。 */
object AudioCaptureFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, attemptId: Int): AudioCapture = AudioCapture.None
}
