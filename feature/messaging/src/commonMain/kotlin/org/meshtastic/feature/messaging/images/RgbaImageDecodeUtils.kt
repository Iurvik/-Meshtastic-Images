package org.meshtastic.feature.messaging.images

import kotlin.math.roundToInt

/** Returns aspect-preserving output dimensions bounded by [maxSide]. */
internal fun decodedImageSize(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxSide > 0)
    val longestSide = maxOf(width, height)
    if (longestSide <= maxSide) return width to height
    val scale = maxSide.toDouble() / longestSide
    return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
}

/** Maps EXIF Orientation values to the equivalent Skia encoded-origin ordinal. */
internal fun encodedOriginFromExifOrientation(orientation: Int): Int = orientation.takeIf { it in 1..8 } ?: 1

/** Pixel buffer after applying an encoded image origin. */
internal data class OrientedRgbaPixels(val width: Int, val height: Int, val pixels: ByteArray)

/**
 * Applies the eight EXIF/Skia encoded-origin transforms to row-major RGBA pixels.
 * [origin] uses Skia EncodedOrigin ordinals: 1=top-left through 8=left-bottom.
 */
internal fun orientRgbaPixels(
    pixels: ByteArray,
    width: Int,
    height: Int,
    origin: Int,
): OrientedRgbaPixels {
    require(width > 0 && height > 0)
    require(origin in 1..8) { "Unsupported encoded image origin: $origin" }
    val expectedSize = width.toLong() * height.toLong() * 4L
    require(expectedSize <= Int.MAX_VALUE && pixels.size.toLong() == expectedSize) {
        "RGBA pixel buffer does not match image dimensions"
    }

    val swapsDimensions = origin >= 5
    val outputWidth = if (swapsDimensions) height else width
    val outputHeight = if (swapsDimensions) width else height
    if (origin == 1) return OrientedRgbaPixels(width, height, pixels)

    val output = ByteArray(pixels.size)
    for (sourceY in 0 until height) {
        for (sourceX in 0 until width) {
            val (destinationX, destinationY) = when (origin) {
                2 -> (width - 1 - sourceX) to sourceY
                3 -> (width - 1 - sourceX) to (height - 1 - sourceY)
                4 -> sourceX to (height - 1 - sourceY)
                5 -> sourceY to sourceX
                6 -> (height - 1 - sourceY) to sourceX
                7 -> (height - 1 - sourceY) to (width - 1 - sourceX)
                8 -> sourceY to (width - 1 - sourceX)
                else -> error("Unreachable encoded image origin: $origin")
            }
            val sourceOffset = (sourceY * width + sourceX) * 4
            val destinationOffset = (destinationY * outputWidth + destinationX) * 4
            pixels.copyInto(output, destinationOffset, sourceOffset, sourceOffset + 4)
        }
    }
    return OrientedRgbaPixels(outputWidth, outputHeight, output)
}

/** Converts premultiplied RGBA pixels to opaque RGBA by compositing over white. */
internal fun compositePremultipliedRgbaOnWhite(pixels: ByteArray) {
    require(pixels.size % 4 == 0)
    var offset = 0
    while (offset < pixels.size) {
        val alpha = pixels[offset + 3].toInt() and 0xFF
        val inverseAlpha = 255 - alpha
        pixels[offset] = minOf(255, (pixels[offset].toInt() and 0xFF) + inverseAlpha).toByte()
        pixels[offset + 1] = minOf(255, (pixels[offset + 1].toInt() and 0xFF) + inverseAlpha).toByte()
        pixels[offset + 2] = minOf(255, (pixels[offset + 2].toInt() and 0xFF) + inverseAlpha).toByte()
        pixels[offset + 3] = 0xFF.toByte()
        offset += 4
    }
}
