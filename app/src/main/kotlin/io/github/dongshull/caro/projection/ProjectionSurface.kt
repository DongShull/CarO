package io.github.dongshull.caro.projection

import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.dongshull.caro.core.hisight.HiSightInput
import io.github.dongshull.caro.platform.media.VideoDecoder

/**
 * [ProjectionView] 的 Compose 包装：显示 [decoder] 的画面（或通过 [onSurfaceChanged] 把 Surface 直接交给
 * 扩展协议后端渲染），触摸换算后交给 [onInput]（主线程）。
 * [videoWidth]、[videoHeight] 来自解码器的 onVideoSizeChanged，0 表示还不知道（画面先铺满、触摸先不发）。
 * [touchResetKey] 每变一次，就调一次 [ProjectionView.resetTouches]（发送端报告触摸状态对不上时）。
 * 离开组合时解绑解码器或回调 null Surface；解码器本身由调用方创建和关闭。
 */
@Composable
fun ProjectionSurface(
    decoder: VideoDecoder?,
    videoWidth: Int,
    videoHeight: Int,
    onInput: (HiSightInput) -> Unit,
    modifier: Modifier = Modifier,
    immersive: Boolean = true,
    fullScreen: Boolean = true,
    mirrorSmallWindow: Boolean = false,
    touchResetKey: Int = 0,
    onSurfaceChanged: ((Surface?) -> Unit)? = null,
) {
    val latestOnInput by rememberUpdatedState(onInput)
    val latestOnSurfaceChanged by rememberUpdatedState(onSurfaceChanged)
    val externalListener = remember {
        ProjectionView.SurfaceListener { surface -> latestOnSurfaceChanged?.invoke(surface) }
    }
    // 已经处理过的 touchResetKey；第一次组合时的值不触发。
    val appliedReset = remember { intArrayOf(touchResetKey) }
    AndroidView(
        factory = { context -> ProjectionView(context).apply { this.onInput = { latestOnInput(it) } } },
        modifier = modifier,
        onRelease = { view ->
            view.attachDecoder(null)
            view.setSurfaceListener(null)
        },
        update = { view ->
            view.fullScreen = fullScreen
            view.immersive = immersive
            view.mirrorSmallWindow = mirrorSmallWindow
            view.unbufferedTouch = decoder != null
            view.setVideoSize(videoWidth, videoHeight)
            if (decoder != null) {
                view.attachDecoder(decoder)
            } else if (onSurfaceChanged != null) {
                view.setSurfaceListener(externalListener)
            } else {
                view.attachDecoder(null)
            }
            if (appliedReset[0] != touchResetKey) {
                appliedReset[0] = touchResetKey
                view.resetTouches()
            }
        },
    )
}
