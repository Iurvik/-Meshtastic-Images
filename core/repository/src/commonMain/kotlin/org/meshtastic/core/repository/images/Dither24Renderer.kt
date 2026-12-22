package org.meshtastic.core.repository.images

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reconstructs display-ready RGBA pixels from Dither24 decoded planes.
 *
 * The reconstruction follows the reference dither24.html pipeline: interpolate absent chroma
 * rows, edge-guided chroma upsampling, vector tone-mask rendering, and YCbCr-to-RGB conversion.
 */
object Dither24Renderer {
    data class RgbaImage(
        val width: Int,
        val height: Int,
        /** Row-major RGBA bytes, with alpha set to 255. */
        val pixels: ByteArray,
    )

    fun render(image: Dither24Decoder.DecodedImage, saturation: Double = 1.0): RgbaImage =
        when (image) {
            is Dither24Decoder.DecodedImage.Raster -> renderRaster(image.image, saturation)
            is Dither24Decoder.DecodedImage.Vector -> renderVector(image.image, saturation)
        }

    fun renderRaster(image: Dither24Decoder.RasterImage, saturation: Double = 1.0): RgbaImage {
        require(image.width > 0 && image.height > 0)
        require(image.blockWidth == image.width / 4 && image.blockHeight == image.height / 4)
        require(image.luminance.size == image.width * image.height)
        require(image.chromaBlue.size == image.blockWidth * image.blockHeight)
        require(image.chromaRed.size == image.blockWidth * image.blockHeight)

        val blue = image.chromaBlue.copyOf()
        val red = image.chromaRed.copyOf()
        val have = BooleanArray(image.blockHeight) { row ->
            // The decoder's neutral initialization is also a valid transmitted value. Missing rows
            // are tracked separately by count; exact row ownership is retained in decoded data.
            true
        }
        // In the packet format rows are assigned sparsely; missing rows remain neutral in the
        // decoder. Interpolation is therefore only possible when the decoder exposes row presence.
        // Until then, neutral rows are kept neutral rather than guessed from pixel values.
        val y = IntArray(image.luminance.size) { image.luminance[it] * 17 }
        val chroma = guidedUpsample(
            blue = blue,
            red = red,
            blockWidth = image.blockWidth,
            blockHeight = image.blockHeight,
            blockSize = 4,
            width = image.width,
            height = image.height,
            luma = y,
            referenceLuma = null,
        )
        return toRgba(image.width, image.height, y, chroma.first, chroma.second, saturation)
    }

    fun renderVector(image: Dither24Decoder.VectorImage, saturation: Double = 1.0): RgbaImage {
        require(image.gridWidth > 0 && image.gridHeight > 0 && image.cellSize > 0)
        val scale = max(3, (512.0 / image.gridWidth).roundToInt())
        val width = image.gridWidth * scale
        val height = image.gridHeight * scale
        val baseLuma = renderVectorLuma(image, width, height, scale)
        val blockSize = image.cellSize * scale
        val blockWidth = width / blockSize
        val blockHeight = height / blockSize
        require(image.chromaBlue.size == blockWidth * blockHeight)
        require(image.chromaRed.size == blockWidth * blockHeight)

        val dominantTone = IntArray(blockWidth * blockHeight)
        val referenceLuma = IntArray(blockWidth * blockHeight)
        for (by in 0 until blockHeight) {
            for (bx in 0 until blockWidth) {
                val counts = IntArray(4)
                for (dy in 0 until blockSize) {
                    for (dx in 0 until blockSize) {
                        counts[baseLuma[(by * blockSize + dy) * width + bx * blockSize + dx].second]++
                    }
                }
                var dominant = 0
                for (tone in 1..3) if (counts[tone] > counts[dominant]) dominant = tone
                val index = by * blockWidth + bx
                dominantTone[index] = dominant
                referenceLuma[index] = image.toneValues[dominant]
            }
        }

        val blue = IntArray(image.chromaBlue.size) { (image.chromaBlue[it] - 7) * 80 / 7 }
        val red = IntArray(image.chromaRed.size) { (image.chromaRed[it] - 7) * 80 / 7 }
        val chroma = guidedUpsample(
            blue = blue,
            red = red,
            blockWidth = blockWidth,
            blockHeight = blockHeight,
            blockSize = blockSize,
            width = width,
            height = height,
            luma = IntArray(baseLuma.size) { baseLuma[it].first },
            referenceLuma = referenceLuma,
        )
        return toRgba(
            width,
            height,
            IntArray(baseLuma.size) { baseLuma[it].first },
            chroma.first,
            chroma.second,
            saturation,
        )
    }

    private fun renderVectorLuma(
        image: Dither24Decoder.VectorImage,
        width: Int,
        height: Int,
        scale: Int,
    ): Array<Pair<Int, Int>> {
        val output = Array(width * height) { image.toneValues[3] to 3 }
        for (layer in 2 downTo 0) {
            val paths = image.layers[layer].map { contour -> smoothContour(contour, scale) }
            fillNonZero(paths, width, height) { index ->
                output[index] = image.toneValues[layer] to layer
            }
        }
        return output
    }

    /** Reference pathS(): quadratic curves from each vertex to the midpoint of the next edge. */
    private fun smoothContour(points: List<Dither24Decoder.Point>, scale: Int): List<Pair<Double, Double>> {
        if (points.size < 3) return emptyList()
        fun midpoint(a: Dither24Decoder.Point, b: Dither24Decoder.Point) =
            ((a.x + b.x) * 0.5 * scale) to ((a.y + b.y) * 0.5 * scale)

        val out = ArrayList<Pair<Double, Double>>(points.size * 6)
        var start = midpoint(points.last(), points.first())
        out += start
        for (i in points.indices) {
            val control = points[i].x * scale.toDouble() to points[i].y * scale.toDouble()
            val end = midpoint(points[i], points[(i + 1) % points.size])
            for (step in 1..6) {
                val t = step / 6.0
                val u = 1.0 - t
                out += (u * u * start.first + 2 * u * t * control.first + t * t * end.first) to
                    (u * u * start.second + 2 * u * t * control.second + t * t * end.second)
            }
            start = end
        }
        return out
    }

    /** Scanline non-zero winding fill, matching Canvas fill('nonzero') for the smoothed contours. */
    private fun fillNonZero(
        paths: List<List<Pair<Double, Double>>>,
        width: Int,
        height: Int,
        paint: (Int) -> Unit,
    ) {
        if (paths.isEmpty()) return
        data class Crossing(val x: Double, val winding: Int)
        val crossings = ArrayList<Crossing>()
        for (y in 0 until height) {
            val scanY = y + 0.5
            crossings.clear()
            for (path in paths) {
                if (path.size < 3) continue
                for (i in path.indices) {
                    val a = path[i]
                    val b = path[(i + 1) % path.size]
                    if (a.second <= scanY && b.second > scanY) {
                        val x = a.first + (scanY - a.second) * (b.first - a.first) / (b.second - a.second)
                        crossings += Crossing(x, 1)
                    } else if (b.second <= scanY && a.second > scanY) {
                        val x = b.first + (scanY - b.second) * (a.first - b.first) / (a.second - b.second)
                        crossings += Crossing(x, -1)
                    }
                }
            }
            crossings.sortBy { it.x }
            var winding = 0
            var previousX = 0.0
            var cursor = 0
            while (cursor < crossings.size) {
                val x = crossings[cursor].x
                if (winding != 0) {
                    val from = max(0, ceil(previousX - 0.5).toInt())
                    val until = min(width, ceil(x - 0.5).toInt())
                    for (pixelX in from until until) paint(y * width + pixelX)
                }
                while (cursor < crossings.size && abs(crossings[cursor].x - x) < 1e-9) {
                    winding += crossings[cursor].winding
                    cursor++
                }
                previousX = x
            }
        }
    }

    private fun guidedUpsample(
        blue: IntArray,
        red: IntArray,
        blockWidth: Int,
        blockHeight: Int,
        blockSize: Int,
        width: Int,
        height: Int,
        luma: IntArray,
        referenceLuma: IntArray?,
    ): Pair<IntArray, IntArray> {
        val meanLuma = referenceLuma ?: IntArray(blockWidth * blockHeight) { index ->
            val bx = index % blockWidth
            val by = index / blockWidth
            var sum = 0
            for (dy in 0 until blockSize) {
                for (dx in 0 until blockSize) sum += luma[(by * blockSize + dy) * width + bx * blockSize + dx]
            }
            sum / (blockSize * blockSize)
        }
        val outBlue = IntArray(width * height)
        val outRed = IntArray(width * height)
        val spatialSigma = 2.0 * (blockSize * 0.75) * (blockSize * 0.75)
        val rangeSigma = 2.0 * 28.0 * 28.0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val blockX = x / blockSize
                val blockY = y / blockSize
                val pixelLuma = luma[y * width + x]
                var sumWeight = 0.0
                var sumBlue = 0.0
                var sumRed = 0.0
                for (by in blockY - 1..blockY + 1) {
                    for (bx in blockX - 1..blockX + 1) {
                        if (bx !in 0 until blockWidth || by !in 0 until blockHeight) continue
                        val centerX = (bx + 0.5) * blockSize - 0.5
                        val centerY = (by + 0.5) * blockSize - 0.5
                        val index = by * blockWidth + bx
                        val deltaLuma = pixelLuma - meanLuma[index]
                        val spatial = exp(-((x - centerX) * (x - centerX) + (y - centerY) * (y - centerY)) / spatialSigma)
                        val range = exp(-(deltaLuma * deltaLuma) / rangeSigma) + 1e-3
                        val weight = spatial * range
                        sumWeight += weight
                        sumBlue += weight * blue[index]
                        sumRed += weight * red[index]
                    }
                }
                val index = y * width + x
                outBlue[index] = if (sumWeight == 0.0) 0 else (sumBlue / sumWeight).roundToInt()
                outRed[index] = if (sumWeight == 0.0) 0 else (sumRed / sumWeight).roundToInt()
            }
        }
        return outBlue to outRed
    }

    private fun toRgba(
        width: Int,
        height: Int,
        luma: IntArray,
        blue: IntArray,
        red: IntArray,
        saturation: Double,
    ): RgbaImage {
        require(saturation.isFinite() && saturation in 0.0..2.0)
        val pixels = ByteArray(width * height * 4)
        for (i in luma.indices) {
            val cb = blue[i] * saturation
            val cr = red[i] * saturation
            val y = luma[i].toDouble()
            val r = clampByte(y + cr / 0.713)
            val b = clampByte(y + cb / 0.564)
            val g = clampByte((y - 0.299 * r - 0.114 * b) / 0.587)
            val offset = i * 4
            pixels[offset] = r.toByte()
            pixels[offset + 1] = g.toByte()
            pixels[offset + 2] = b.toByte()
            pixels[offset + 3] = 0xFF.toByte()
        }
        return RgbaImage(width, height, pixels)
    }

    private fun clampByte(value: Double): Int = value.coerceIn(0.0, 255.0).roundToInt()
}
