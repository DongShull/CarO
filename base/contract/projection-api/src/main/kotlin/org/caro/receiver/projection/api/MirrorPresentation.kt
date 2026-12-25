package org.caro.receiver.projection.api

/** 通用镜像窗口展示状态（只含尺寸/全屏/可切换/安全策略等中性字段）。 */
data class MirrorPresentation(
    val attempt: Int,
    val display: MirrorSize,
    val fullscreen: Boolean,
    val canToggle: Boolean,
    val secure: Boolean,
    val needsResolution: Boolean,
    val targetSurface: MirrorSize = display,
)
