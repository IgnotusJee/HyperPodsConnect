package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoCapabilityParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoComponent
import moe.chenxy.headphones.protocol.oppo.feature.OppoNotificationSupportParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearState
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoNotificationType
import moe.chenxy.headphones.protocol.oppo.session.matchesOppoResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression against frames captured from a real OPPO Enco Air5s.
 *
 * Unlike the official-source vectors, every frame here was observed on the wire
 * and confirmed byte-for-byte on both the HCI capture and the official app's
 * socket. See the fixture's metadata for the capture conditions.
 */
class DeviceCaptureRegressionTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-cold-init.hex")
    private val messages = frames.map(OppoFixtures::message)

    private fun responseTo(command: Int) = messages.first {
        it.command == OppoCommand.responseOf(command)
    }

    private fun notificationOf(type: Int) = messages.first {
        it.command == OppoCommand.NOTIFICATION_EVENT && it.payload.firstOrNull()?.toInt() == type
    }

    @Test
    fun `captured stream splits into exactly the recorded frames`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }

        val decoded = decoder.feed(concatenated)

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
        assertEquals(0, decoder.pendingByteCount())
    }

    @Test
    fun `byte at a time delivery reproduces the same frames`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }

    @Test
    fun `real notification handshake response yields the advertised ids`() {
        val response = responseTo(OppoCommand.QUERY_NOTIFICATION_SUPPORT)

        val ids = OppoNotificationSupportParser.parse(response)

        assertEquals(listOf(0x01, 0x02, 0x03, 0x04, 0x08, 0x0B, 0xF1, 0xF2, 0xF3), ids)
    }

    @Test
    fun `real battery notification reports both earbuds without a case component`() {
        val report = notificationOf(OppoNotificationType.BATTERY)
        val battery = OppoBatteryFeature.parse(report)!!.values

        assertEquals(100, battery[BatteryComponent.LEFT]?.level)
        assertEquals(100, battery[BatteryComponent.RIGHT]?.level)
        assertFalse(battery[BatteryComponent.LEFT]?.charging == true)
        assertFalse(battery[BatteryComponent.RIGHT]?.charging == true)
        // This unit reported only two components; a case entry would be invented.
        assertNull(battery[BatteryComponent.CASE])
    }

    @Test
    fun `real wear notification maps every component`() {
        val report = notificationOf(OppoNotificationType.WEAR)
        val wear = OppoWearParser.parse(report)!!

        assertEquals(OppoWearState.REMOVED, wear[OppoComponent.LEFT])
        assertEquals(OppoWearState.REMOVED, wear[OppoComponent.RIGHT])
        assertEquals(OppoWearState.IN_CASE, wear[OppoComponent.CASE])
    }

    /**
     * Documents a confirmed divergence rather than asserting current behaviour is
     * right: the official app queries ANC with payload `03 01`, and the device
     * answers `01 03 01 00 00`. This project sends `01 01` and the parser scans
     * for an `01 01` marker, so it cannot decode the captured reply. Closing this
     * needs a capture of an explicit ANC mode change.
     */
    @Test
    fun `captured ANC response is not decodable by the current parser`() {
        val response = responseTo(OppoCommand.QUERY_ANC)

        assertArrayEquals(
            OppoFixtures.hex("01 03 01 00 00"),
            response.payload,
        )
        assertNull(OppoAncParser.parse(response))
    }

    @Test
    fun `capability response carries a success status and an eight byte bitmap`() {
        val response = responseTo(OppoCommand.QUERY_CAPABILITY)

        assertEquals(9, response.payload.size)
        assertEquals(0x00, response.status)
        assertArrayEquals(OppoFixtures.hex("FF 75 52 EA A4 0E 07 0F"), OppoCapabilityParser.parse(response))
    }

    @Test
    fun `captured query and subscribe replies match their request command and sequence`() {
        val requests = messages.filterNot { it.isResponse }.associateBy { it.command to it.sequence }
        // The outgoing event ACK has no corresponding event in this redacted fixture.
        val (eventAcks, replies) = messages.filter { it.isResponse }
            .partition { it.requestCommand == OppoCommand.NOTIFICATION_EVENT }

        assertEquals(1, eventAcks.size)
        assertEquals(4, replies.size)
        replies.forEach { reply ->
            val request = requests.getValue(reply.requestCommand to reply.sequence)
            assertTrue(matchesOppoResponse(request, reply))
        }
    }
}
