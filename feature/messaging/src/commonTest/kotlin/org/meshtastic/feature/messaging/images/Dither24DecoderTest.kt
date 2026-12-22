package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class Dither24DecoderTest {
    @Test
    fun decodesReferenceGeneratedRasterGoldenPackets() {
        // Generated with the original dither24.html arithmetic encoder:
        // 32x24 raster, six block rows, deterministic luma/Cb/Cr planes.
        val packets = listOf(
            "0050000801532a10dbda4add3d88efff670164c1c8ebeb2d27476a7d80d50fcb5395c50944756d8f32d915",
            "015000041e324331ccbb6ad073afcc6ceb6ca62199f1e2d3c958f4f318c176fc42",
            "025000042f0190ccbc8a61757a7fdfcf06f4f11c760a8f3d4fcb28dfd820e48a",
            "035000043e124331ccbb6ad073b03314b2d590addeed7e6c810e3e6c9bc2e373",
            "0450000445c684a2c4c43d61a1251262d2423c2d568a56f7590ed9ee79cbf7",
        ).map(::hexBytes)

        val decoded = Dither24Decoder.decode(packets) as Dither24Decoder.DecodedImage.Raster

        assertEquals(32, decoded.width)
        assertEquals(24, decoded.height)
        assertEquals(0, decoded.missingRows)
        assertContentEquals(
            IntArray(32 * 24) { index -> (index % 32 + index / 32) % 16 },
            decoded.luma,
        )
        assertContentEquals(IntArray(8 * 6) { index -> (index * 3) % 15 }, decoded.cb)
        assertContentEquals(IntArray(8 * 6) { index -> (14 - index + 15) % 15 }, decoded.cr)
    }


    @Test
    fun decodesReferenceGeneratedVectorGoldenPackets() {
        // Generated with the original dither24.html arithmetic encoder:
        // 128x96 grid, 8-pixel cells, no contours, deterministic chroma planes.
        val packets = listOf(
            "20500d285a96dc0600a1679c3c238f67a03b195efcdb3567285fee54874fd861520a1a1c2734421060163a84397c46",
            "21500d285a96dc0608c1f7e56d5b789675a77e414577963e02137a8b2746e79b8c5fa3db610440dcc01bc935ea9104",
            "22500d285a96dc0410f6e70f092ea948af2e1aeb3d95392f21218f25382ac07b9e344d135242",
            "23500d285a96dc041915e70f092ea948af2e1aeb3dc1abffdf9f3c1112694f015794a0b674",
            "24500d285a96dc042139f95b56aec959d79bf73cb8ded4031b796b9548bd2f63ef816e36a4ba",
        ).map(::hexBytes)

        val decoded = Dither24Decoder.decode(packets) as Dither24Decoder.DecodedImage.Vector

        assertEquals(128, decoded.width)
        assertEquals(96, decoded.height)
        assertEquals(8, decoded.cellSize)
        assertEquals(listOf(40, 90, 150, 220), decoded.tones)
        assertEquals(0, decoded.missingChromaRows)
        assertEquals(0, decoded.contours.size)
        assertContentEquals(IntArray(16 * 12) { index -> (index * 5 + 2) % 15 }, decoded.cb)
        assertContentEquals(IntArray(16 * 12) { index -> (14 - index + 15) % 15 }, decoded.cr)
    }

    private fun hexBytes(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
