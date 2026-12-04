
/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License.
 */
package org.meshtastic.feature.messaging.images

/**
 * Converts grayscale pixels into a 1-bit black-and-white raster.
 *
 * Input pixels are ordered row by row, from left to right.
 * Grayscale range: 0 = black, 255 = white.
 *
 * Output:
 * - 1 bit = black
 * - 0 bit = white
 * - Most significant bit is the leftmost pixel.
 */
object ImageEncoder {

    fun encode(
        grayscale: IntArray,
        width: Int,
        height: Int,
    ): ByteArray {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive"
        }
        require(width % 8 == 0) {
            "Image width must be divisible by 8"
        }
        require(grayscale.size == width * height) {
            "Pixel array size does not match image dimensions"
        }

        val pixels = FloatArray(grayscale.size) {
            grayscale[it].coerceIn(0, 255).toFloat()
        }

        val output = ByteArray(width * height / 8)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val oldPixel = pixels[index].coerceIn(0f, 255f)

                val newPixel = if (oldPixel < 128f) 0f else 255f
                val error = oldPixel - newPixel

                if (newPixel == 0f) {
                    val byteIndex = index / 8
                    val bitIndex = 7 - (index % 8)

                    output[byteIndex] =
                        (output[byteIndex].toInt() or (1 shl bitIndex)).toByte()
                }

                if (x + 1 < width) {
                    pixels[index + 1] += error * 7f / 16f
                }

                if (y + 1 < height) {
                    if (x > 0) {
                        pixels[index + width - 1] += error * 3f / 16f
                    }

                    pixels[index + width] += error * 5f / 16f

                    if (x + 1 < width) {
                        pixels[index + width + 1] += error * 1f / 16f
                    }
                }
            }
        }

        return output
    }
}
