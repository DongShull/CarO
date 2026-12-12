package io.github.dongshull.caro.core.hisight

/** 连接中重新建议的画质目标，原有协商参数作为手机不支持建议时的回退。 */
data class VideoFormatTarget(val width: Int, val height: Int, val fps: Int, val dpi: Int, val gop: Int?) {
    // API 23 兼容：Kotlin 为 Int 字段生成的 Integer.hashCode(int) 是 API 24 才有的，
    // 这里手写与原生成结果等价的哈希，避免低版本车机触发 AnimalSniffer 签名缺失。
    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + fps
        result = 31 * result + dpi
        result = 31 * result + (gop ?: 0)
        return result
    }
}
