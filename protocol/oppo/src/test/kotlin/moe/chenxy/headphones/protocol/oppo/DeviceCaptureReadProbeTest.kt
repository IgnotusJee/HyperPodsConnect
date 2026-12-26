package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncMode
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncParser
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Settles the two read paths passive capture could not reach.
 *
 * The official app never sends either command, so watching it can only ever show
 * their absence. These frames come from deliberately issuing this project's own
 * queries on the live socket and recording what the device sent back; both the
 * request and the reply were then found byte-for-byte in the raw HCI capture.
 *
 * Result: both queries work. The earlier "unverified" status was pessimistic —
 * the app simply prefers other paths.
 */
class DeviceCaptureReadProbeTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-read-probe.hex")
    private val messages = frames.map(OppoFixtures::message)

    private fun frameWith(command: Int) = messages.first { it.command == command }

    @Test
    fun `battery query sent is exactly what this project builds`() {
        assertArrayEquals(
            OppoBatteryFeature.query(),
            frameWith(OppoCommand.QUERY_BATTERY).raw,
        )
    }

    @Test
    fun `device answers the battery query this project sends`() {
        val response = frameWith(OppoCommand.responseOf(OppoCommand.QUERY_BATTERY))

        assertEquals(0xF0, response.sequence)   // echoes our sequence
        val battery = OppoBatteryFeature.parse(response)!!.values
        assertEquals(100, battery[BatteryComponent.LEFT]?.level)
        assertEquals(100, battery[BatteryComponent.RIGHT]?.level)
        assertFalse(battery[BatteryComponent.LEFT]?.charging == true)
        assertNull(battery[BatteryComponent.CASE])
    }

    @Test
    fun `ANC query sent is exactly what this project builds`() {
        assertArrayEquals(
            OppoNoiseControlFeature.query(),
            frameWith(OppoCommand.QUERY_ANC).raw,
        )
    }

    @Test
    fun `device answers the ANC query with a value this project can decode`() {
        val response = frameWith(OppoCommand.responseOf(OppoCommand.QUERY_ANC))

        assertEquals(0xF0, response.sequence)
        assertArrayEquals(
            OppoFixtures.hex("00 01 01 10 00"),
            response.payload,
        )
        // 10 00 after the 01 01 marker; the app showed 降噪 / 深度降噪 at the time.
        assertEquals(OppoAncMode.NOISE_CANCELLATION_DEEP, OppoAncParser.parse(response))
    }

    @Test
    fun `probe stream survives byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
