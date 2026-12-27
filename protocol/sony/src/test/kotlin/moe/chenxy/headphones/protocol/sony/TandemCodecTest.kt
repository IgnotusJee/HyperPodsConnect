package moe.chenxy.headphones.protocol.sony

import moe.chenxy.headphones.protocol.sony.frame.TandemCodec
import moe.chenxy.headphones.protocol.sony.frame.TandemDecodeResult
import moe.chenxy.headphones.protocol.sony.frame.TandemFrame
import moe.chenxy.headphones.protocol.sony.frame.TandemStreamDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TandemCodecTest {
    @Test
    fun `encodes protocol-info query with unsigned checksum`() {
        val encoded = TandemCodec.encode(TandemFrame(0x0C, 0, byteArrayOf(0, 0)))

        assertArrayEquals(
            "3E0C000000000200000E3C".hex(),
            encoded,
        )
    }

    @Test
    fun `escapes every reserved byte in body`() {
        val encoded = TandemCodec.encode(
            TandemFrame(0x0C, 1, byteArrayOf(0x3C, 0x3D, 0x3E)),
        )

        assertArrayEquals(
            "3E0C01000000033D2C3D2D3D2EC73C".hex(),
            encoded,
        )
    }

    @Test
    fun `stream decoder survives noise fragmentation and concatenation`() {
        val first = TandemCodec.encode(TandemFrame(0x0C, 0, byteArrayOf(0, 0)))
        val second = TandemCodec.encode(TandemFrame(0x01, 1, byteArrayOf()))
        val decoder = TandemStreamDecoder()

        assertTrue(decoder.feed(byteArrayOf(1, 2, 3) + first.copyOfRange(0, 4)).isEmpty())
        val results = decoder.feed(first.copyOfRange(4, first.size) + second)
            .filterIsInstance<TandemDecodeResult.Frame>()

        assertEquals(2, results.size)
        assertEquals(TandemFrame(0x0C, 0, byteArrayOf(0, 0)), results[0].value)
        assertEquals(TandemFrame(0x01, 1, byteArrayOf()), results[1].value)
    }

    @Test
    fun `a start marker after an interrupted escape recovers at every split`() {
        val expected = TandemFrame(0x0C, 1, byteArrayOf(0x3C, 0x3D, 0x3E))
        val bytes = byteArrayOf(0x3E, 0x3D) + TandemCodec.encode(expected)

        for (split in 0..bytes.size) {
            val decoder = TandemStreamDecoder()
            val results = decoder.feed(bytes.copyOfRange(0, split)) +
                decoder.feed(bytes.copyOfRange(split, bytes.size))

            assertEquals("split at $split", 2, results.size)
            assertTrue(results[0] is TandemDecodeResult.Rejected)
            assertEquals(TandemDecodeResult.Frame(expected), results[1])
        }
    }

    @Test
    fun `malformed escapes and oversized bodies do not consume following frames`() {
        val expected = TandemFrame(0x0C, 1, byteArrayOf(0x3E))
        val encoded = TandemCodec.encode(expected)
        val decoder = TandemStreamDecoder(maxBodyLength = 8)

        val results = decoder.feed(
            byteArrayOf(0x3E, 0x3D, 0x10, 0x3E) + ByteArray(9) + encoded + encoded,
        )

        assertEquals(4, results.size)
        assertTrue(results[0] is TandemDecodeResult.Rejected)
        assertTrue(results[1] is TandemDecodeResult.Rejected)
        assertEquals(listOf(TandemDecodeResult.Frame(expected), TandemDecodeResult.Frame(expected)), results.drop(2))
    }

    @Test
    fun `reset drops an unfinished frame and escape state`() {
        val expected = TandemFrame(0x0C, 1, byteArrayOf(0x3E))
        val encoded = TandemCodec.encode(expected)
        val decoder = TandemStreamDecoder()
        val escape = encoded.indexOf(0x3D.toByte())

        assertTrue(decoder.feed(encoded.copyOfRange(0, escape + 1)).isEmpty())
        decoder.reset()
        assertTrue(decoder.feed(encoded.copyOfRange(escape + 1, encoded.size)).isEmpty())
        assertEquals(TandemDecodeResult.Frame(expected), decoder.feed(encoded).single())
    }

    @Test
    fun `rejects bad checksum without producing a frame`() {
        val corrupted = "3E0C000000000200000F3C".hex()
        val result = TandemStreamDecoder().feed(corrupted).single()

        assertTrue(result is TandemDecodeResult.Rejected)
    }

    @Test
    fun `official static fixture contains only valid frames`() {
        val lines = requireNotNull(
            javaClass.getResourceAsStream(
                "/fixtures/sony/official-static/phase8-readonly.hex",
            ),
        ).bufferedReader().readLines()
        val frames = lines.filterNot { it.isBlank() || it.startsWith("#") }

        assertEquals(4, frames.size)
        frames.forEach { line ->
            val result = TandemStreamDecoder().feed(line.hex()).single()
            assertTrue("$line -> $result", result is TandemDecodeResult.Frame)
        }
    }

    @Test
    fun `sanitized WH-1000XM4 capture contains valid frames and no capability response`() {
        val lines = requireNotNull(
            javaClass.getResourceAsStream(
                "/fixtures/sony/device-capture/wh-1000xm4-2.5.1/wh-1000xm4-readonly.hex",
            ),
        ).bufferedReader().readLines()
        val frames = lines.filterNot { it.isBlank() || it.startsWith("#") }
            .map { line ->
                val result = TandemStreamDecoder().feed(line.hex()).single()
                assertTrue("$line -> $result", result is TandemDecodeResult.Frame)
                (result as TandemDecodeResult.Frame).value
            }

        assertEquals(10, frames.size)
        assertTrue(
            frames.none { frame ->
                (frame.payload.firstOrNull()?.toInt()?.and(0xFF)) == 0x03
            },
        )
    }

    @Test
    fun `sanitized LinkBuds S GATT capture contains valid frames and no capability response`() {
        val lines = requireNotNull(
            javaClass.getResourceAsStream(
                "/fixtures/sony/device-capture/linkbuds-s-4.2.1/" +
                    "linkbuds-s-gatt-readonly.hex",
            ),
        ).bufferedReader().readLines()
        val frames = lines.filterNot { it.isBlank() || it.startsWith("#") }
            .map { line ->
                val result = TandemStreamDecoder().feed(line.hex()).single()
                assertTrue("$line -> $result", result is TandemDecodeResult.Frame)
                (result as TandemDecodeResult.Frame).value
            }

        assertEquals(14, frames.size)
        assertTrue(
            frames.none { frame ->
                (frame.payload.firstOrNull()?.toInt()?.and(0xFF)) == 0x03
            },
        )
    }

    @Test
    fun `sanitized LinkBuds S ambient level capture proves boundaries and restoration`() {
        val lines = requireNotNull(
            javaClass.getResourceAsStream(
                "/fixtures/sony/device-capture/linkbuds-s-4.2.1/" +
                    "linkbuds-s-ambient-level.hex",
            ),
        ).bufferedReader().readLines()
        val frames = lines.filterNot { it.isBlank() || it.startsWith("#") }
            .map { line ->
                val result = TandemStreamDecoder().feed(line.hex()).single()
                assertTrue("$line -> $result", result is TandemDecodeResult.Frame)
                (result as TandemDecodeResult.Frame).value
            }

        assertEquals(30, frames.size)
        val ncasmFrames = frames.filter { frame ->
            frame.payload.size == 7 &&
                (frame.payload[1].toInt() and 0xFF) == 0x17
        }
        ncasmFrames.forEach { frame ->
            assertEquals(0x01, frame.payload[3].toInt() and 0xFF)
            assertEquals(0x01, frame.payload[4].toInt() and 0xFF)
            assertEquals(0x00, frame.payload[5].toInt() and 0xFF)
            assertTrue((frame.payload[6].toInt() and 0xFF) in 1..20)
        }

        val committedLevels = ncasmFrames.filter { frame ->
            (frame.payload[0].toInt() and 0xFF) == 0x68 &&
                (frame.payload[2].toInt() and 0xFF) == 0x01
        }.map { frame -> frame.payload[6].toInt() and 0xFF }
        val notifiedLevels = ncasmFrames.filter { frame ->
            (frame.payload[0].toInt() and 0xFF) == 0x69
        }.map { frame -> frame.payload[6].toInt() and 0xFF }
        val transientLevels = ncasmFrames.filter { frame ->
            (frame.payload[0].toInt() and 0xFF) == 0x68 &&
                (frame.payload[2].toInt() and 0xFF) == 0x00
        }.map { frame -> frame.payload[6].toInt() and 0xFF }

        assertEquals(listOf(10, 1, 20, 10), committedLevels)
        assertEquals(listOf(10, 1, 20, 10), notifiedLevels)
        assertTrue(transientLevels.isNotEmpty())
        assertEquals(1, transientLevels.minOrNull())
        assertEquals(20, transientLevels.maxOrNull())
    }
}

private fun String.hex(): ByteArray =
    chunked(2).map { it.toInt(16).toByte() }.toByteArray()
