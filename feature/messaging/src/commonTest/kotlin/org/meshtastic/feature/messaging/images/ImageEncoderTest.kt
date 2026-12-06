
package org.meshtastic.feature.messaging.images

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageEncoderTest {

    @Test
    fun blackImageProducesAllOnes() {
        val pixels = IntArray(96 * 64) { 0 }

        val result = ImageEncoder.encode(pixels, 96, 64)

        assertEquals(768, result.size)
        assertTrue(result.all { it.toInt() and 0xFF == 0xFF })
    }

    @Test
    fun whiteImageProducesAllZeros() {
        val pixels = IntArray(96 * 64) { 255 }

        val result = ImageEncoder.encode(pixels, 96, 64)

        assertEquals(768, result.size)
        assertTrue(result.all { it.toInt() == 0 })
    }

    @Test
    fun checkerboardProducesExpectedSize() {
        val pixels = IntArray(96 * 64) { index ->
            val x = index % 96
            val y = index / 96

            if ((x + y) % 2 == 0) 0 else 255
        }

        val result = ImageEncoder.encode(pixels, 96, 64)

        assertEquals(768, result.size)
    }

    @Test
    fun rejectsWidthNotDivisibleByEight() {
        val pixels = IntArray(9 * 8)

        try {
            ImageEncoder.encode(pixels, 9, 8)
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun alternatingPixelsProduceExpectedBits() {
        val pixels = intArrayOf(
            0, 255, 0, 255,
            0, 255, 0, 255
        )

        val result = ImageEncoder.encode(pixels, 8, 1)

        assertEquals(1, result.size)
        assertEquals(0xAA, result[0].toInt() and 0xFF)
  
    }
}
