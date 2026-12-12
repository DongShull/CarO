package io.github.dongshull.caro.core.hisight

/** 连接中重新建议的画质目标，原有协商参数作为手机不支持建议时的回退。 */
data class VideoFormatTarget(val width: Int, val height: Int, val fps: Int, val dpi: Int, val gop: Int?)
