package com.shilapi.xcertplay.hud

/** 本次会话收到多少条路线引导帧（仅用于日志汇总，不做任何车型输出）。 */
internal class RouteGuidanceTally {
    private val lock = Any()
    private var updates = 0
    private var maneuvers = 0

    fun accept(messageId: Int, payload: ByteArray) = synchronized(lock) {
        when (messageId) {
            ROUTE_GUIDANCE_UPDATE -> updates++
            ROUTE_GUIDANCE_MANEUVER_UPDATE -> maneuvers++
        }
    }

    fun finish(navigationOutput: Boolean, receivers: List<String>): String = synchronized(lock) {
        val line = "本次导航引导统计：0x5201=$updates 0x5202=$maneuvers " +
            "开关=$navigationOutput 接收服务=${receivers.ifEmpty { listOf("无") }.joinToString(",")}"
        updates = 0
        maneuvers = 0
        line
    }

    private companion object {
        const val ROUTE_GUIDANCE_UPDATE = 0x5201
        const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202
    }
}
