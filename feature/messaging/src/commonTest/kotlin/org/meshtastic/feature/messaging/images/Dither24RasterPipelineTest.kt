package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24RasterPipeline
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Dither24RasterPipelineTest {
    @Test
    fun automaticRasterPipelineProducesDecodablePacketSet() {
        val width = 64
        val height = 48
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = (y * width + x) * 4
                val value = ((x * 3 + y * 5) % 256).toByte()
                rgba[index] = value
                rgba[index + 1] = ((value.toInt() and 0xFF) / 2).toByte()
                rgba[index + 2] = (255 - (value.toInt() and 0xFF)).toByte()
                rgba[index + 3] = 0xFF.toByte()
            }
        }

        val encoded = Dither24RasterPipeline.encode(
            rgba = rgba,
            sourceWidth = width,
            sourceHeight = height,
            packetCount = 5,
            portrait = false,
        )

        assertEquals(5, encoded.packets.size)
        assertTrue(encoded.qualityIndex in 0..32)
        assertTrue(encoded.packets.all { it.size <= 192 })
        val decoded = Dither24Decoder.decodeRaster(encoded.packets)
        assertEquals(0, decoded.missingRows)
        assertContentEquals(encoded.image.luminance, decoded.luminance)
        assertContentEquals(encoded.image.chromaBlue, decoded.chromaBlue)
        assertContentEquals(encoded.image.chromaRed, decoded.chromaRed)
    }

    @Test
    fun preparationCropsToLandscapeAndCompositesTransparencyOverWhite() {
        val rgba = ByteArray(20 * 20 * 4)
        for (index in 0 until 20 * 20) {
            rgba[index * 4] = 0
            rgba[index * 4 + 1] = 0
            rgba[index * 4 + 2] = 0
            rgba[index * 4 + 3] = 0
        }
        val image = Dither24RasterPipeline.prepare(
            rgba = rgba,
            sourceWidth = 20,
            sourceHeight = 20,
            qualityIndex = 0,
            portrait = false,
        )

        assertEquals(32, image.width)
        assertEquals(24, image.height)
        assertTrue(image.luminance.all { it == 15 })
    }
}
