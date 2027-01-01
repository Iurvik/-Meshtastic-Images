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
        val decoded = decodeRgbaImage(exifOrientation6Jpeg())

        assertEquals(2, decoded.width)
        assertEquals(3, decoded.height)

        assertEquals(2 * 3 * 4, decoded.pixels.size)
    }

    @Test
    fun rejectsMalformedImageBytes() = runTest {
        assertFailsWith<IllegalArgumentException> {
            decodeRgbaImage(byteArrayOf(1, 2, 3, 4))
        }
    }

    private companion object {
        // Valid 3x2 JPEG with EXIF Orientation=6 (rotate 90 degrees clockwise).
        // Decode lazily inside the test to avoid eager WASM module initialization.
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        fun exifOrientation6Jpeg(): ByteArray = kotlin.io.encoding.Base64.decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/4QAiRXhpZgAATU0AKgAAAAgAAQESAAMAAAABAAYAAAAAAAD/2wBDAAMCAgICAgMCAgIDAwMD" +
            "BAYEBAQEBAgGBgUGCQgKCgkICQkKDA8MCgsOCwkJDRENDg8QEBEQCgwSExIQEw8QEBD/2wBDAQMDAwQDBAgEBAgQCwkLEBAQEBAQ" +
            "EBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBD/wAARCAACAAMDAREAAhEBAxEB/8QAHwAAAQUBAQEB" +
            "AQAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAk" +
            "M2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKj" +
            "pKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAA" +
            "AAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl" +
            "8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmq" +
            "srO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD1V/hR8LdU1HV7nU/hr4Vu" +
            "5k1jUrdZJ9GtpGWKK7ljijBZCQqRoiKOiqqgYAAr9Z8NM4zHLuCMmo4PETpxeEw02ozlFOdShCpUk0mlzTnKU5y3lOUpNtts/kD6" +
            "SOf5tlPiXj8PgMVUpQcMLNxhOUU51cJQq1ZtRaTnUqTnUnLec5SnJuUm3//Z"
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
