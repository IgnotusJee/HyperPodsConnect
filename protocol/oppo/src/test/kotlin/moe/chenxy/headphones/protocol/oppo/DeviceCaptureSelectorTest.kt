package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.protocol.oppo.OppoFixtures.message
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoBatchStatusParser
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.session.oppoBatchQuery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Settles what the official app's ANC selectors mean, and which features of this
 * project's batch status query the device actually supports.
 *
 * Both answers come from probing the device directly, because the official app
 * only ever exercises its own selectors and its own feature list.
 */
class DeviceCaptureSelectorTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-selectors.hex")
    private val messages = frames.map(OppoFixtures::message)

    private fun responseFor(selectorHi: Byte, selectorLo: Byte) = messages.first {
        it.command == OppoCommand.responseOf(OppoCommand.QUERY_ANC) &&
            it.payload.drop(1).take(2) == listOf(selectorHi, selectorLo)
    }

    @Test
    fun `ANC response echoes its selector and carries a status byte`() {
        val response = responseFor(0x02, 0x03)
        val payload = response.payload

        assertEquals(5, payload.size)
        assertEquals(0x00, payload[0].toInt())              // status
        assertEquals(0x02, payload[1].toInt())              // selector high
        assertEquals(0x03, payload[2].toInt())              // selector low
    }

    /**
     * The app queries `02 03` and `02 04` after every ANC write, which looks
     * like a readback. It is not: both answer `06 00` in deep-ANC and again in
     * transparency, so they are static values and cannot confirm a mode change.
     */
    @Test
    fun `selectors 0203 and 0204 return a constant unrelated to the current mode`() {
        assertArrayEquals(
            OppoFixtures.hex("00 02 03 06 00"),
            responseFor(0x02, 0x03).payload,
        )
        assertArrayEquals(
            OppoFixtures.hex("00 02 04 06 00"),
            responseFor(0x02, 0x04).payload,
        )
    }

    @Test
    fun `unsupported selector is reported by a non zero status`() {
        val payload = responseFor(0x03, 0x01).payload

        assertEquals(0x01, payload[0].toInt())
        assertArrayEquals(OppoFixtures.hex("00 00"), payload.copyOfRange(3, 5))
        // A failed query must not be mistaken for a mode reading.
        assertNull(OppoAncParser.parse(responseFor(0x03, 0x01)))
    }

    @Test
    fun `the captured legacy batch query returns a subset of its features`() {
        val query = messages.first { it.command == OppoCommand.QUERY_BATCH_STATUS }
        assertArrayEquals(
            OppoFixtures.hex("AA 13 00 00 0D 01 00 0C 00 0B 05 04 0B 11 13 18 06 1B 1C 27 28"),
            query.raw,
        )

        val response = messages.first { it.command == OppoCommand.responseOf(OppoCommand.QUERY_BATCH_STATUS) }
        assertEquals(0x00, response.status)

        val requested = query.payload.drop(1).map { it.toInt() and 0xFF }
        val answered = OppoBatchStatusParser.parse(response)!!

        assertEquals(11, requested.size)
        assertEquals(10, answered.size)

        // The device silently omitted 0x1C in this reply.
        assertEquals(setOf(0x1C), requested.toSet() - answered.keys)
        // The legacy probe requested 0x13 and the device returned it.
        assertTrue(answered.containsKey(0x13))
        assertEquals(0x01, answered[0x13])
    }

    @Test
    fun `production batch query replaces feature 1C with 37`() {
        val legacy = messages.first { it.command == OppoCommand.QUERY_BATCH_STATUS }
        val requested = legacy.payload.drop(1).map { it.toInt() and 0xFF }.toSet()
        val current = message(oppoBatchQuery()).payload.drop(1).map { it.toInt() and 0xFF }.toSet()

        assertFalse(requested.contains(0x37))
        assertEquals(setOf(0x37), current - requested)
        assertEquals(setOf(0x1C), requested - current)
    }

    @Test
    fun `selector stream survives byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
