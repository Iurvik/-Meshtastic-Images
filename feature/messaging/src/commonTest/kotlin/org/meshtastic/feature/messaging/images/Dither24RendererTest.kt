package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24Renderer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Dither24RendererTest {
    @Test
    fun rendersRasterLumaAsGrayscaleWhenChromaIsNeutral() {
        val image = Dither24Decoder.RasterImage(
            width = 8,
            height = 8,
            blockWidth = 2,
            blockHeight = 2,
            luminance = IntArray(64) { it % 16 },
            chromaBlue = IntArray(4) { 7 },
            chromaRed = IntArray(4) { 7 },
            missingRows = 0,
            receivedRows = booleanArrayOf(true, true),
        )

        val rendered = Dither24Renderer.renderRaster(image)

        assertEquals(64, rendered.width)
        assertEquals(64, rendered.height)
        assertEquals(64 * 64 * 4, rendered.pixels.size)
        for (i in 0 until rendered.width * rendered.height) {
            val offset = i * 4
            val red = rendered.pixels[offset].toInt() and 0xFF
            val green = rendered.pixels[offset + 1].toInt() and 0xFF
            val blue = rendered.pixels[offset + 2].toInt() and 0xFF
            assertEquals(red, green)
            assertEquals(red, blue)
            assertEquals(255, rendered.pixels[offset + 3].toInt() and 0xFF)
        }
    }

    @Test
    fun rendersVectorBackgroundUsingFourthTone() {
        val image = Dither24Decoder.VectorImage(
            gridWidth = 64,
            gridHeight = 48,
            cellSize = 16,
            toneValues = intArrayOf(24, 88, 152, 216),
            layers = listOf(emptyList(), emptyList(), emptyList()),
            chromaBlue = IntArray(12) { 7 },
            chromaRed = IntArray(12) { 7 },
            missingRows = 0,
            receivedRows = BooleanArray(3) { true },
        )

        val rendered = Dither24Renderer.renderVector(image)

        assertEquals(512, rendered.width)
        assertEquals(384, rendered.height)
        assertEquals(512 * 384 * 4, rendered.pixels.size)
        for (i in 0 until rendered.width * rendered.height) {
            val offset = i * 4
            assertEquals(216, rendered.pixels[offset].toInt() and 0xFF)
            assertEquals(216, rendered.pixels[offset + 1].toInt() and 0xFF)
            assertEquals(216, rendered.pixels[offset + 2].toInt() and 0xFF)
            assertEquals(255, rendered.pixels[offset + 3].toInt() and 0xFF)
        }
    }

    @Test
    fun rendersSmoothedVectorContourInsideItsLayer() {
        val image = Dither24Decoder.VectorImage(
            gridWidth = 64,
            gridHeight = 48,
            cellSize = 16,
            toneValues = intArrayOf(24, 88, 152, 216),
            layers = listOf(
                listOf(
                    listOf(
                        Dither24Decoder.Point(10, 10),
                        Dither24Decoder.Point(30, 10),
                        Dither24Decoder.Point(20, 30),
                    ),
                ),
                emptyList(),
                emptyList(),
            ),
            chromaBlue = IntArray(12) { 7 },
            chromaRed = IntArray(12) { 7 },
            missingRows = 0,
            receivedRows = BooleanArray(3) { true },
        )

        val rendered = Dither24Renderer.renderVector(image)
        fun redAt(x: Int, y: Int) = rendered.pixels[(y * rendered.width + x) * 4].toInt() and 0xFF

        assertEquals(24, redAt(20 * 8, 15 * 8))
        assertEquals(216, redAt(2 * 8, 2 * 8))
        assertTrue(
            (0 until rendered.width * rendered.height).any { index ->
                val value = rendered.pixels[index * 4].toInt() and 0xFF
                value in 25..215
            },
            "Contour edges should contain partially covered antialiased pixels",
        )
    }

    @Test
    fun rendersOppositeWindingInnerContourAsHole() {
        val image = Dither24Decoder.VectorImage(
            gridWidth = 64,
            gridHeight = 48,
            cellSize = 16,
            toneValues = intArrayOf(24, 88, 152, 216),
            layers = listOf(
                listOf(
                    listOf(
                        Dither24Decoder.Point(8, 8),
                        Dither24Decoder.Point(40, 8),
                        Dither24Decoder.Point(40, 40),
                        Dither24Decoder.Point(8, 40),
                    ),
                    listOf(
                        Dither24Decoder.Point(16, 16),
                        Dither24Decoder.Point(16, 32),
                        Dither24Decoder.Point(32, 32),
                        Dither24Decoder.Point(32, 16),
                    ),
                ),
                emptyList(),
                emptyList(),
            ),
            chromaBlue = IntArray(12) { 7 },
            chromaRed = IntArray(12) { 7 },
            missingRows = 0,
            receivedRows = BooleanArray(3) { true },
        )

        val rendered = Dither24Renderer.renderVector(image)
        fun redAt(x: Int, y: Int) = rendered.pixels[(y * rendered.width + x) * 4].toInt() and 0xFF

        assertEquals(24, redAt(12 * 8, 12 * 8), "Outer contour should be filled")
        assertEquals(216, redAt(24 * 8, 24 * 8), "Opposite-winding inner contour should remain a hole")
    }

    @Test
    fun overlappingSameWindingContoursRemainFilled() {
        val image = Dither24Decoder.VectorImage(
            gridWidth = 64,
            gridHeight = 48,
            cellSize = 16,
            toneValues = intArrayOf(24, 88, 152, 216),
            layers = listOf(
                listOf(
                    listOf(
                        Dither24Decoder.Point(8, 8),
                        Dither24Decoder.Point(28, 8),
                        Dither24Decoder.Point(28, 28),
                        Dither24Decoder.Point(8, 28),
                    ),
                    listOf(
                        Dither24Decoder.Point(20, 20),
                        Dither24Decoder.Point(40, 20),
                        Dither24Decoder.Point(40, 40),
                        Dither24Decoder.Point(20, 40),
                    ),
                ),
                emptyList(),
                emptyList(),
            ),
            chromaBlue = IntArray(12) { 7 },
            chromaRed = IntArray(12) { 7 },
            missingRows = 0,
            receivedRows = BooleanArray(3) { true },
        )

        val rendered = Dither24Renderer.renderVector(image)
        fun redAt(x: Int, y: Int) = rendered.pixels[(y * rendered.width + x) * 4].toInt() and 0xFF

        assertEquals(24, redAt(24 * 8, 24 * 8), "Overlap of same-winding contours should be filled")
        assertEquals(216, redAt(48 * 8, 12 * 8), "Area outside both contours should remain background")
    }

    @Test
    fun rejectsInvalidSaturation() {
        val image = Dither24Decoder.RasterImage(
            width = 8,
            height = 8,
            blockWidth = 2,
            blockHeight = 2,
            luminance = IntArray(64),
            chromaBlue = IntArray(4) { 7 },
            chromaRed = IntArray(4) { 7 },
            missingRows = 0,
            receivedRows = BooleanArray(2) { true },
        )

        assertFailsWith<IllegalArgumentException> {
            Dither24Renderer.renderRaster(image, saturation = Double.NaN)
        }
        assertTrue(image.luminance.all { it in 0..15 })
    }
}
