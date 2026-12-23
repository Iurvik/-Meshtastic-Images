package org.meshtastic.core.repository.images

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * End-to-end raster preparation and packetization for Dither24.
 *
 * Input pixels are row-major RGBA bytes. The pipeline crops to the selected orientation,
 * normalizes contrast, applies gamma, quantizes luma/chroma, and selects the highest
 * resolution that fits the requested packet budget.
 */
object Dither24RasterPipeline {
    data class Result(
        val packets: List<ByteArray>,
        val image: Dither24Decoder.RasterImage,
        val qualityIndex: Int,
        val portrait: Boolean,
    )

    fun encode(
        rgba: ByteArray,
        sourceWidth: Int,
        sourceHeight: Int,
        packetCount: Int,
        portrait: Boolean = sourceHeight > sourceWidth,
        gamma: Double = 1.0,
    ): Result {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(rgba.size == sourceWidth * sourceHeight * 4)
        require(packetCount in Dither24Codec.MIN_PACKET_COUNT..Dither24Codec.MAX_PACKET_COUNT)
        require(gamma.isFinite() && gamma in 0.2..3.0)

        fun attempt(index: Int): Result? {
            val image = prepare(rgba, sourceWidth, sourceHeight, index, portrait, gamma)
            return try {
                Result(
                    packets = Dither24Encoder.encodeRasterOptimized(image, packetCount, portrait),
                    image = image,
                    qualityIndex = index,
                    portrait = portrait,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        var low = 0
        var high = 32
        var best: Result? = null
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = attempt(middle)
            if (candidate != null) {
                best = candidate
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return best ?: attempt(0)
            ?: throw IllegalArgumentException("Image cannot fit the requested Dither24 packet budget")
    }

    fun prepare(
        rgba: ByteArray,
        sourceWidth: Int,
        sourceHeight: Int,
        qualityIndex: Int,
        portrait: Boolean,
        gamma: Double = 1.0,
    ): Dither24Decoder.RasterImage {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(rgba.size == sourceWidth * sourceHeight * 4)
        require(qualityIndex in 0..32)
        require(gamma.isFinite() && gamma in 0.2..3.0)

        val longSide = 32 + 4 * qualityIndex
        val shortSide = 4 * floor(longSide * 0.75 / 4.0 + 0.5).toInt()
        val width = if (portrait) shortSide else longSide
        val height = if (portrait) longSide else shortSide

        val targetRatio = width.toDouble() / height
        val sourceRatio = sourceWidth.toDouble() / sourceHeight
        val cropWidth: Double
        val cropHeight: Double
        val cropLeft: Double
        val cropTop: Double
        if (sourceRatio > targetRatio) {
            cropHeight = sourceHeight.toDouble()
            cropWidth = cropHeight * targetRatio
            cropLeft = (sourceWidth - cropWidth) / 2.0
            cropTop = 0.0
        } else {
            cropWidth = sourceWidth.toDouble()
            cropHeight = cropWidth / targetRatio
            cropLeft = 0.0
            cropTop = (sourceHeight - cropHeight) / 2.0
        }

        val red = FloatArray(width * height)
        val green = FloatArray(width * height)
        val blue = FloatArray(width * height)
        for (y in 0 until height) {
            val top = cropTop + y * cropHeight / height
            val bottom = cropTop + (y + 1) * cropHeight / height
            val y0 = floor(top).toInt().coerceIn(0, sourceHeight - 1)
            val y1 = ceilInt(bottom).coerceIn(y0 + 1, sourceHeight)
            for (x in 0 until width) {
                val left = cropLeft + x * cropWidth / width
                val right = cropLeft + (x + 1) * cropWidth / width
                val x0 = floor(left).toInt().coerceIn(0, sourceWidth - 1)
                val x1 = ceilInt(right).coerceIn(x0 + 1, sourceWidth)
                var r = 0.0
                var g = 0.0
                var b = 0.0
                var count = 0
                for (sy in y0 until y1) for (sx in x0 until x1) {
                    val offset = (sy * sourceWidth + sx) * 4
                    val alpha = (rgba[offset + 3].toInt() and 0xFF) / 255.0
                    r += (rgba[offset].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    g += (rgba[offset + 1].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    b += (rgba[offset + 2].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    count++
                }
                val index = y * width + x
                red[index] = (r / count).toFloat()
                green[index] = (g / count).toFloat()
                blue[index] = (b / count).toFloat()
            }
        }

        val luminance = FloatArray(width * height) { index ->
            0.299f * red[index] + 0.587f * green[index] + 0.114f * blue[index]
        }
        val sorted = luminance.copyOf().also { it.sort() }
        val low = sorted[(sorted.size * 0.02).toInt().coerceIn(sorted.indices)]
        val high = sorted[(sorted.size * 0.98).toInt().coerceIn(sorted.indices)]
        val hasContrastRange = high > low
        val contrast = if (hasContrastRange) 255.0 / (high - low) else 1.0
        // A flat image has no percentile range to normalize. Preserve its original
        // brightness instead of subtracting the same low/high value and turning it black.
        val normalizationLow = if (hasContrastRange) low else 0f
        for (index in luminance.indices) {
            red[index] = gammaAdjust(red[index], normalizationLow, contrast, gamma)
            green[index] = gammaAdjust(green[index], normalizationLow, contrast, gamma)
            blue[index] = gammaAdjust(blue[index], normalizationLow, contrast, gamma)
        }

        val yQuantized = IntArray(width * height)
        val chromaWidth = width / 4
        val chromaHeight = height / 4
        val chromaBlue = IntArray(chromaWidth * chromaHeight)
        val chromaRed = IntArray(chromaWidth * chromaHeight)
        for (index in yQuantized.indices) {
            val y = 0.299 * red[index] + 0.587 * green[index] + 0.114 * blue[index]
            yQuantized[index] = (y / 17.0).roundToInt().coerceIn(0, 15)
        }
        for (blockY in 0 until chromaHeight) {
            for (blockX in 0 until chromaWidth) {
                var sumBlue = 0.0
                var sumRed = 0.0
                for (dy in 0 until 4) for (dx in 0 until 4) {
                    val index = (blockY * 4 + dy) * width + blockX * 4 + dx
                    val y = 0.299 * red[index] + 0.587 * green[index] + 0.114 * blue[index]
                    sumBlue += (blue[index] - y) * 0.564
                    sumRed += (red[index] - y) * 0.713
                }
                val index = blockY * chromaWidth + blockX
                chromaBlue[index] = (sumBlue / 16.0 / (80.0 / 7.0)).roundToInt().coerceIn(-7, 7) + 7
                chromaRed[index] = (sumRed / 16.0 / (80.0 / 7.0)).roundToInt().coerceIn(-7, 7) + 7
            }
        }

        return Dither24Decoder.RasterImage(
            width = width,
            height = height,
            blockWidth = chromaWidth,
            blockHeight = chromaHeight,
            luminance = yQuantized,
            chromaBlue = chromaBlue,
            chromaRed = chromaRed,
            missingRows = 0,
            receivedRows = BooleanArray(chromaHeight) { true },
        )
    }

    private fun gammaAdjust(value: Float, low: Float, contrast: Double, gamma: Double): Float {
        val normalized = (((value.toDouble() - low.toDouble()) * contrast).coerceIn(0.0, 255.0) / 255.0)
        return (255.0 * normalized.pow(gamma)).toFloat()
    }

    private fun ceilInt(value: Double): Int = kotlin.math.ceil(value).toInt()
}
