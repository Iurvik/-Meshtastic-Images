package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24VectorPipeline
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Dither24VectorPipelineTest {
    @Test
    fun automaticVectorPipelineProducesDecodablePacketSet() {
        val width = 96
        val height = 72
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = (y * width + x) * 4
                val value = when {
                    (x - 48) * (x - 48) + (y - 36) * (y - 36) < 18 * 18 -> 35
                    x in 12..36 && y in 12..60 -> 110
                    x > 58 && y > 42 -> 205
                    else -> 245
                }
                rgba[index] = value.toByte()
                rgba[index + 1] = (value * 3 / 4).toByte()
                rgba[index + 2] = (value * 2 / 3).toByte()
                rgba[index + 3] = 0xFF.toByte()
            }
        }

        val encoded = Dither24VectorPipeline.encode(
            rgba = rgba,
            sourceWidth = width,
            sourceHeight = height,
            packetCount = 5,
            portrait = false,
            workingLongSide = 96,
            gridLongSide = 64,
        )

        assertEquals(5, encoded.packets.size)
        assertTrue(encoded.packets.all { it.size <= 192 })
        assertTrue(encoded.contourCount >= encoded.includedContours)
        assertTrue(encoded.includedContours > 0)
        val decoded = Dither24Decoder.decodeVector(encoded.packets)
        assertEquals(0, decoded.missingRows)
        assertEquals(encoded.image.gridWidth, decoded.gridWidth)
        assertEquals(encoded.image.gridHeight, decoded.gridHeight)
        assertEquals(encoded.image.cellSize, decoded.cellSize)
        assertContentEquals(encoded.image.toneValues, decoded.toneValues)
        assertContentEquals(encoded.image.chromaBlue, decoded.chromaBlue)
        assertContentEquals(encoded.image.chromaRed, decoded.chromaRed)
        assertEquals(encoded.image.layers, decoded.layers)
    }

    @Test
    fun transparentFlatImageProducesValidVectorTransfer() {
        val rgba = ByteArray(40 * 40 * 4)
        val encoded = Dither24VectorPipeline.encode(
            rgba = rgba,
            sourceWidth = 40,
            sourceHeight = 40,
            packetCount = 5,
            portrait = false,
            workingLongSide = 96,
            gridLongSide = 64,
        )
        assertEquals(5, encoded.packets.size)
        assertTrue(encoded.packets.all { it.size <= 192 })
        val decoded = Dither24Decoder.decodeVector(encoded.packets)
        assertEquals(0, decoded.missingRows)
        assertContentEquals(encoded.image.toneValues, decoded.toneValues)
    }
}
