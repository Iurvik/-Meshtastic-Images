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
    fun rejectsInvalidDimensionsAndPixelBuffers() {
        assertFailsWith<IllegalArgumentException> { decodedImageSize(0, 10, 768) }
        assertFailsWith<IllegalArgumentException> { compositePremultipliedRgbaOnWhite(byteArrayOf(1, 2, 3)) }
    }
}
