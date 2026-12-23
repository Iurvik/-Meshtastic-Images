package org.meshtastic.core.repository.images

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reconstructs display-ready RGBA pixels from Dither24 decoded planes.
 *
 * The reconstruction follows the reference dither24.html pipeline: edge-guided chroma
 * upsampling, vector tone-mask rendering, and YCbCr-to-RGB conversion.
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
        val y = FloatArray(image.luminance.size) { image.luminance[it] * 17f }
        val chroma = guidedUpsample(
            blue = DoubleArray(blue.size) { (blue[it] - 7) * 80.0 / 7.0 },
            red = DoubleArray(red.size) { (red[it] - 7) * 80.0 / 7.0 },
            blockWidth = image.blockWidth,
            blockHeight = image.blockHeight,
            blockSize = 4,
            width = image.width,
            height = image.height,
            luma = y,
            referenceLuma = null,
        )
        return restoreRaster(toRgba(image.width, image.height, y, chroma.first, chroma.second, saturation))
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

                val referenceLuma = FloatArray(blockWidth * blockHeight)
        for (by in 0 until blockHeight) {
            for (bx in 0 until blockWidth) {
                val counts = IntArray(4)
                for (dy in 0 until blockSize) {
                    for (dx in 0 until blockSize) {
                        val luma = baseLuma[(by * blockSize + dy) * width + bx * blockSize + dx].first
                        var nearest = 0
                        var nearestDistance = Double.POSITIVE_INFINITY
                        for (tone in 0..3) {
                            val distance = abs(luma - image.toneValues[tone]).toDouble()
                            if (distance < nearestDistance) {
                                nearest = tone
                                nearestDistance = distance
                            }
                        }
                        counts[nearest]++
                    }
                }
                var dominant = 0
                for (tone in 1..3) if (counts[tone] > counts[dominant]) dominant = tone
                referenceLuma[by * blockWidth + bx] = image.toneValues[dominant].toFloat()
            }
        }

        val blue = DoubleArray(image.chromaBlue.size) { (image.chromaBlue[it] - 7) * 80.0 / 7.0 }
        val red = DoubleArray(image.chromaRed.size) { (image.chromaRed[it] - 7) * 80.0 / 7.0 }
        val chroma = guidedUpsample(
            blue = blue,
            red = red,
            blockWidth = blockWidth,
            blockHeight = blockHeight,
            blockSize = blockSize,
            width = width,
            height = height,
            luma = FloatArray(baseLuma.size) { baseLuma[it].first.toFloat() },
            referenceLuma = referenceLuma,
        )
        return toRgba(
            width,
            height,
            FloatArray(baseLuma.size) { baseLuma[it].first.toFloat() },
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
        // Canvas 2D fill() antialiases contour edges. Use a 4x4 coverage grid so
        // sub-pixel contour coverage is retained instead of hard scanline edges.
        val output = Array(width * height) { image.toneValues[3] to 3 }
        for (layer in 2 downTo 0) {
            val paths = image.layers[layer].map { contour -> smoothContour(contour, scale) }
            fillNonZeroCoverage(paths, width, height) { index, coverage ->
                val previous = output[index].first
                val tone = image.toneValues[layer]
                val blended = (previous * (1.0 - coverage) + tone * coverage).roundToInt()
                output[index] = blended to layer
            }
        }
        return output
    }

    /** Reference pathS(): quadratic curves from each vertex to the midpoint of the next edge. */
    private fun smoothContour(points: List<Dither24Decoder.Point>, scale: Int): List<Pair<Double, Double>> {
        if (points.size < 3) return emptyList()
        fun midpoint(a: Dither24Decoder.Point, b: Dither24Decoder.Point) =
            ((a.x + b.x) * 0.5 * scale) to ((a.y + b.y) * 0.5 * scale)

        val out = ArrayList<Pair<Double, Double>>(points.size * 8)
        var start = midpoint(points.last(), points.first())
        out += start
        for (i in points.indices) {
            val control = points[i].x * scale.toDouble() to points[i].y * scale.toDouble()
            val end = midpoint(points[i], points[(i + 1) % points.size])
            val chordX = end.first - start.first
            val chordY = end.second - start.second
            val chordLength = hypot(chordX, chordY)
            val controlDistance = if (chordLength > 1e-9) {
                abs(chordX * (start.second - control.second) - (start.first - control.first) * chordY) /
                    chordLength
            } else {
                hypot(control.first - start.first, control.second - start.second)
            }
            // A quadratic Bezier deviates from its chord by at most half the
            // control-point distance; subdivide until the error is <= 0.125 px.
            val maxDeviation = controlDistance * 0.5
            val segments = ceil(sqrt(maxDeviation / 0.125)).toInt().coerceIn(1, 128)
            for (step in 1..segments) {
                val t = step.toDouble() / segments
                val u = 1.0 - t
                out += (u * u * start.first + 2 * u * t * control.first + t * t * end.first) to
                    (u * u * start.second + 2 * u * t * control.second + t * t * end.second)
            }
            start = end
        }
        return out
    }

    /**
     * Supersampled scanline non-zero winding fill. Coverage is composited per layer,
     * matching the antialiased edge blending of CanvasRenderingContext2D.fill().
     */
    private fun fillNonZeroCoverage(
        paths: List<List<Pair<Double, Double>>>,
        width: Int,
        height: Int,
        paint: (Int, Double) -> Unit,
    ) {
        if (paths.isEmpty()) return
        val samples = 4
        val sampleCount = samples * samples
        data class Crossing(val x: Double, val winding: Int)
        val crossings = ArrayList<Crossing>()
        val coverage = IntArray(width)
        for (y in 0 until height) {
            coverage.fill(0)
            for (subY in 0 until samples) {
                val scanY = y + (subY + 0.5) / samples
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
                        val from = max(0, ceil(previousX * samples - 0.5).toInt())
                        val until = min(width * samples, ceil(x * samples - 0.5).toInt())
                        for (sampleX in from until until) coverage[sampleX / samples]++
                    }
                    while (cursor < crossings.size && abs(crossings[cursor].x - x) < 1e-9) {
                        winding += crossings[cursor].winding
                        cursor++
                    }
                    previousX = x
                }
            }
            for (x in 0 until width) {
                val covered = coverage[x]
                if (covered != 0) paint(y * width + x, covered.toDouble() / sampleCount)
            }
        }
    }

    private fun guidedUpsample(
        blue: DoubleArray,
        red: DoubleArray,
        blockWidth: Int,
        blockHeight: Int,
        blockSize: Int,
        width: Int,
        height: Int,
        luma: FloatArray,
        referenceLuma: FloatArray?,
    ): Pair<DoubleArray, DoubleArray> {
        val meanLuma = referenceLuma ?: FloatArray(blockWidth * blockHeight) { index ->
            val bx = index % blockWidth
            val by = index / blockWidth
            var sum = 0f
            for (dy in 0 until blockSize) {
                for (dx in 0 until blockSize) sum += luma[(by * blockSize + dy) * width + bx * blockSize + dx]
            }
            sum / (blockSize * blockSize)
        }
        val outBlue = DoubleArray(width * height)
        val outRed = DoubleArray(width * height)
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
                outBlue[index] = if (sumWeight == 0.0) 0.0 else sumBlue / sumWeight
                outRed[index] = if (sumWeight == 0.0) 0.0 else sumRed / sumWeight
            }
        }
        return outBlue to outRed
    }

    private fun toRgba(
        width: Int,
        height: Int,
        luma: FloatArray,
        blue: DoubleArray,
        red: DoubleArray,
        saturation: Double,
    ): RgbaImage {
        require(saturation.isFinite() && saturation in 0.0..2.0)
        val pixels = ByteArray(width * height * 4)
        for (i in luma.indices) {
            val cb = blue[i] * saturation
            val cr = red[i] * saturation
            val y = luma[i].toDouble()
            val rawRed = y + cr / 0.713
            val rawBlue = y + cb / 0.564
            val r = clampByte(rawRed)
            val b = clampByte(rawBlue)
            val g = clampByte((y - 0.299 * rawRed - 0.114 * rawBlue) / 0.587)
            val offset = i * 4
            pixels[offset] = r.toByte()
            pixels[offset + 1] = g.toByte()
            pixels[offset + 2] = b.toByte()
            pixels[offset + 3] = 0xFF.toByte()
        }
        return RgbaImage(width, height, pixels)
    }

    /**
     * Reference raster presentation scales the colorized source 8x, blurs it by 2.8 px,
     * then sharpens against a separately 16 px blurred copy of the upscaled image.
     */
    private fun restoreRaster(source: RgbaImage): RgbaImage {
        val scale = 8
        val width = source.width * scale
        val height = source.height * scale
        val channels = Array(3) { channel ->
            FloatArray(width * height) { index ->
                val x = index % width
                val y = index / width
                val sourceX = ((x + 0.5) / scale - 0.5).coerceIn(0.0, (source.width - 1).toDouble())
                val sourceY = ((y + 0.5) / scale - 0.5).coerceIn(0.0, (source.height - 1).toDouble())
                val x0 = floor(sourceX).toInt()
                val y0 = floor(sourceY).toInt()
                val x1 = min(source.width - 1, x0 + 1)
                val y1 = min(source.height - 1, y0 + 1)
                val fx = sourceX - x0
                val fy = sourceY - y0
                fun sample(sx: Int, sy: Int): Double =
                    (source.pixels[(sy * source.width + sx) * 4 + channel].toInt() and 0xFF).toDouble()
                val top = sample(x0, y0) * (1.0 - fx) + sample(x1, y0) * fx
                val bottom = sample(x0, y1) * (1.0 - fx) + sample(x1, y1) * fx
                (top * (1.0 - fy) + bottom * fy).toFloat()
            }
        }
        val pixels = ByteArray(width * height * 4)
        for (channel in 0..2) {
            val soft = gaussianBlur(channels[channel], width, height, 2.8)
            val broadBlur = gaussianBlur(channels[channel], width, height, 16.0)
            for (index in channels[channel].indices) {
                pixels[index * 4 + channel] =
                    clampByte((soft[index] + 0.8 * (soft[index] - broadBlur[index])).toDouble()).toByte()
            }
        }
        for (index in 0 until width * height) pixels[index * 4 + 3] = 0xFF.toByte()
        return RgbaImage(width, height, pixels)
    }

    private fun gaussianBlur(input: FloatArray, width: Int, height: Int, sigma: Double): FloatArray {
        val radius = (sigma * 3.0).toInt()
        val kernel = DoubleArray(radius * 2 + 1) { index ->
            val x = (index - radius).toDouble()
            exp(-(x * x) / (2.0 * sigma * sigma))
        }
        val total = kernel.sum()
        for (index in kernel.indices) kernel[index] /= total
        val horizontal = FloatArray(input.size)
        val output = FloatArray(input.size)
        for (y in 0 until height) for (x in 0 until width) {
            var sum = 0.0
            for (offset in -radius..radius) {
                val sampleX = (x + offset).coerceIn(0, width - 1)
                sum += input[y * width + sampleX] * kernel[offset + radius]
            }
            horizontal[y * width + x] = sum.toFloat()
        }
        for (y in 0 until height) for (x in 0 until width) {
            var sum = 0.0
            for (offset in -radius..radius) {
                val sampleY = (y + offset).coerceIn(0, height - 1)
                sum += horizontal[sampleY * width + x] * kernel[offset + radius]
            }
            output[y * width + x] = sum.toFloat()
        }
        return output
    }

    private fun clampByte(value: Double): Int = value.coerceIn(0.0, 255.0).roundToInt()
}
