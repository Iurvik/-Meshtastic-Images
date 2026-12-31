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
@file:Suppress("UnusedParameter")

package org.meshtastic.web.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Int8Array
import org.khronos.webgl.toInt8Array
import org.meshtastic.core.common.util.CommonUri
import org.meshtastic.core.ui.util.registerPickedFile
import org.meshtastic.core.ui.util.readWebFile
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebFileServiceWasmTest {
    private val service = WebFileService()

    @Test
    fun readsBytesFromAnActualBrowserFileThroughFileService() = runTest {
        val expected = byteArrayOf(0, 1, 2, 127, -1, -128)
        val uri = registerPickedFile(browserFile(expected), "fixture.bin")
        var actual: ByteArray? = null

        assertTrue(service.read(uri, 1024L) { source -> actual = source.readByteArray() })
        assertContentEquals(expected, actual)
        assertNull(readWebFile(uri))
    }

    @Test
    fun returnsFalseForAnUnknownWebFileUri() = runTest {
        var callbackInvoked = false

        assertFalse(service.read(CommonUri.parse("web-file://2147483647/missing.bin")) {
            callbackInvoked = true
        })
        assertFalse(callbackInvoked)
    }

    @Test
    fun returnsFalseWhenTheConsumerCannotReadTheSource() = runTest {
        val uri = registerPickedFile(browserFile(byteArrayOf(4, 5, 6)), "fixture.bin")

        assertFalse(service.read(uri, 1024L) { error("consumer failure") })
        assertNull(readWebFile(uri))
    }

    @Test
    fun propagatesCoroutineCancellation() = runTest {
        val uri = registerPickedFile(browserFile(byteArrayOf(4, 5, 6)), "fixture.bin")

        assertFailsWith<CancellationException> {
            service.read(uri, 1024L) { throw CancellationException("test cancellation") }
        }
        assertNull(readWebFile(uri))
    }

    @Test
    fun rejectsOversizedBrowserFileBeforeReadingItsBytesAndReleasesIt() = runTest {
        val uri = registerPickedFile(browserFile(byteArrayOf(1, 2, 3, 4)), "fixture.bin")

        assertFalse(service.read(uri, 3L) { error("oversized file must not reach the consumer") })
        assertNull(readWebFile(uri))
    }

}

private fun browserFile(bytes: ByteArray): JsAny = createBrowserFile(bytes.toInt8Array())

private fun createBrowserFile(data: Int8Array): JsAny =
    js("new File([data], 'fixture.bin', { type: 'application/octet-stream' })")
