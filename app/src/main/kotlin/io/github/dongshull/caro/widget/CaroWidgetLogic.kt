package io.github.dongshull.caro.widget

import io.github.dongshull.caro.settings.AppSettings

/**
 * 桌面小组件纯 JVM 状态拼装与协议切换规则（0.3.54 改进 3）：
 * 供 2×2 基础控制卡与 4×1 横条状态卡共用，并与改进 1 手动停止抑制联动。
 */
internal object CaroWidgetLogic {

    data class Snapshot(
        val statusTitle: String,
        val subtitle: String,
        val protocolBadge: String,
        val primaryButtonText: String,
        val isActive: Boolean,
        val isProjecting: Boolean,
        val userStopped: Boolean,
    )

    fun buildSnapshot(
        isActive: Boolean,
        isProjecting: Boolean,
        activeProtocolName: String?,
        protocolMode: String,
        hasCarPlayExtension: Boolean,
        userStopped: Boolean,
        liveFps: Int = 0,
    ): Snapshot {
        val badge = protocolBadgeLabel(protocolMode, activeProtocolName, hasCarPlayExtension)
        val proto = activeProtocolName?.takeIf { it.isNotBlank() } ?: badge
        return when {
            isProjecting -> Snapshot(
                statusTitle = "投屏中",
                subtitle = if (liveFps > 0) "$proto · ${liveFps}fps" else "$proto 已连接",
                protocolBadge = badge,
                primaryButtonText = "停止",
                isActive = true,
                isProjecting = true,
                userStopped = false,
            )
            isActive -> Snapshot(
                statusTitle = "连接中",
                subtitle = "$proto 等待手机接入",
                protocolBadge = badge,
                primaryButtonText = "停止",
                isActive = true,
                isProjecting = false,
                userStopped = false,
            )
            userStopped -> Snapshot(
                statusTitle = "已停止",
                subtitle = "已手动停止，点「连接」恢复",
                protocolBadge = badge,
                primaryButtonText = "连接",
                isActive = false,
                isProjecting = false,
                userStopped = true,
            )
            else -> Snapshot(
                statusTitle = "未连接",
                subtitle = "点击「连接」发起投屏",
                protocolBadge = badge,
                primaryButtonText = "连接",
                isActive = false,
                isProjecting = false,
                userStopped = false,
            )
        }
    }

    fun protocolBadgeLabel(
        protocolMode: String,
        activeProtocolName: String?,
        hasCarPlayExtension: Boolean,
    ): String {
        if (!activeProtocolName.isNullOrBlank()) return activeProtocolName
        if (!hasCarPlayExtension) return "HiCar"
        return when (protocolMode) {
            AppSettings.PROTOCOL_MODE_CARPLAY -> "CarPlay"
            AppSettings.DEFAULT_PROTOCOL_HICAR -> "HiCar"
            else -> "自动"
        }
    }

    fun nextProtocolMode(currentMode: String, hasCarPlayExtension: Boolean): String {
        if (!hasCarPlayExtension) return AppSettings.DEFAULT_PROTOCOL_HICAR
        return when (currentMode) {
            AppSettings.PROTOCOL_MODE_AUTO -> AppSettings.DEFAULT_PROTOCOL_HICAR
            AppSettings.DEFAULT_PROTOCOL_HICAR -> AppSettings.PROTOCOL_MODE_CARPLAY
            else -> AppSettings.PROTOCOL_MODE_AUTO
        }
    }
}
