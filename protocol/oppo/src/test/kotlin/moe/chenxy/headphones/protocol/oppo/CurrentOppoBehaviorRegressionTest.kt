package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.feature.WearComponent
import moe.chenxy.headphones.core.feature.WearState
import moe.chenxy.headphones.protocol.oppo.OppoFixtures.message
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoLowLatencyStrategy
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncEncoding
import moe.chenxy.headphones.protocol.oppo.feature.OppoBatchStatusParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoComponent
import moe.chenxy.headphones.protocol.oppo.feature.OppoSwitchSetParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearState
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.dualdevice.OppoDualDeviceFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.latency.OppoLatencyFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.feature.spatial.OppoSpatialFeature
import moe.chenxy.headphones.protocol.oppo.mapping.OppoDomainMapper
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.session.OppoReports
import moe.chenxy.headphones.protocol.oppo.session.oppoBatchQuery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Freezes the behavior of features exposed by the current UI/controller.
 *
 * These are current-implementation regression vectors. They do not raise the
 * evidence level of any model or firmware to device-capture verified.
 */
class CurrentOppoBehaviorRegressionTest {
    private val hex = OppoFixtures::hex

    @Test
    fun `all current ANC builders retain their wire values`() {
        val expected = listOf(
            "AA 0A 00 00 04 04 F0 03 00 01 01 01" to NoiseControlMode.OFF,
            "AA 0A 00 00 04 04 F0 03 00 01 01 02" to NoiseControlMode.NOISE_CANCELLATION,
            "AA 0A 00 00 04 04 F0 03 00 01 01 80" to NoiseControlMode.NOISE_CANCELLATION_SMART,
            "AA 0A 00 00 04 04 F0 03 00 01 01 40" to NoiseControlMode.NOISE_CANCELLATION_LIGHT,
            "AA 0A 00 00 04 04 F0 03 00 01 01 20" to NoiseControlMode.NOISE_CANCELLATION_MEDIUM,
            "AA 0A 00 00 04 04 F0 03 00 01 01 10" to NoiseControlMode.NOISE_CANCELLATION_DEEP,
            "AA 0A 00 00 04 04 F0 03 00 01 01 04" to NoiseControlMode.TRANSPARENCY,
            "AA 0B 00 00 04 04 F0 04 00 01 01 00 08" to NoiseControlMode.ADAPTIVE,
        )

        expected.forEach { (wire, mode) ->
            // Production ANC SET packets use sequence zero.
            val expectedPacket = hex(wire).apply { this[6] = 0 }
            assertArrayEquals(expectedPacket, OppoNoiseControlFeature.set(mode, OppoAncEncoding.STANDARD))
        }
    }

    @Test
    fun `game EQ spatial and switch builders retain current packets`() {
        val mainOn = hex("AA 09 00 00 03 04 F0 02 00 28 01")
        val mainOff = hex("AA 09 00 00 03 04 F0 02 00 28 00")
        val lowLatencyOn = hex("AA 09 00 00 03 04 F0 02 00 06 01")
        val lowLatencyOff = hex("AA 09 00 00 03 04 F0 02 00 06 00")
        assertArrayEquals(mainOn, OppoLatencyFeature.set(true, OppoLowLatencyStrategy.MAIN_SWITCH).single())
        assertArrayEquals(mainOff, OppoLatencyFeature.set(false, OppoLowLatencyStrategy.MAIN_SWITCH).single())

        val compatibleOn = OppoLatencyFeature.set(true, OppoLowLatencyStrategy.MAIN_AND_LOW_LATENCY_SWITCH)
        assertEquals(2, compatibleOn.size)
        assertArrayEquals(mainOn, compatibleOn[0])
        assertArrayEquals(lowLatencyOn, compatibleOn[1])
        val compatibleOff = OppoLatencyFeature.set(false, OppoLowLatencyStrategy.MAIN_AND_LOW_LATENCY_SWITCH)
        assertEquals(2, compatibleOff.size)
        assertArrayEquals(lowLatencyOff, compatibleOff[0])
        assertArrayEquals(mainOff, compatibleOff[1])
        assertArrayEquals(
            hex("AA 0B 00 00 04 04 57 04 00 01 01 00 02"),
            OppoNoiseControlFeature.setTransparencyVocalEnhancement(true),
        )
        assertArrayEquals(
            hex("AA 0B 00 00 04 04 57 04 00 01 01 00 01"),
            OppoNoiseControlFeature.setTransparencyVocalEnhancement(false),
        )
        assertArrayEquals(
            hex("AA 08 00 00 22 04 F0 01 00 02"),
            OppoSpatialFeature.set(SpatialAudioMode.HEAD_TRACKING, useSwitch = false),
        )
        assertArrayEquals(hex("AA 08 00 00 06 04 F0 01 00 07"), OppoEqualizerFeature.set(EqualizerPreset("oppo:7")))
        assertArrayEquals(
            hex("AA 09 00 00 03 04 F0 02 00 1B 01"),
            OppoSpatialFeature.set(SpatialAudioMode.FIXED, useSwitch = true),
        )
        assertArrayEquals(hex("AA 09 00 00 03 04 F0 02 00 11 00"), OppoDualDeviceFeature.set(false))
        assertArrayEquals(
            hex("AA 13 00 00 0D 01 F0 0C 00 0B 0B 05 04 11 13 18 06 1B 37 27 28"),
            oppoBatchQuery(),
        )
    }

    @Test
    fun `battery and wear active reports preserve component semantics`() {
        val battery = OppoBatteryFeature.parse(
            message(hex("AA 0F 00 00 04 02 31 08 00 01 03 01 D8 02 57 03 E4")),
        )!!.values
        assertEquals(88, battery[BatteryComponent.LEFT]?.level)
        assertTrue(battery[BatteryComponent.LEFT]?.charging == true)
        assertEquals(87, battery[BatteryComponent.RIGHT]?.level)
        assertFalse(battery[BatteryComponent.RIGHT]?.charging == true)
        assertEquals(100, battery[BatteryComponent.CASE]?.level)

        val wear = OppoWearParser.parse(
            message(hex("AA 0F 00 00 04 02 32 08 00 02 03 01 07 02 05 03 04")),
        )!!
        assertEquals(OppoWearState.WEARING, wear[OppoComponent.LEFT])
        assertEquals(OppoWearState.REMOVED, wear[OppoComponent.RIGHT])
        assertEquals(OppoWearState.IN_CASE, wear[OppoComponent.CASE])
        assertEquals(
            mapOf(WearComponent.LEFT to WearState.WEARING, WearComponent.RIGHT to WearState.REMOVED),
            OppoDomainMapper.toWearReport(wear).values,
        )
    }

    @Test
    fun `ANC parser retains standard compatible and extended mappings`() {
        assertEquals(
            NoiseControlMode.OFF,
            OppoNoiseControlFeature.parseNoiseControl(
                message(hex("AA 0B 00 00 0C 81 40 04 00 00 01 01 08")), OppoAncEncoding.STANDARD,
            )?.mode,
        )
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION,
            OppoNoiseControlFeature.parseNoiseControl(
                message(hex("AA 0B 00 00 0C 81 41 04 00 00 01 01 01")), OppoAncEncoding.COMPATIBLE,
            )?.mode,
        )
        assertEquals(
            NoiseControlMode.ADAPTIVE,
            OppoNoiseControlFeature.parseNoiseControl(
                message(hex("AA 0C 00 00 0C 81 42 05 00 00 01 01 00 08")), OppoAncEncoding.STANDARD,
            )?.mode,
        )
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION_DEEP,
            OppoNoiseControlFeature.parseNoiseControl(
                message(hex("AA 0B 00 00 0C 81 43 04 00 00 01 01 10")), OppoAncEncoding.STANDARD,
            )?.mode,
        )
    }

    @Test
    fun `current feature response parsers preserve exposed UI state`() {
        assertEquals(
            DeviceReport.TransparencyVocalEnhancement(true),
            OppoNoiseControlFeature.parseTransparencyVocalEnhancement(
                message(hex("AA 0B 00 00 04 04 57 04 00 01 01 00 02")),
            ),
        )

        val status = message(hex("AA 0F 00 00 0D 81 33 08 00 00 03 28 01 06 01 11 00"))
        val game = OppoBatchStatusParser.parse(status)!!
        assertEquals(1, game[OppoFeature.GAME_MODE])
        assertEquals(1, game[OppoFeature.LOW_LATENCY])
        assertEquals(0, game[OppoFeature.DUAL_DEVICE])

        val dual = message(hex("AA 0A 00 00 03 84 34 03 00 00 11 01"))
        assertEquals(0, dual.status)
        assertArrayEquals(byteArrayOf(OppoFeature.DUAL_DEVICE.toByte(), 1), dual.payload.copyOfRange(1, 3))
        assertEquals(true, OppoSwitchSetParser.accepted(dual))

        assertEquals(
            listOf(DeviceReport.SpatialAudio(SpatialAudioMode.HEAD_TRACKING)),
            OppoSpatialFeature.parse(message(hex("AA 08 00 00 10 05 35 01 00 02"))),
        )
        val spatialAudioAck = message(hex("AA 08 00 00 22 84 36 01 00 00"))
        assertEquals(OppoCommand.responseOf(OppoCommand.SET_SPATIAL_AUDIO), spatialAudioAck.command)
        assertEquals(0, spatialAudioAck.status)

        val spatialSwitchEcho = message(hex("AA 09 00 00 03 84 37 02 00 1B 01"))
        assertArrayEquals(byteArrayOf(OppoFeature.SPATIAL_SOUND_SWITCH.toByte(), 1), spatialSwitchEcho.payload)
        assertEquals(false, OppoSwitchSetParser.accepted(spatialSwitchEcho))
        assertTrue(OppoSpatialFeature.parse(spatialSwitchEcho).isEmpty())

        assertEquals(
            "oppo:7",
            OppoEqualizerFeature.parse(message(hex("AA 08 00 00 04 05 38 01 00 07")))?.preset?.id,
        )
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION_MEDIUM,
            OppoReports.parseSmartAncLevel(message(hex("AA 0B 00 00 04 02 39 04 00 03 04 01 20"))),
        )
    }

    @Test
    fun `feature parsers reject unrelated or incomplete packets`() {
        assertNull(OppoBatteryFeature.parse(message(hex("AA 08 00 00 04 02 31 01 00 02"))))
        assertNull(OppoWearParser.parse(message(hex("AA 09 00 00 04 02 32 02 00 02 01"))))
        assertTrue(OppoSpatialFeature.parse(message(hex("AA 08 00 00 10 05 35 01 00 03"))).isEmpty())
        assertNull(OppoEqualizerFeature.parse(message(hex("AA 08 00 00 04 05 38 02 00 07"))))
    }
}
