package org.caro.receiver.ext.carplay

import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.caro.receiver.platform.log.Log
import org.caro.receiver.projection.api.ProjectionCallPhase
import org.caro.receiver.projection.api.ProjectionManeuver
import org.caro.receiver.projection.api.ProjectionMediaCard
import org.caro.receiver.projection.api.ProjectionNavigationGuidance
import org.caro.receiver.projection.api.ProjectionVehicleBridge
import org.caro.receiver.vehicle.api.VehicleNavigationManeuver

/**
 * CarPlay 协议指纹 → 宿主/车型中性输出：
 * - 把 iAP2 路线引导帧（0x5201/0x5202）解析成中性导航引导（仅在中性契约里交给车型输出）；
 * - 把 NowPlayingUpdate（0x5001）解析成中性媒体卡片；
 * - 把通话状态帧（0x4155）解析成中性通话阶段并供按键逻辑查询。
 * 本类不包含任何车型实现，generic 构建下宿主空实现会安全忽略。
 */
internal object CarPlayVehicleOutputs {
    const val ROUTE_GUIDANCE_UPDATE = 0x5201
    const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202
    const val NOW_PLAYING_UPDATE = 0x5001
    private const val CALL_STATE_UPDATE = 0x4155

    fun onFrame(frame: Iap2Frame) {
        when (frame.messageId) {
            CALL_STATE_UPDATE -> onCallStateFrame(frame)
            NOW_PLAYING_UPDATE -> onNowPlayingFrame(frame)
            ROUTE_GUIDANCE_UPDATE, ROUTE_GUIDANCE_MANEUVER_UPDATE -> onRouteFrame(frame)
        }
    }

    fun onSessionEnded(preserveTurnOverlay: Boolean = false) {
        synchronized(routeLock) { clearRoute() }
        synchronized(mediaLock) { mediaReset() }
        val shouldNotifyIdle = synchronized(callLock) {
            val had = currentCall != ProjectionCallPhase.IDLE || activeCalls.isNotEmpty()
            activeCalls.clear()
            currentCall = ProjectionCallPhase.IDLE
            had
        }
        ProjectionVehicleBridge.sink.onNavigationSessionEnded(preserveTurnOverlay)
        if (shouldNotifyIdle) ProjectionVehicleBridge.sink.onCallPhase(ProjectionCallPhase.IDLE)
    }

    fun currentCallPhase(): ProjectionCallPhase = synchronized(callLock) { currentCall }

    // ---------------------------------------------------------------- 通话阶段

    private val callLock = Any()
    private val activeCalls = LinkedHashMap<String, Int>()
    private var currentCall: ProjectionCallPhase = ProjectionCallPhase.IDLE

    private fun onCallStateFrame(frame: Iap2Frame) {
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return
        val status = runCatching { body.optionalU8(2) }.getOrNull() ?: return
        val remote = runCatching { body.optionalString(0) }.getOrNull()?.trim().orEmpty()
        val id = runCatching { body.optionalString(4) }.getOrNull()?.takeIf { it.isNotBlank() } ?: remote
        val nextPhase: ProjectionCallPhase
        synchronized(callLock) {
            if (status == 0 || status == 6) {
                activeCalls.remove(id)
            } else {
                activeCalls[id] = status
            }
            nextPhase = when {
                activeCalls.values.any { it == 2 } -> ProjectionCallPhase.RINGING
                activeCalls.values.any { it == 4 || it == 5 } -> ProjectionCallPhase.ACTIVE
                activeCalls.values.any { it == 1 || it == 3 } -> ProjectionCallPhase.DIALING
                else -> ProjectionCallPhase.IDLE
            }
            if (nextPhase == currentCall) return
            currentCall = nextPhase
        }
        Log.i("CarO-CarPlay-Call", "CarPlay 通话状态变更：${if (nextPhase == ProjectionCallPhase.IDLE) "空闲" else nextPhase.name}")
        ProjectionVehicleBridge.sink.onCallPhase(nextPhase)
    }

    // ---------------------------------------------------------------- 媒体卡片

    private val mediaLock = Any()
    private var mediaTitle: String? = null
    private var mediaArtist: String? = null
    private var mediaPlaying = false
    private var mediaLast: CarPlayClusterSong? = null

    private data class CarPlayClusterSong(val text: String, val playing: Boolean)

    private fun mediaReset() {
        mediaTitle = null
        mediaArtist = null
        mediaPlaying = false
        mediaLast = null
    }

    private fun onNowPlayingFrame(frame: Iap2Frame) {
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return
        synchronized(mediaLock) {
            runCatching { body.optionalGroup(0) }.getOrNull()?.let { item ->
                val nextTitle = runCatching { item.optionalString(1) }.getOrNull()
                if (nextTitle != null) {
                    mediaTitle = nextTitle
                    if (nextTitle.isBlank()) mediaArtist = null
                }
                if (nextTitle?.isBlank() != true) {
                    runCatching { item.optionalString(12) }.getOrNull()?.let { mediaArtist = it }
                }
            }
            runCatching { body.optionalGroup(1)?.optionalU8(0) }.getOrNull()?.let { status ->
                mediaPlaying = status == 1 || status == 3 || status == 4
            }
            val next = formatMediaText(mediaTitle, mediaArtist)?.let { CarPlayClusterSong(it, mediaPlaying) }
            if (next == mediaLast) return
            mediaLast = next
            ProjectionVehicleBridge.sink.onMediaCard(
                next?.let { ProjectionMediaCard(title = it.text, artist = null, playing = it.playing) },
            )
        }
    }

    private fun formatMediaText(title: String?, artist: String?): String? {
        val name = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val full = artist?.trim()?.takeIf { it.isNotEmpty() }?.let { "$name — $it" } ?: name
        var end = minOf(full.length, MEDIA_MAX_TEXT_BYTES / 2 + 2)
        while (full.substring(0, end).toByteArray(Charsets.UTF_16LE).size > MEDIA_MAX_TEXT_BYTES) {
            end--
            if (end > 0 && Character.isLowSurrogate(full[end])) end--
        }
        return full.substring(0, end)
    }

    private const val MEDIA_MAX_TEXT_BYTES = 255

    // ---------------------------------------------------------------- 导航引导

    private val routeLock = Any()
    private data class RouteManeuver(val type: Int, val drivingSide: Int, val afterRoad: String)

    private val maneuvers = mutableMapOf<Int, RouteManeuver>()
    private var routeActive = false
    private var activeIndex = -1
    private var distanceMeters = 0
    private var currentRoad = ""
    private var arrivalEpochSeconds: Long? = null
    private var remainingSeconds: Long? = null
    private var remainingAtMillis: Long? = null
    private var remainingMeters: Long? = null
    private var emptyListSinceNs: Long? = null
    private var lastRouteUpdateNs: Long? = null

    private fun clearRoute(): Boolean {
        val wasActive = routeActive
        routeActive = false
        activeIndex = -1
        distanceMeters = 0
        currentRoad = ""
        arrivalEpochSeconds = null
        remainingSeconds = null
        remainingAtMillis = null
        remainingMeters = null
        emptyListSinceNs = null
        lastRouteUpdateNs = null
        maneuvers.clear()
        return wasActive
    }

    private fun onRouteFrame(frame: Iap2Frame) {
        val payload = frame.payload
        if (!validTlvs(payload)) return
        synchronized(routeLock) {
            when (frame.messageId) {
                ROUTE_GUIDANCE_UPDATE -> parseRouteUpdate(payload)
                ROUTE_GUIDANCE_MANEUVER_UPDATE -> parseManeuverUpdate(payload)
                else -> return
            }
        }
    }

    private fun parseRouteUpdate(data: ByteArray) {
        val now = System.nanoTime()
        lastRouteUpdateNs = now
        var state: Int? = null
        var distance: Int? = null
        var firstManeuver: Int? = null
        var listPresent = false
        forEachTlv(data) { type, value, valueLength ->
            when {
                type == 0x01 && valueLength >= 1 -> state = data[value].toInt() and 0xff
                type == 0x03 -> currentRoad = utf8(data, value, valueLength)
                type == 0x05 && valueLength >= 8 -> arrivalEpochSeconds = u64(data, value).takeIf { it > 0 }
                type == 0x06 && valueLength >= 8 -> {
                    remainingSeconds = u64(data, value).takeIf { it >= 0 }
                    remainingAtMillis = System.currentTimeMillis()
                }
                type == 0x07 && valueLength >= 4 -> remainingMeters = u32(data, value)
                type == 0x0a && valueLength >= 4 -> {
                    distance = u32(data, value).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                type == 0x0d -> {
                    listPresent = true
                    if (valueLength >= 2) firstManeuver = u16(data, value)
                }
            }
        }
        if (state == 0 || state == 2) {
            val wasActive = clearRoute()
            if (wasActive) ProjectionVehicleBridge.sink.onNavigationGuidance(null)
            return
        }
        if (listPresent && firstManeuver == null) {
            if (emptyListSinceNs == null) emptyListSinceNs = now
            emitGuidance(now)
            return
        }
        if (firstManeuver != null) emptyListSinceNs = null
        if (state != null) routeActive = true
        if (firstManeuver != null) {
            activeIndex = firstManeuver!!
            routeActive = true
        }
        if (distance != null) distanceMeters = distance!!.coerceAtLeast(0)
        emitGuidance(now)
    }

    private fun parseManeuverUpdate(data: ByteArray) {
        var index: Int? = null
        var type: Int? = null
        var drivingSide = 0
        var afterRoad = ""
        forEachTlv(data) { id, value, valueLength ->
            when {
                id == 0x01 && valueLength >= 2 -> index = u16(data, value)
                id == 0x03 && valueLength >= 1 -> type = data[value].toInt() and 0xff
                id == 0x04 -> afterRoad = utf8(data, value, valueLength)
                id == 0x08 && valueLength >= 1 -> drivingSide = data[value].toInt() and 0xff
            }
        }
        if (index != null && type != null) maneuvers[index!!] = RouteManeuver(type!!, drivingSide, afterRoad)
        emitGuidance(System.nanoTime())
    }

    private fun emitGuidance(now: Long) {
        val updated = lastRouteUpdateNs ?: return
        val staleUntil = updated + STALE_ROUTE_NS
        val emptySince = emptyListSinceNs
        val emptyUntil = if (emptySince != null) emptySince + EMPTY_LIST_HIDE_NS else Long.MAX_VALUE
        val validUntil = minOf(staleUntil, emptyUntil)
        val maneuver = if (routeActive && activeIndex >= 0) maneuvers[activeIndex] else null
        if (maneuver == null || now >= validUntil) {
            ProjectionVehicleBridge.sink.onNavigationGuidance(null)
            return
        }
        val neutral = maneuverOf(maneuver.type, maneuver.drivingSide)
        val guidance = ProjectionNavigationGuidance(
            distanceMeters = distanceMeters,
            maneuver = neutral.first,
            roundaboutExit = neutral.second,
            leftHandTraffic = maneuver.drivingSide == 1,
            road = maneuver.afterRoad.ifEmpty { currentRoad },
            remainingMeters = remainingMeters,
            remainingSeconds = remainingSeconds,
            arrivalEpochSeconds = arrivalEpochSeconds,
            remainingAtMillis = remainingAtMillis,
            validUntilNanos = validUntil,
        )
        ProjectionVehicleBridge.sink.onNavigationGuidance(guidance)
    }

    private fun maneuverOf(appleType: Int, drivingSide: Int): Pair<ProjectionManeuver, Int> {
        val leftHand = drivingSide == 1
        if (appleType in 28..46) {
            return ProjectionManeuver.ROUNDABOUT to (appleType - 27)
        }
        val maneuver = when (appleType) {
            1, 20 -> ProjectionManeuver.LEFT
            2, 21 -> ProjectionManeuver.RIGHT
            47 -> ProjectionManeuver.SHARP_LEFT
            48 -> ProjectionManeuver.SHARP_RIGHT
            13, 22, 49, 52 -> ProjectionManeuver.SLIGHT_LEFT
            14, 23, 50, 53 -> ProjectionManeuver.SLIGHT_RIGHT
            4, 18, 19, 26 -> if (leftHand) ProjectionManeuver.U_TURN_RIGHT else ProjectionManeuver.U_TURN_LEFT
            6 -> ProjectionManeuver.ROUNDABOUT_ENTER
            7 -> ProjectionManeuver.ROUNDABOUT_EXIT
            10, 12, 24, 25, 27 -> ProjectionManeuver.DESTINATION
            3, 5, 8, 9, 11, 51 -> ProjectionManeuver.STRAIGHT
            else -> ProjectionManeuver.NONE
        }
        return maneuver to 0
    }

    private inline fun forEachTlv(data: ByteArray, block: (Int, Int, Int) -> Unit) {
        var offset = 0
        while (offset < data.size) {
            val length = u16(data, offset)
            block(u16(data, offset + 2), offset + TLV_HEADER_BYTES, length - TLV_HEADER_BYTES)
            offset += length
        }
    }

    private fun validTlvs(data: ByteArray): Boolean {
        var offset = 0
        while (offset < data.size) {
            if (offset + TLV_HEADER_BYTES > data.size) return false
            val length = u16(data, offset)
            if (length < TLV_HEADER_BYTES || length > data.size - offset) return false
            offset += length
        }
        return offset == data.size
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)

    private fun u64(data: ByteArray, offset: Int): Long = (u32(data, offset) shl 32) or u32(data, offset + 4)

    private fun utf8(data: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && data[end] != 0.toByte()) end++
        return String(data, offset, end - offset, Charsets.UTF_8).trim()
    }

    private const val TLV_HEADER_BYTES = 4
    private const val STALE_ROUTE_NS = 30_000_000_000L
    private const val EMPTY_LIST_HIDE_NS = 3_000_000_000L
}
