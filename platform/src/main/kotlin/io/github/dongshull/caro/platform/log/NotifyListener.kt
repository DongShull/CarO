package io.github.dongshull.caro.platform.log

/** 隔离外部事件回调，避免异常中断系统回调或资源清理。 */
internal inline fun notifyListener(tag: String, notify: () -> Unit) {
    try {
        notify()
    } catch (e: Exception) {
        Log.w(tag, "事件监听器回调失败", e)
    }
}
