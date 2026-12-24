package org.caro.receiver.platform.vehicleui

import android.content.Context

/**
 * 底座协议层记录车型诊断指标的统一入口：不点名任何车型，由编入的车型 UI 插件落地
 * （例如车型自己的诊断结果日志/偏好文件，保持原日志 tag 与偏好文件名不变）；无插件时静默忽略。
 */
object VehicleMetricLog {
    fun record(context: Context, feature: String, result: String) {
        val app = context.applicationContext ?: context
        for (plugin in VehicleUiPlugins.all()) {
            runCatching { plugin.recordMetric(app, feature, result) }
        }
    }
}
