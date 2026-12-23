package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Dither24ImageComposerPipelineTest {
    @Test
    fun selectedRepresentationProducesCompletePreviewAndPacketSet() {
        val width = 96
        val height = 72
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = (y * width + x) * 4
                val value = when {
                    (x - 48) * (x - 48) + (y - 36) * (y - 36) < 18 * 18 -> 32
                    x in 12..36 && y in 12..60 -> 112
                    x > 58 && y > 42 -> 208
                    else -> 244
                }
                rgba[offset] = value.toByte()
                rgba[offset + 1] = (value * 3 / 4).toByte()
                rgba[offset + 2] = (value * 2 / 3).toByte()
                rgba[offset + 3] = 0xFF.toByte()
            }
        }

        val result = Dither24ImageComposerPipeline.encode(
            rgba = rgba,
            sourceWidth = width,
            sourceHeight = height,
            packetCount = 5,
        )

        assertEquals(5, result.packets.size)
        assertTrue(result.packets.all { it.size <= 192 })
        assertEquals(result.packets.sumOf { it.size }, result.encodedBytes)
        val decoded = Dither24Decoder.decode(result.packets)
        when (decoded) {
            is Dither24Decoder.DecodedImage.Raster -> assertEquals(0, decoded.image.missingRows)
            is Dither24Decoder.DecodedImage.Vector -> assertEquals(0, decoded.image.missingRows)
        }
        assertTrue(result.preview.width > 0)
        assertTrue(result.preview.height > 0)
        assertEquals(result.preview.width * result.preview.height * 4, result.preview.pixels.size)
    }
}
