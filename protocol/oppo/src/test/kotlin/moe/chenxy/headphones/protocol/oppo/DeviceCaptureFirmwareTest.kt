package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.protocol.oppo.feature.OppoFirmwareParser
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoMessageCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Firmware query captured from a real OPPO Enco Air5s.

 */
class DeviceCaptureFirmwareTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-firmware.hex")
    private val messages = frames.map(OppoFixtures::message)

    @Test
    fun `firmware query is a bare command with no payload`() {
        val query = messages.first { it.command == OppoCommand.QUERY_FIRMWARE }

        assertArrayEquals(OppoFixtures.hex("AA 07 00 00 05 01 20 00 00"), query.raw)
        assertEquals(0, query.declaredPayloadLength)
        assertArrayEquals(query.raw, OppoMessageCodec.encode(OppoCommand.QUERY_FIRMWARE, sequence = 0x20))
    }

    @Test
    fun `firmware response carries the version as component field value triples`() {
        val response = messages.first { it.command == OppoCommand.responseOf(OppoCommand.QUERY_FIRMWARE) }
        val payload = response.payload

        assertEquals(0x00, response.status)
        assertEquals("1,2,163,2,2,163,3,1,01,3,2,102", String(payload, 2, payload.size - 2, Charsets.US_ASCII))

        assertEquals("163.163.102", OppoFirmwareParser.parse(response))
    }

    @Test
    fun `firmware frames survive byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
