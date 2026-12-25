package org.caro.receiver.platform.display

import android.content.Context
import android.view.View
import org.caro.receiver.projection.api.ProjectionInput
import org.caro.receiver.projection.api.MirrorSize
import org.caro.receiver.platform.media.VideoDecoder

/** 镜像悬浮窗承载的视频视图抽象：由 base/app 的 ProjectionView 实现，避免协议层反向依赖宿主。 */
interface MirrorVideoHost {
    /** 底层视图（悬浮窗 addView 用）。 */
    fun view(): View
    var onInput: ((ProjectionInput) -> Unit)?
    var immersive: Boolean
    var fullScreen: Boolean
    var mirrorSmallWindow: Boolean
    var unbufferedTouch: Boolean
    fun attachDecoder(decoder: VideoDecoder?)
    fun setVideoSize(width: Int, height: Int)
    fun resetTouches()
    fun applyMirrorSurfaceSize(fixedSize: MirrorSize?, reason: String)
}

/** 悬浮窗视频视图工厂（宿主注入）。 */
fun interface MirrorVideoHostFactory {
    fun create(context: Context): MirrorVideoHost
}
