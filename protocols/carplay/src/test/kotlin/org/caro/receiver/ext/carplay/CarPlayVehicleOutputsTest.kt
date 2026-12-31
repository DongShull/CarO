package org.caro.receiver.ext.carplay

import com.shilapi.xcertplay.iap2.body.Iap2BodyBuilder
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.caro.receiver.projection.api.ProjectionCallPhase
import org.caro.receiver.projection.api.ProjectionManeuver
import org.caro.receiver.projection.api.ProjectionMediaCard
import org.caro.receiver.projection.api.ProjectionNavigationGuidance
import org.caro.receiver.projection.api.ProjectionVehicleBridge
import org.caro.receiver.projection.api.ProjectionVehicleOutputSink
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 回归：CarPlay 抽离车型代码后，协议侧仍把 iAP2 导航/媒体帧翻译成中性契约数据。 */
class CarPlayVehicleOutputsTest {
    private class RecordingSink : ProjectionVehicleOutputSink {
        val guidance = mutableListOf<ProjectionNavigationGuidance?>()
        val media = mutableListOf<ProjectionMediaCard?>()
        val calls = mutableListOf<ProjectionCallPhase>()
        override fun onNavigationGuidance(guidance: ProjectionNavigationGuidance?) { this.guidance += guidance }
        override fun onMediaCard(card: ProjectionMediaCard?) { this.media += card }
        override fun onCallPhase(phase: ProjectionCallPhase) { this.calls += phase }
    }

    private fun withSink(block: (RecordingSink) -> Unit) {
        val previous = ProjectionVehicleBridge.sink
        val sink = RecordingSink()
        ProjectionVehicleBridge.register(sink)
        try {
            CarPlayVehicleOutputs.onSessionEnded(false)
            sink.guidance.clear(); sink.media.clear(); sink.calls.clear()
            block(sink)
        } finally {
            CarPlayVehicleOutputs.onSessionEnded(false)
            ProjectionVehicleBridge.register(previous)
        }
    }

    private fun tlv(type: Int, value: ByteArray): ByteArray {
        val length = 4 + value.size
        return ByteArrayOutputStream().apply {
            write((length ushr 8) and 0xff); write(length and 0xff)
            write((type ushr 8) and 0xff); write(type and 0xff)
            write(value)
        }.toByteArray()
    }

    private fun routeGuidanceFrame(distance: Int): Iap2Frame {
        val payload = ByteArrayOutputStream().apply {
            write(tlv(0x01, byteArrayOf(1))) // state active
            write(tlv(0x0a, byteArrayOf((distance ushr 24).toByte(), (distance ushr 16).toByte(), (distance ushr 8).toByte(), distance.toByte())))
            write(tlv(0x0d, byteArrayOf(0, 1))) // first maneuver index 1
        }.toByteArray()
        return Iap2Frame(CarPlayVehicleOutputs.ROUTE_GUIDANCE_UPDATE, payload)
    }

    private fun maneuverFrame(appleType: Int, road: String): Iap2Frame {
        val payload = ByteArrayOutputStream().apply {
            write(tlv(0x01, byteArrayOf(0, 1))) // index 1
            write(tlv(0x03, byteArrayOf(appleType.toByte())))
            write(tlv(0x04, (road.toByteArray(Charsets.UTF_8) + 0.toByte())))
            write(tlv(0x08, byteArrayOf(0))) // right-hand traffic
        }.toByteArray()
        return Iap2Frame(CarPlayVehicleOutputs.ROUTE_GUIDANCE_MANEUVER_UPDATE, payload)
    }

    @Test
    fun routeFramesBecomeNeutralGuidanceAndClear() {
        withSink { sink ->
            CarPlayVehicleOutputs.onFrame(routeGuidanceFrame(120))
            CarPlayVehicleOutputs.onFrame(maneuverFrame(47, "左转路"))
            val last = sink.guidance.lastOrNull()
            assertNotNull(last)
            assertEquals(ProjectionManeuver.SHARP_LEFT, last.maneuver)
            assertEquals(120, last.distanceMeters)
            assertEquals("左转路", last.road)
            assertTrue(last.validUntilNanos > System.nanoTime())

            // 状态 0 = clear：发 null 让车型输出清空，不编造旧引导。
            val clearPayload = tlv(0x01, byteArrayOf(0))
            CarPlayVehicleOutputs.onFrame(Iap2Frame(CarPlayVehicleOutputs.ROUTE_GUIDANCE_UPDATE, clearPayload))
            assertNull(sink.guidance.last())
        }
    }

    @Test
    fun nowPlayingFramesBecomeNeutralMediaCardAndClear() {
        withSink { sink ->
            val playing = Iap2BodyBuilder.opaque(CarPlayVehicleOutputs.NOW_PLAYING_UPDATE)
                .group(0) {
                    string(1, "晴天")
                    string(12, "周杰伦")
                }
                .group(1) { u8(0, 1) }
                .build()
            CarPlayVehicleOutputs.onFrame(playing)
            val card = sink.media.lastOrNull()
            assertNotNull(card)
            assertEquals("晴天 — 周杰伦", card.title)
            assertNull(card.artist)
            assertTrue(card.playing)

            // 同一内容重复帧不重复上报。
            val before = sink.media.size
            CarPlayVehicleOutputs.onFrame(playing)
            assertEquals(before, sink.media.size)

            // 空歌名 -> 中性清空（null）。
            val cleared = Iap2BodyBuilder.opaque(CarPlayVehicleOutputs.NOW_PLAYING_UPDATE)
                .group(0) { string(1, " ") }
                .group(1) { u8(0, 1) }
                .build()
            CarPlayVehicleOutputs.onFrame(cleared)
            assertNull(sink.media.last())
        }
    }
}
