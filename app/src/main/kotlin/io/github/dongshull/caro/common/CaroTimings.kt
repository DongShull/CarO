package io.github.dongshull.caro.common

/**
 * CarO 应用层毫秒级时长常量统一定义中心（改进 2）：
 * 按「重试间隔 / 超时上限 / 轮询周期」三大类别集中管理，消除散落在各控制器中的魔法数字。
 */
internal object CaroTimings {

    /** 重试间隔与退避窗口（毫秒）。 */
    object Retries {
        const val ADB_APPROVAL_POLL_MS = 2_000L
        const val BYD_YIELD_FAILURE_BACKOFF_MS = 30_000L
        const val BYD_CLUSTER_SONG_BACKOFF_MS = 30_000L
        const val RECONNECT_COOLDOWN_MS = 60_000L
        const val SILENT_RETRY_DELAY_MS = 65_000L
        const val CAR_HOTSPOT_RETRY_MS = 15_000L
        const val SCAN_PAUSE_RETRY_MS = 30_000L
        const val ADB_REKEY_COOLDOWN_MS = 30_000L
    }

    /** 连接、握手、命令与切换超时上限（毫秒）。 */
    object Timeouts {
        const val ADB_CONNECT_MS = 2_000
        const val ADB_HANDSHAKE_MS = 8_000
        const val ADB_OFFER_WAIT_MS = 3_000
        const val ADB_APPROVAL_MS = 60_000
        const val ADB_COMMAND_MS = 20_000
        const val PROTOCOL_SWITCH_WAIT_MS = 5_000L
        const val BROADCAST_HOLD_LIMIT_MS = 7_500L
        const val KEY_LEARNING_TIMEOUT_MS = 10_000L
        const val BLUETOOTH_SETTLE_MS = 2_500L
        const val SURFACE_WAIT_MS = 3_500L
        const val WIRED_STOP_TIMEOUT_MS = 15_000L
    }

    /** 定时轮询与状态节流周期（毫秒）。 */
    object Polls {
        const val PANORAMA_QUERY_INTERVAL_MS = 1_000L
        const val MULTI_DEVICE_IDLE_POLL_MS = 250L
        const val SILENT_A11Y_WAIT_POLL_MS = 500L
        const val SILENT_SETTLE_POLL_MS = 250L
        const val PROTOCOL_SWITCH_POLL_MS = 150L
        const val BYD_CALL_POPUP_HEARTBEAT_MS = 2_000L
        const val REPLUG_GATE_POLL_MS = 2_000L
        const val QR_COUNTDOWN_TICK_MS = 1_000L
    }
}
