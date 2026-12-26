package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.protocol.oppo.OppoFixtures.message
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncMode
import moe.chenxy.headphones.protocol.oppo.feature.OppoAncParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoNotificationSupportParser
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoMessageCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Static protocol vectors derived from the official-app implementation.
 * These are not labelled as device-capture fixtures.
 */
class OppoPacketGoldenTest {
    private val hex = OppoFixtures::hex

    @Test
    fun `short command builders match official OPOv1 layout`() {
        assertArrayEquals(
            hex("AA 07 00 00 06 01 F0 00 00"),
            OppoBatteryFeature.query(),
        )
        assertArrayEquals(
            hex("AA 09 00 00 0C 01 F0 02 00 01 01"),
            OppoNoiseControlFeature.query(),
        )
        assertArrayEquals(
            hex("AA 07 00 00 0F 01 F0 00 00"),
            OppoEqualizerFeature.query(),
        )
        assertArrayEquals(
            hex("AA 0A 00 00 05 02 F0 03 00 02 01 03"),
            OppoMessageCodec.encode(
                OppoCommand.SUBSCRIBE_NOTIFICATION_BATCH,
                payload = OppoNotificationSupportParser.subscribePayload(listOf(0x01, 0x03)),
            ),
        )
    }

    @Test
    fun `builder uses official seven bit varint for long frames`() {
        val packet = OppoMessageCodec.encode(0x1234, sequence = 0x56, payload = ByteArray(130) { it.toByte() })

        // Encoded length = 7 + 130 = 137 = 0x89 0x01 as a 7-bit varint.
        assertArrayEquals(hex("AA 89 01 00 00 34 12 56 82 00"), packet.copyOfRange(0, 10))
        assertEquals(140, packet.size)
    }

    @Test
    fun `source derived battery pairs decode with the captured response layout`() {
        val static = message(OppoFixtures.officialSource("battery-response.hex"))
        assertEquals(OppoCommand.responseOf(OppoCommand.QUERY_BATTERY), static.command)
        assertArrayEquals(hex("01 D8 02 57 03 E4"), static.payload)
        assertNull(OppoBatteryFeature.parse(static))

        // The Air5s read-probe response prefixes the component pairs with status and count.
        val response = OppoMessageCodec.encode(
            static.command,
            sequence = static.sequence,
            payload = hex("00 03") + static.payload,
        )
        val result = OppoBatteryFeature.parse(message(response))!!.values

        assertEquals(88, result[BatteryComponent.LEFT]?.level)
        assertTrue(result[BatteryComponent.LEFT]?.charging == true)
        assertEquals(87, result[BatteryComponent.RIGHT]?.level)
        assertFalse(result[BatteryComponent.RIGHT]?.charging == true)
        assertEquals(100, result[BatteryComponent.CASE]?.level)
        assertTrue(result[BatteryComponent.CASE]?.charging == true)
    }

    @Test
    fun `notification handshake response preserves advertised ids`() {
        val response = OppoFixtures.officialSource("notification-support-response.hex")

        assertEquals(listOf(0x01, 0x03, 0xF1), OppoNotificationSupportParser.parse(message(response)))
    }

    @Test
    fun `ANC and EQ parsers reject truncated payload and accept complete source vectors`() {
        val anc = OppoFixtures.officialSource("anc-response.hex")
        val eq = OppoFixtures.officialSource("eq-response.hex")

        assertEquals(OppoAncMode.NOISE_CANCELLATION, OppoAncParser.parse(message(anc)))
        assertEquals("oppo:7", OppoEqualizerFeature.parse(message(eq))?.preset?.id)
        assertNull(OppoAncParser.parse(message(anc.copyOf(anc.size - 1))))
        assertNull(OppoEqualizerFeature.parse(message(eq.copyOf(eq.size - 1))))
    }

    @Test
    fun `failed and incomplete handshake or EQ responses are rejected`() {
        assertNull(OppoNotificationSupportParser.parse(message(hex("AA 0A 00 00 00 82 20 03 00 01 01 03"))))
        assertNull(OppoNotificationSupportParser.parse(message(hex("AA 0A 00 00 00 82 20 03 00 00 02 03"))))
        assertNull(OppoEqualizerFeature.parse(message(hex("AA 09 00 00 0F 81 21 02 00 01 07"))))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `builder rejects payloads that do not fit the inner unsigned short length`() {
        OppoMessageCodec.encode(0x1234, payload = ByteArray(0x10000))
    }
}
