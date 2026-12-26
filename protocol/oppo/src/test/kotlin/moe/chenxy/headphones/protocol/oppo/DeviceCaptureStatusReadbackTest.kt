package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.protocol.oppo.feature.OppoBatchStatusParser
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.spatial.OppoSpatialFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoNotificationType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch status readback and battery reporting, captured from a real Air5s.
 *
 * The battery path is the notable part: across a 12 MB capture covering cold
 * start, ANC, EQ, firmware and switch traffic, the official app never sent
 * `0x0106`. Battery arrives only through the subscribed `0x0204` channel, and
 * the batch query returns feature toggles with no battery in them.
 */
class DeviceCaptureStatusReadbackTest {
    private val frames = OppoFixtures.deviceCaptureFrames("encoair5s-status-readback.hex")
    private val messages = frames.map(OppoFixtures::message)

    private fun batteryReports() = messages.filter {
        it.command == OppoCommand.NOTIFICATION_EVENT &&
            it.payload.firstOrNull()?.toInt() == OppoNotificationType.BATTERY
    }

    @Test
    fun `batch status response decodes with the existing parser`() {
        val response = messages.first { it.command == OppoCommand.responseOf(OppoCommand.QUERY_BATCH_STATUS) }

        val status = OppoBatchStatusParser.parse(response)!!

        assertEquals(0, status[OppoFeature.GAME_MODE])
        assertEquals(1, status[OppoFeature.LOW_LATENCY])
        assertEquals(0, status[OppoFeature.DUAL_DEVICE])
    }

    @Test
    fun `two readbacks differ only in the spatial switch byte`() {
        val readbacks = messages
            .filter { it.command == OppoCommand.responseOf(OppoCommand.QUERY_BATCH_STATUS) }
        assertEquals(2, readbacks.size)

        val (first, second) = readbacks.map { it.raw }
        assertEquals(first.size, second.size)
        // Sequence differs too; everything else but the 0x1B value must match.
        val differing = first.indices.filter { first[it] != second[it] && it != 6 }
        assertEquals(1, differing.size)

        val index = differing.single()
        assertEquals(0x1B, first[index - 1].toInt())
        assertEquals(0x01, first[index].toInt())
        assertEquals(0x00, second[index].toInt())

        assertEquals(listOf(true, false), readbacks.map { reply ->
            OppoSpatialFeature.parse(reply).filterIsInstance<DeviceReport.SpatialSoundSwitch>().single().enabled
        })
    }

    @Test
    fun `battery notification carries charging state and an optional case`() {
        val reports = batteryReports()
        assertEquals(3, reports.size)

        val twoComponent = OppoBatteryFeature.parse(reports[0])!!.values
        assertEquals(100, twoComponent[BatteryComponent.LEFT]?.level)
        assertEquals(100, twoComponent[BatteryComponent.RIGHT]?.level)
        assertFalse(twoComponent[BatteryComponent.LEFT]?.charging == true)

        val mixed = OppoBatteryFeature.parse(reports[1])!!.values
        assertEquals(100, mixed[BatteryComponent.LEFT]?.level)
        assertFalse(mixed[BatteryComponent.LEFT]?.charging == true)
        assertEquals(100, mixed[BatteryComponent.RIGHT]?.level)
        assertTrue(mixed[BatteryComponent.RIGHT]?.charging == true)
        assertEquals(40, mixed[BatteryComponent.CASE]?.level)

        val bothCharging = OppoBatteryFeature.parse(reports[2])!!.values
        assertTrue(bothCharging[BatteryComponent.LEFT]?.charging == true)
        assertTrue(bothCharging[BatteryComponent.RIGHT]?.charging == true)
        assertEquals(40, bothCharging[BatteryComponent.CASE]?.level)
    }

    /**
     * The battery poll is absent from this passive capture. The active probe
     * fixture covers the device reply.
     */
    @Test
    fun `the battery poll this project sends never appears in the capture`() {
        // Notifications share the request-side command space (0x0204 has no
        // 0x8000 bit), so direction cannot be read off a frame alone; assert on
        // the command set instead.
        val commands = messages.map { it.command }.toSet()

        assertFalse(commands.contains(OppoCommand.QUERY_BATTERY))
        assertFalse(commands.contains(OppoCommand.responseOf(OppoCommand.QUERY_BATTERY)))
        assertTrue(commands.contains(OppoCommand.QUERY_BATCH_STATUS))
        assertTrue(commands.contains(OppoCommand.NOTIFICATION_EVENT))
    }

    @Test
    fun `captured readback stream survives byte at a time reassembly`() {
        val decoder = OppoFrameStreamDecoder()
        val concatenated = frames.reduce { acc, frame -> acc + frame }
        val decoded = mutableListOf<ByteArray>()

        concatenated.forEach { decoded += decoder.feed(byteArrayOf(it)) }

        assertEquals(frames.size, decoded.size)
        frames.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }
}
