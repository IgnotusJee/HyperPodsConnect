package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.protocol.oppo.OppoFixtures.assertMatchesCapture
import moe.chenxy.headphones.protocol.oppo.OppoFixtures.message
import moe.chenxy.headphones.protocol.oppo.feature.OppoSwitchSetParser
import moe.chenxy.headphones.protocol.oppo.feature.spatial.OppoSpatialFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.session.OppoReports
import moe.chenxy.headphones.protocol.oppo.session.oppoBatchQuery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spatial sound switch (feature 0x1B) captured from a real OPPO Enco Air5s.
 *
 * Its presence in the batch response is the runtime capability evidence; the
 * Bluetooth name is deliberately irrelevant.
 */
class DeviceCaptureSpatialSwitchTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-spatial-switch.hex")
    private val messages = frames.map(OppoFixtures::message)

    @Test
    fun `switch packets this project builds match the ones the official app sends`() {
        val sets = messages.filter { it.command == OppoCommand.SET_SWITCH_FEATURE }
        assertEquals(3, sets.size)

        sets.forEach { frame ->
            val featureId = frame.payload[0].toInt() and 0xFF
            val enabled = (frame.payload[1].toInt() and 0xFF) == 1
            assertEquals(OppoFeature.SPATIAL_SOUND_SWITCH, featureId)
            val mode = if (enabled) SpatialAudioMode.FIXED else SpatialAudioMode.OFF
            assertMatchesCapture(frame, OppoSpatialFeature.set(mode, useSwitch = true))
        }
        assertEquals(listOf(false, true, false), sets.map { (it.payload[1].toInt() and 0xFF) == 1 })
    }

    @Test
    fun `every switch response reports success`() {
        val responses = messages.filter { it.command == OppoCommand.responseOf(OppoCommand.SET_SWITCH_FEATURE) }

        assertEquals(3, responses.size)
        responses.forEach { response ->
            assertEquals(1, response.payload.size)
            assertEquals(0x00, response.status)
            assertEquals(true, OppoSwitchSetParser.accepted(response))
        }
    }

    /**
     * The device answers a set with a bare status byte. State confirmation
     * requires a separate readback.
     */
    @Test
    fun `set response alone cannot confirm the new value`() {
        val response = messages.first { it.command == OppoCommand.responseOf(OppoCommand.SET_SWITCH_FEATURE) }

        assertEquals(true, OppoSwitchSetParser.accepted(response))
        val reports = OppoSpatialFeature.parse(response)
        assertTrue(reports.isEmpty())
        assertFalse(OppoReports.confirms(FeatureCommand.SetSpatialSoundSwitch(false), reports, slots = null))
    }

    /**
     * Compares the official app's capture with both the legacy probe and the
     * current session's batch query.
     */
    @Test
    fun `official app batch query covers twelve features while production asks for eleven`() {
        val query = messages.first { it.command == OppoCommand.QUERY_BATCH_STATUS }
        val payload = query.payload
        val capturedFeatures = payload.drop(1).map { it.toInt() and 0xFF }.toSet()

        assertEquals(0x0C, payload[0].toInt())
        assertEquals(12, capturedFeatures.size)

        val legacy = OppoFixtures.deviceCaptureFrames("encoair5s-selectors.hex").map(OppoFixtures::message)
            .first { it.command == OppoCommand.QUERY_BATCH_STATUS }
        val legacyFeatures = legacy.payload.drop(1).map { it.toInt() and 0xFF }.toSet()
        assertEquals(11, legacyFeatures.size)
        assertEquals(setOf(0x1D, 0x1E, 0x37), capturedFeatures - legacyFeatures)
        assertEquals(setOf(0x13, 0x1C), legacyFeatures - capturedFeatures)

        val current = message(oppoBatchQuery()).payload.drop(1).map { it.toInt() and 0xFF }.toSet()
        assertEquals(11, current.size)
        assertEquals(setOf(0x1D, 0x1E), capturedFeatures - current)
        assertEquals(setOf(0x13), current - capturedFeatures)
    }

    @Test
    fun `captured switch stream survives byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
