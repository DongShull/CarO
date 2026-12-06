package io.github.dongshull.caro.ext.carplay

import android.content.Context
import io.github.dongshull.caro.projection.api.ProjectionBackend
import io.github.dongshull.caro.projection.api.ProjectionExtensionProvider
import io.github.dongshull.caro.projection.api.ProjectionProtocol

/**
 * 通过 Java ServiceLoader 注册的可拔插 CarPlay 扩展提供器。
 * 宿主 `:app` 不直接引用本类；关闭构建开关或删除 `extensions/carplay/` 即可彻底切割。
 */
class OpenHcCarPlayExtensionProvider : ProjectionExtensionProvider {
    override val protocol: ProjectionProtocol = OpenHcCarPlayBackend.PROTOCOL

    override fun createBackend(hostContext: Any): ProjectionBackend {
        val context = requireNotNull(hostContext as? Context) { "CarPlay 扩展需要 Android Context" }
        return OpenHcCarPlayBackend(context)
    }
}
