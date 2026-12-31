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
