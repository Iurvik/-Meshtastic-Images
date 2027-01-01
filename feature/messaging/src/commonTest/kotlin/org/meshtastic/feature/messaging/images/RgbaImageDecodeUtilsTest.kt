package org.meshtastic.feature.messaging.images

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RgbaImageDecodeUtilsTest {
    @Test
    fun keepsSmallImageDimensions() {
        assertEquals(640 to 480, decodedImageSize(640, 480, 768))
    }

    @Test
    fun scalesLargeImageWithoutChangingAspectRatio() {
        assertEquals(768 to 384, decodedImageSize(4000, 2000, 768))
        assertEquals(384 to 768, decodedImageSize(2000, 4000, 768))
    }

    @Test
    fun roundsVeryThinImagesToAtLeastOnePixel() {
        assertEquals(768 to 1, decodedImageSize(10000, 1, 768))
    }

    @Test
    fun compositesPremultipliedPixelsOverWhite() {
        val pixels = byteArrayOf(
            0x00, 0x00, 0x00, 0x00,
            0x40, 0x20, 0x10, 0x80.toByte(),
            0x10, 0x20, 0x30, 0xFF.toByte(),
        )

        compositePremultipliedRgbaOnWhite(pixels)

        assertContentEquals(
            byteArrayOf(
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
                0xBF.toByte(), 0x9F.toByte(), 0x8F.toByte(), 0xFF.toByte(),
                0x10, 0x20, 0x30, 0xFF.toByte(),
            ),
            pixels,
        )
    }

    @Test
    fun mapsExifOrientationValuesToEncodedOrigins() {
        for (orientation in 1..8) {
            assertEquals(orientation, encodedOriginFromExifOrientation(orientation))
        }
        assertEquals(1, encodedOriginFromExifOrientation(0))
        assertEquals(1, encodedOriginFromExifOrientation(9))
    }

    @Test
    fun appliesEveryEncodedOriginToAsymmetricRgbaGrid() {
        val source = ByteArray(2 * 3 * 4)
        for (pixel in 0 until 6) source[pixel * 4] = (pixel + 1).toByte()

        val expected = listOf(
            listOf(1, 2, 3, 4, 5, 6),
            listOf(2, 1, 4, 3, 6, 5),
            listOf(6, 5, 4, 3, 2, 1),
            listOf(5, 6, 3, 4, 1, 2),
            listOf(1, 3, 5, 2, 4, 6),
            listOf(5, 3, 1, 6, 4, 2),
            listOf(6, 4, 2, 5, 3, 1),
            listOf(2, 4, 6, 1, 3, 5),
        )

        for (origin in 1..8) {
            val oriented = orientRgbaPixels(source, 2, 3, origin)
            val swapsDimensions = origin >= 5
            assertEquals(if (swapsDimensions) 3 else 2, oriented.width, "origin=$origin width")
            assertEquals(if (swapsDimensions) 2 else 3, oriented.height, "origin=$origin height")
            assertEquals(
                expected[origin - 1],
                oriented.pixels.filterIndexed { index, _ -> index % 4 == 0 }.map { it.toInt() and 0xFF },
                "origin=$origin pixel order",
            )
        }
    }

    @Test
    fun rejectsInvalidDimensionsOriginsAndPixelBuffers() {
        assertFailsWith<IllegalArgumentException> { decodedImageSize(0, 10, 768) }
        assertFailsWith<IllegalArgumentException> { compositePremultipliedRgbaOnWhite(byteArrayOf(1, 2, 3)) }
        assertFailsWith<IllegalArgumentException> { orientRgbaPixels(byteArrayOf(1, 2, 3), 1, 1, 1) }
        assertFailsWith<IllegalArgumentException> { orientRgbaPixels(byteArrayOf(0, 0, 0, 0), 1, 1, 0) }
    }
}
