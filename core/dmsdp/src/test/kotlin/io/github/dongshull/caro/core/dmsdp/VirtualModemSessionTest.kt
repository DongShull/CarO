package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.dmsdp.audio.AudioStreamListener
import io.github.dongshull.caro.core.dmsdp.audio.MicCodec
import io.github.dongshull.caro.core.dmsdp.audio.MicEvent
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VirtualModemSessionTest {
    @Test
    fun classifiesBindTimeoutAndClosesOnlyThatChannel() {
        val modem = VirtualModemSession(
            AesCtr(ByteArray(16)), SecureRandom(), AudioStreamListener.NONE, {},
            { _, _ -> }, { 100 }, { null },
        )
        val request = DmsdpMessage.parse(DmsdpMessage.encode(
            "SET_PARAMETER * ${DmsdpMessage.VERSION}",
            listOf("ServiceID" to "virmodemmic1", "DataSessionID" to "42", "CSeq" to "2",
                "Simple" to "1", "msdp_trigger_method" to "OPTIONS"),
        ))
        modem.handle(request, 1L, DmsdpSession.Outputs())
        val timedOut = DmsdpSession.Outputs()
        modem.tick(10_001L, timedOut)
        assertTrue(timedOut.list.filterIsInstance<DmsdpEvent.AudioNote>().single().message
            .contains("reason=udp_bind_timeout next=peer_options"))
        assertTrue(timedOut.list.filterIsInstance<DmsdpAction.CloseModemAudio>().single().uplink)
    }

    @Test
    fun startsUplinkAfterSetupAndUsesCompressedFlagForBothCodecs() {
        for ((codec, flag) in listOf(MicCodec.AAC to "1", MicCodec.PCM to "0")) {
            val replies = mutableListOf<DmsdpMessage>()
            val capture = mutableListOf<MicEvent>()
            var cseq = 100
            val modem = VirtualModemSession(
                AesCtr(ByteArray(16)), SecureRandom(), AudioStreamListener.NONE,
                { capture.add(it) }, { data, _ -> replies.add(DmsdpMessage.parse(data)) },
                { cseq++ }, { null },
            )
            fun request(method: String, vararg headers: Pair<String, String>): DmsdpMessage =
                DmsdpMessage.parse(
                    DmsdpMessage.encode(
                        "$method * ${DmsdpMessage.VERSION}",
                        listOf("ServiceID" to "virmodemmic1", "ServiceType" to "9", "DataSessionID" to "42", "CSeq" to "2") +
                            headers.toList(),
                    ),
                )
            val trigger = DmsdpSession.Outputs()
            modem.handle(
                request(
                    "SET_PARAMETER",
                    "Simple" to "1",
                    "msdp_trigger_method" to "OPTIONS",
                    "ParaAudio" to "SampleRate=16000;Format=16;ChannelNum=1;Codec=${codec.paraValue}",
                ),
                1, trigger,
            )
            assertTrue(assertIs<DmsdpAction.BindModemAudio>(trigger.list.filterIsInstance<DmsdpAction.BindModemAudio>().single()).uplink)
            modem.portReady(ModemDirection.MIC, 45000, DmsdpSession.Outputs())
            assertEquals(flag, replies.last().header("Codec"))
            assertFalse(modem.micActive)

            modem.handle(
                request("SETUP", "Transport" to "RTP/AVP/UDP;unicast;client_port=46000--1"),
                2, DmsdpSession.Outputs(),
            )
            assertEquals("RTP/AVP/UDP;unicast;server_port=45000--1", replies.last().header("Transport"))
            assertTrue(modem.micActive)
            assertEquals(codec, assertIs<MicEvent.Started>(capture.single()).parameters.codec)
            val packets = DmsdpSession.Outputs()
            modem.sendMic(ByteArray(8), 0, 8, packets)
            assertEquals(46000, assertIs<DmsdpAction.SendModemMic>(packets.list.filterIsInstance<DmsdpAction.SendModemMic>().single()).remotePort)

            modem.handle(request("TEARDOWN"), 3, DmsdpSession.Outputs())
            assertFalse(modem.micActive)
            assertIs<MicEvent.Stopped>(capture.last())
        }
    }
}
