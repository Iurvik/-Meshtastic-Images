package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24Encoder
import org.meshtastic.core.repository.images.Dither24Codec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Byte-level fixtures were generated with the original dither24.html JavaScript encoder. */
class Dither24EncoderTest {
    @Test
    fun rasterEncoderProducesPacketsAcceptedByReferenceDecoder() {
        val source = Dither24Decoder.RasterImage(
            width = 32,
            height = 24,
            blockWidth = 8,
            blockHeight = 6,
            luminance = IntArray(32 * 24) { index ->
                val x = index % 32
                val y = index / 32
                (x * 3 + y * 5 + (x * y) % 7) % 16
            },
            chromaBlue = IntArray(8 * 6) { index -> (index % 8 + 2 * (index / 8)) % 15 },
            chromaRed = IntArray(8 * 6) { index -> (3 * (index % 8) + index / 8) % 15 },
            missingRows = 0,
            receivedRows = BooleanArray(6) { true },
        )
        val packets = Dither24Encoder.encodeRaster(
            source, 5, listOf(listOf(0), listOf(1), listOf(2), listOf(3), listOf(4, 5)),
        )

        assertEquals(5, packets.size)
        assertEquals(
            listOf(81 to 2297109552L, 73 to 246226290L, 90 to 2614406888L, 80 to 3123765185L, 155 to 2331867723L),
            packets.map { it.size to packetCrc32(it) },
            "Raster packets must match the reference JavaScript encoder byte-for-byte",
        )
        packets.forEach { packet ->
            assertEquals(Dither24Codec.Mode.RASTER, Dither24Codec.decodePacket(packet).mode)
        }
        val decoded = Dither24Decoder.decodeRaster(packets)
        assertContentEquals(source.luminance, decoded.luminance)
        assertContentEquals(source.chromaBlue, decoded.chromaBlue)
        assertContentEquals(source.chromaRed, decoded.chromaRed)
    }

    @Test
    fun vectorEncoderProducesPacketsAcceptedByReferenceDecoder() {
        val source = Dither24Decoder.VectorImage(
            gridWidth = 64,
            gridHeight = 48,
            cellSize = 8,
            toneValues = intArrayOf(32, 96, 160, 224),
            layers = listOf(emptyList(), emptyList(), emptyList()),
            chromaBlue = IntArray(8 * 6) { index -> (index % 8 + 2 * (index / 8)) % 15 },
            chromaRed = IntArray(8 * 6) { index -> (3 * (index % 8) + index / 8) % 15 },
            missingRows = 0,
            receivedRows = BooleanArray(6) { true },
        )
        val contour = Dither24Encoder.Contour(
            layer = 1,
            points = listOf(
                Dither24Decoder.Point(8, 8),
                Dither24Decoder.Point(20, 8),
                Dither24Decoder.Point(20, 18),
                Dither24Decoder.Point(8, 18),
            ),
        )
        val packets = Dither24Encoder.encodeVector(
            source,
            5,
            listOf(listOf(contour), emptyList(), emptyList(), emptyList(), emptyList()),
            listOf(listOf(0), listOf(1), listOf(2), listOf(3), listOf(4, 5)),
        )

        assertEquals(5, packets.size)
        assertEquals(
            listOf(21 to 2203425169L, 16 to 546186626L, 17 to 349251140L, 17 to 1408320748L, 24 to 4152177949L),
            packets.map { it.size to packetCrc32(it) },
            "Vector packets must match the reference JavaScript encoder byte-for-byte",
        )
        packets.forEach { packet ->
            assertEquals(Dither24Codec.Mode.VECTOR, Dither24Codec.decodePacket(packet).mode)
        }
        val decoded = Dither24Decoder.decodeVector(packets)
        assertEquals(listOf(contour.points), decoded.layers[1])
        assertContentEquals(source.chromaBlue, decoded.chromaBlue)
        assertContentEquals(source.chromaRed, decoded.chromaRed)
        assertContentEquals(source.toneValues, decoded.toneValues)
    }
    private fun packetCrc32(bytes: ByteArray): Long {
        var crc = 0xFFFF_FFFFL
        bytes.forEach { byte ->
            crc = crc xor (byte.toInt() and 0xFF).toLong()
            repeat(8) {
                crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xEDB8_8320L else crc ushr 1
            }
        }
        return crc xor 0xFFFF_FFFFL
    }
}
