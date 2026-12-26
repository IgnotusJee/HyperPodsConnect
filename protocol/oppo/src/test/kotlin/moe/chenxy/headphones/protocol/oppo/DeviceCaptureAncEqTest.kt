package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.protocol.oppo.OppoFixtures.assertMatchesCapture
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncEncoding
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncMode
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncParser
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoNotificationType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ANC and EQ regression against a real OPPO Enco Air5s, captured while the
 * earbuds were worn. Both the set commands and the resulting state reports were
 * observed on the HCI capture and on the official app's socket.
 */
class DeviceCaptureAncEqTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-anc-eq.hex")
    private val messages = frames.map(OppoFixtures::message)

    private fun messagesWith(command: Int) = messages.filter { it.command == command }

    private fun ancNotifyWith(v1: Byte, v2: Byte) = messages.first {
        it.command == OppoCommand.NOTIFICATION_EVENT &&
            it.payload.firstOrNull()?.toInt() == OppoNotificationType.ANC &&
            it.payload.drop(3).take(2) == listOf(v1, v2)
    }

    @Test
    fun `ANC set packets this project builds match the ones the official app sends`() {
        val captured = messagesWith(OppoCommand.SET_ANC).associateBy { it.payload.last().toInt() and 0xFF }

        val modes = mapOf(
            0x01 to NoiseControlMode.OFF,
            0x02 to NoiseControlMode.NOISE_CANCELLATION,
            0x04 to NoiseControlMode.TRANSPARENCY,
        )
        modes.forEach { (value, mode) ->
            assertMatchesCapture(
                captured.getValue(value),
                OppoNoiseControlFeature.set(mode, OppoAncEncoding.STANDARD)!!,
            )
        }
    }

    @Test
    fun `every captured set response reports success in its first payload byte`() {
        val responses = messagesWith(OppoCommand.responseOf(OppoCommand.SET_ANC)) +
            messagesWith(OppoCommand.responseOf(OppoCommand.SET_EQ))

        assertEquals(6, responses.size)
        responses.forEach { response ->
            assertEquals(1, response.payload.size)
            assertEquals(0x00, response.status)
        }
    }

    @Test
    fun `real ANC notifications decode to the modes the app displayed`() {
        assertEquals(OppoAncMode.TRANSPARENCY, OppoAncParser.parse(ancNotifyWith(0x00, 0x01)))
        assertEquals(
            OppoAncMode.NOISE_CANCELLATION_DEEP,
            OppoAncParser.parse(ancNotifyWith(0x10, 0x00)),
        )
        assertEquals(OppoAncMode.OFF, OppoAncParser.parse(ancNotifyWith(0x08, 0x00)))
    }

    @Test
    fun `EQ set packet layout matches this project's builder`() {
        val captured = messagesWith(OppoCommand.SET_EQ)
        assertEquals(3, captured.size)

        captured.forEach { frame ->
            val preset = frame.payload.single().toInt() and 0xFF
            assertMatchesCapture(frame, OppoEqualizerFeature.set(EqualizerPreset("oppo:$preset"))!!)
        }
        assertEquals(setOf(0x00, 0x01, 0x02), captured.map { it.payload.single().toInt() and 0xFF }.toSet())
    }

    @Test
    fun `real EQ query responses decode to the presets this unit supports`() {
        val responses = messagesWith(OppoCommand.responseOf(OppoCommand.QUERY_EQ))

        assertEquals(3, responses.size)
        assertEquals(
            listOf("oppo:0", "oppo:1", "oppo:2"),
            responses.map { OppoEqualizerFeature.parse(it)!!.preset.id }.sorted(),
        )
    }

    /**
     * The official app queries selector `02 03` and the reply echoes it.
     * The current ANC parser requires selector `01 01` for mode readback.
     */
    @Test
    fun `captured ANC query response echoes the app's selector and stays undecodable`() {
        val query = messagesWith(OppoCommand.QUERY_ANC).single()
        val response = messagesWith(OppoCommand.responseOf(OppoCommand.QUERY_ANC)).single()

        assertArrayEquals(OppoFixtures.hex("02 03"), query.payload)
        assertArrayEquals(OppoFixtures.hex("00 02 03 06 00"), response.payload)
        assertNull(OppoAncParser.parse(response))
    }

    @Test
    fun `captured ANC and EQ stream survives byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
