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
package org.meshtastic.web.platform

import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Int8Array
import org.khronos.webgl.toInt8Array
import org.meshtastic.core.ui.util.registerPickedFile
import org.meshtastic.core.ui.util.readWebFile
import org.meshtastic.feature.messaging.images.MAX_IMAGE_FILE_BYTES
import org.meshtastic.feature.messaging.images.decodeRgbaImage
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WebFileImageDecodeWasmTest {
    @Test
    fun decodesActualPickedBrowserImageThroughFileServiceAndReleasesIt() = runTest {
        val uri = registerPickedFile(browserFile(transparentPng), "transparent.png")
        var encoded: ByteArray? = null

        assertEquals(true, WebFileService().read(uri, MAX_IMAGE_FILE_BYTES) { source ->
            encoded = source.readByteArray()
        })
        val decoded = decodeRgbaImage(requireNotNull(encoded))

        assertEquals(2, decoded.width)
        assertEquals(1, decoded.height)
        assertEquals(
            listOf(191, 127, 127, 255, 255, 255, 255, 255),
            decoded.pixels.map { it.toInt() and 0xFF },
        )
        assertNull(readWebFile(uri))
    }

    private companion object {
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

private fun browserFile(bytes: ByteArray): JsAny = createBrowserFile(bytes.toInt8Array())

private fun createBrowserFile(data: Int8Array): JsAny =
    js("new File([data], 'transparent.png', { type: 'image/png' })")
