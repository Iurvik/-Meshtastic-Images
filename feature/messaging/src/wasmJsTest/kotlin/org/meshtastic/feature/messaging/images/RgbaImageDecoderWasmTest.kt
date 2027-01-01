/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.feature.messaging.images

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
class RgbaImageDecoderWasmTest {
    @Test
    fun decodesPngPixelsAndCompositesTransparencyOverWhite() = runTest {
        val decoded = decodeRgbaImage(transparentPng)

        assertEquals(2, decoded.width)
        assertEquals(1, decoded.height)
        assertEquals(
            listOf(191, 127, 127, 255, 255, 255, 255, 255),
            decoded.pixels.map { it.toInt() and 0xFF },
        )
    }

    @Test
    fun appliesExifOrientationToRealJpeg() = runTest {
        val decoded = decodeRgbaImage(exifOrientation6Jpeg)

        assertEquals(2, decoded.width)
        assertEquals(3, decoded.height)

        // Orientation 6 rotates the 3x2 encoded image 90 degrees clockwise.
        assertDominantColor(decoded.pixels, decoded.width, 0, 0, red = true, green = true, blue = false)
        assertDominantColor(decoded.pixels, decoded.width, 1, 0, red = true, green = false, blue = false)
        assertDominantColor(decoded.pixels, decoded.width, 0, 2, red = false, green = true, blue = true)
        assertDominantColor(decoded.pixels, decoded.width, 1, 2, red = false, green = false, blue = true)
    }

    private fun assertDominantColor(
        pixels: ByteArray,
        width: Int,
        x: Int,
        y: Int,
        red: Boolean,
        green: Boolean,
        blue: Boolean,
    ) {
        val offset = (y * width + x) * 4
        val r = pixels[offset].toInt() and 0xFF
        val g = pixels[offset + 1].toInt() and 0xFF
        val b = pixels[offset + 2].toInt() and 0xFF
        if (red) assertTrue(r > 180, "Expected red-dominant pixel, got ($r,$g,$b)")
        else assertTrue(r < 100, "Expected low red channel, got ($r,$g,$b)")
        if (green) assertTrue(g > 180, "Expected green-dominant pixel, got ($r,$g,$b)")
        else assertTrue(g < 100, "Expected low green channel, got ($r,$g,$b)")
        if (blue) assertTrue(b > 180, "Expected blue-dominant pixel, got ($r,$g,$b)")
        else assertTrue(b < 100, "Expected low blue channel, got ($r,$g,$b)")
    }

    @Test
    fun rejectsMalformedImageBytes() = runTest {
        assertFailsWith<IllegalArgumentException> {
            decodeRgbaImage(byteArrayOf(1, 2, 3, 4))
        }
    }

    private companion object {
        // 3x2 JPEG with EXIF Orientation=6 (rotate 90 degrees clockwise).
        val exifOrientation6Jpeg = kotlin.io.encoding.Base64.decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/4QAiRXhpZgAATU0AKgAAAAgAAQESAAMAAAABAAYAAAAAAAD/2wBDAAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQH/2wBDAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQH/wAARCAACAAMDAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWRmZ2hpanN0dnd3eHl6DhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldZWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD7/n/ZR/Zb8UeI/iLqXib9mv4A+ItRtvjD8avDttqGu/Bz4d6ve2/h/wAIfFrxp4T8J6FBdah4cuJ4tH8L+FdE0bwz4d0yORbLRPD+kaZo2mwW2nWFrbRf6F/Qd8SfEXgz6Ev0M8o4P4+414UynGfRL+jXxZjMr4a4pz3IsuxXFPHvgtwRxzxzxLicFlePwuGr8QcacbcRcQcY8WZzVpTzHiLinPc54gzjE4zNs0xuLr/84X7bTxd8V/D39pZ485DwD4n+IfA+RY/hH6M3HGOyXhDjXiThrKcbxp4m/RR8D/EnxJ4vxeXZLmWCweJ4o8QfETizinj7jjP61GebcWcacS8QcU59i8fnmc5jj8T/AP/Z"
        )
        // 2x1 RGBA PNG: one half-transparent pixel and one fully transparent pixel.
        val transparentPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x22, 0x7F,
            0x8A.toByte(), 0x00, 0x00, 0x00, 0x11, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x68, 0x60, 0x60, 0x68,
            0x60, 0x60, 0x60, 0x60, 0x00, 0x00, 0x06, 0x89.toByte(),
            0x01, 0x01, 0xBD.toByte(), 0xD3.toByte(), 0x37, 0xBC.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
    }
}
