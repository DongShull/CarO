package com.shilapi.xcertplay.hud

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.text.format.DateFormat
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.VehicleNavigationGuidance
import org.caro.receiver.vehicle.api.VehicleNavigationManeuver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal enum class BydAmapAdapter(val packageName: String, val needsFormattedText: Boolean) {
    BYD("com.byd.amapservice", needsFormattedText = false),
    DILINK3("com.example.amapservice", needsFormattedText = true);

    companion object {
        fun find(installed: (String) -> Boolean): BydAmapAdapter? = entries.firstOrNull { installed(it.packageName) }
    }
}

internal data class BydClusterFrame(
    val icon: Int,
    val roundaboutExit: Int,
    val distanceMeters: Int,
    val road: String = "",
    val routeRemainingMeters: Int = -1,
    val routeRemainingSeconds: Int = -1,
) {
    companion object {
        private const val LEFT = 2
        private const val RIGHT = 3
        private const val SLIGHT_LEFT = 4
        private const val SLIGHT_RIGHT = 5
        private const val SHARP_LEFT = 6
        private const val SHARP_RIGHT = 7
        private const val U_TURN_LEFT = 8
        private const val STRAIGHT = 9
        private const val ROUNDABOUT_ENTER = 11
        private const val ROUNDABOUT_EXIT = 12
        private const val DESTINATION = 15
        private const val ROUNDABOUT_ENTER_CLOCKWISE = 17
        private const val ROUNDABOUT_EXIT_CLOCKWISE = 18
        private const val U_TURN_RIGHT = 19

        fun from(guidance: VehicleNavigationGuidance): BydClusterFrame {
            val leftHandTraffic = guidance.leftHandTraffic
            val distance = guidance.distanceMeters.coerceAtLeast(0)
            val road = guidance.road
            val remainingMeters = guidance.remainingMeters?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: -1
            val remainingSeconds = guidance.remainingSeconds?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: -1
            val icon: Int
            var roundaboutExit = 0
            when (guidance.maneuver) {
                VehicleNavigationManeuver.LEFT -> icon = LEFT
                VehicleNavigationManeuver.RIGHT -> icon = RIGHT
                VehicleNavigationManeuver.SHARP_LEFT -> icon = SHARP_LEFT
                VehicleNavigationManeuver.SHARP_RIGHT -> icon = SHARP_RIGHT
                VehicleNavigationManeuver.SLIGHT_LEFT -> icon = SLIGHT_LEFT
                VehicleNavigationManeuver.SLIGHT_RIGHT -> icon = SLIGHT_RIGHT
                VehicleNavigationManeuver.U_TURN_LEFT -> icon = U_TURN_LEFT
                VehicleNavigationManeuver.U_TURN_RIGHT -> icon = U_TURN_RIGHT
                VehicleNavigationManeuver.ROUNDABOUT -> {
                    icon = if (leftHandTraffic) ROUNDABOUT_ENTER_CLOCKWISE else ROUNDABOUT_ENTER
                    roundaboutExit = guidance.roundaboutExit
                }
                VehicleNavigationManeuver.ROUNDABOUT_ENTER ->
                    icon = if (leftHandTraffic) ROUNDABOUT_ENTER_CLOCKWISE else ROUNDABOUT_ENTER
                VehicleNavigationManeuver.ROUNDABOUT_EXIT ->
                    icon = if (leftHandTraffic) ROUNDABOUT_EXIT_CLOCKWISE else ROUNDABOUT_EXIT
                VehicleNavigationManeuver.DESTINATION -> icon = DESTINATION
                VehicleNavigationManeuver.STRAIGHT -> icon = STRAIGHT
                else -> icon = 0
            }
            return BydClusterFrame(icon, roundaboutExit, distance, road, remainingMeters, remainingSeconds)
        }
    }
}

/**
 * 比亚迪原车仪表盘导航桥接（零 ADB，通过高德标准广播将导航路线箭头、距离、路名与剩余时间投射至仪表盘）。
 */
internal object BydClusterBridge {
    private const val TAG = "CarO-CarPlay-Cluster"
    private const val AMAP_ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND"
    private const val KEY_GUIDANCE = 10001
    private const val KEY_STATE = 10019
    private const val STATE_ENDED = 9
    private const val KEEPALIVE_TICKS = 5
    private const val FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000

    private val lock = Any()
    private val route = BydHudRouteState()
    private var context: Context? = null
    private var available = false
    private var adapter: BydAmapAdapter? = null
    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null
    private var senderTask: java.util.concurrent.ScheduledFuture<*>? = null
    private var lastSent: BydClusterFrame? = null
    private var ticksSinceSend = 0
    private var guidanceLogged = false

    fun initialize(appContext: Context) = synchronized(lock) {
        if (context != null) return@synchronized
        context = appContext.applicationContext
        adapter = BydAmapAdapter.find { pkg -> installed(appContext, pkg) }
        available = adapter != null
        adapter?.let {
            NavigationOutputLog.note(TAG, "cluster.adapter", "原车仪表适配服务已就绪：${it.packageName}")
        }
        if (available && senderTask == null) {
            val exec = scheduler ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "caro-byd-cluster").apply { isDaemon = true }
            }.also { scheduler = it }
            senderTask = exec.scheduleAtFixedRate(::tick, 1, 1, TimeUnit.SECONDS)
        }
    }

    fun onGuidance(guidance: VehicleNavigationGuidance?) = synchronized(lock) {
        if (!available) return@synchronized
        if (senderTask == null && scheduler != null) {
            senderTask = scheduler?.scheduleAtFixedRate(::tick, 1, 1, TimeUnit.SECONDS)
        }
        route.update(guidance)
        if (guidance == null) {
            if (lastSent != null) sendEndLocked()
        } else {
            sendCurrentLocked(force = false)
        }
    }

    fun clear() = synchronized(lock) {
        route.clear()
        if (available && lastSent != null) sendEndLocked()
        senderTask?.cancel(false)
        senderTask = null
    }

    private fun tick() = synchronized(lock) {
        if (lastSent != null && route.currentGuidance() == null) sendEndLocked()
        else if (++ticksSinceSend >= KEEPALIVE_TICKS) sendCurrentLocked(force = true)
    }

    private fun sendCurrentLocked(force: Boolean) {
        if (context?.let(BydOutputSettings::enabled) != true) {
            if (lastSent != null) sendEndLocked()
            return
        }
        val frame = route.currentGuidance()?.let(BydClusterFrame::from)
        if (frame == null) {
            if (lastSent != null) sendEndLocked()
            return
        }
        if (!force && frame == lastSent) return
        val intent = baseIntent(KEY_GUIDANCE).apply {
            putExtra("TYPE", 0)
            putExtra("EXTRA_STATE", 0)
            putExtra("EXTRA_IS_FOREGROUND", 0)
            putExtra("NEW_ICON", frame.icon)
            putExtra("ROUNG_ABOUT_NUM", frame.roundaboutExit)
            putExtra("SEG_REMAIN_DIS", frame.distanceMeters)
            putExtra("NEXT_ROAD_NAME", frame.road)
            putExtra("ROUTE_REMAIN_DIS", frame.routeRemainingMeters)
            putExtra("ROUTE_REMAIN_TIME", frame.routeRemainingSeconds)
            if (adapter?.needsFormattedText == true) putFormattedText(this, frame)
        }
        if (broadcastLocked(intent)) {
            lastSent = frame
            ticksSinceSend = 0
            if (!guidanceLogged) {
                guidanceLogged = true
                NavigationOutputLog.note(TAG, "cluster.guidance", "原车仪表已开始接收导航引导（${intent.`package` ?: "default"}）")
            }
        }
    }

    private fun sendEndLocked() {
        val intent = baseIntent(KEY_STATE).apply {
            putExtra("EXTRA_STATE", STATE_ENDED)
            putExtra("EXTRA_IS_FOREGROUND", 1)
            putExtra("NEW_ICON", -1)
            putExtra("SEG_REMAIN_DIS", -1)
            putExtra("NEXT_ROAD_NAME", "")
            putExtra("ROUTE_REMAIN_DIS", -1)
            putExtra("ROUTE_REMAIN_TIME", -1)
        }
        if (!broadcastLocked(intent)) return
        lastSent = null
        guidanceLogged = false
        NavigationOutputLog.note(TAG, "cluster.guidance", "原车仪表导航引导已结束")
    }

    private fun putFormattedText(intent: Intent, frame: BydClusterFrame) {
        formatDistance(frame.distanceMeters)?.let { intent.putExtra("SEG_REMAIN_DIS_AUTO", it) }
        formatDistance(frame.routeRemainingMeters)?.let { intent.putExtra("ROUTE_REMAIN_DIS_AUTO", it) }
        formatDuration(frame.routeRemainingSeconds)?.let { intent.putExtra("ROUTE_REMAIN_TIME_AUTO", it) }
        if (frame.routeRemainingSeconds >= 0) {
            val use24Hour = context?.let { DateFormat.is24HourFormat(it) } ?: true
            val fmt = SimpleDateFormat(if (use24Hour) "HH:mm" else "h:mm", Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
            val arrival = "预计${fmt.format(Date(System.currentTimeMillis() + frame.routeRemainingSeconds * 1000L))}到达"
            intent.putExtra("ETA_TEXT", arrival)
        }
    }

    private fun formatDistance(meters: Int): String? = when {
        meters < 0 -> null
        meters < 1000 -> "$meters m"
        meters < 10_000 -> String.format(Locale.US, "%.1f km", meters / 1000.0)
        else -> "${meters / 1000} km"
    }

    private fun formatDuration(seconds: Int): String? {
        if (seconds < 0) return null
        val minutes = (seconds + 59) / 60
        return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${minutes % 60} min"
    }

    private fun installed(appContext: Context, packageName: String): Boolean = try {
        appContext.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun baseIntent(keyType: Int) = Intent(AMAP_ACTION).apply {
        setPackage(adapter?.packageName ?: BydAmapAdapter.BYD.packageName)
        addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND)
        putExtra("KEY_TYPE", keyType)
        putExtra("IS_BYD_MAP", true)
        putExtra("IS_BYD_BAIDU_MAP", false)
    }

    private fun broadcastLocked(intent: Intent): Boolean {
        val appContext = context ?: return false
        return try {
            appContext.sendBroadcast(intent)
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "原车仪表导航广播发送失败", error)
            false
        }
    }
}
