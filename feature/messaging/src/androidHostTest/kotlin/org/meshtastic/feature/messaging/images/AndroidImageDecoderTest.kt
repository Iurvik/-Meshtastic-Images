package org.meshtastic.feature.messaging.images

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import com.eygraber.uri.toKmpUri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.util.CommonUri
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidImageDecoderTest {
    @Test
    fun readsExifOrientationFromRealJpeg() {
        val jpeg = Base64.decode(EXIF_ORIENTATION_6_JPEG, Base64.DEFAULT)

        val origin = ByteArrayInputStream(jpeg).use(AndroidImageDecoder::readEncodedOrigin)

        assertEquals(6, origin)
    }

    @Test
    fun decodeRgbaAppliesExifOrientationToPixelsFromContentResolver() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val jpegWithExif = Base64.decode(EXIF_ORIENTATION_6_JPEG, Base64.DEFAULT)
        val jpegWithoutExif = removeExifApp1Segment(jpegWithExif)
        val normalUri = Uri.parse("content://image-decoder-test/normal.jpg")
        val rotatedUri = Uri.parse("content://image-decoder-test/rotated.jpg")
        val resolverShadow = shadowOf(context.contentResolver)

        resolverShadow.registerInputStreamSupplier(normalUri) { ByteArrayInputStream(jpegWithoutExif) }
        resolverShadow.registerInputStreamSupplier(rotatedUri) { ByteArrayInputStream(jpegWithExif) }

        val normal = AndroidImageDecoder.decodeRgba(context, normalUri.toKmpUri())
        val rotated = AndroidImageDecoder.decodeRgba(context, rotatedUri.toKmpUri())
        val expected = orientRgbaPixels(normal.pixels, normal.width, normal.height, 6)

        assertEquals(3, normal.width)
        assertEquals(2, normal.height)
        assertEquals(2, rotated.width)
        assertEquals(3, rotated.height)
        assertEquals(expected.width, rotated.width)
        assertEquals(expected.height, rotated.height)
        assertContentEquals(expected.pixels, rotated.pixels)

        // Keep the Android result aligned with the shared WASM JPEG fixture's clockwise pixel layout.
        val colors = rotated.pixels.asList().chunked(4).map { pixel ->
            Triple(pixel[0].toInt() and 0xFF, pixel[1].toInt() and 0xFF, pixel[2].toInt() and 0xFF)
        }
        assertTrue(colors[0].let { it.first > 180 && it.second > 180 && it.third < 100 }, "Top-left pixel should be yellow")
        assertTrue(colors[1].let { it.first > 150 && it.second < 100 && it.third < 100 }, "Top-right pixel should be red")
        assertTrue(colors[2].let { it.first < 100 && it.second > 150 && it.third > 150 }, "Middle-left pixel should be cyan")
        assertTrue(colors[3].let { it.first < 100 && it.second > 150 && it.third < 100 }, "Middle-right pixel should be green")
        assertTrue(colors[4].let { it.first > 150 && it.second < 100 && it.third > 150 }, "Bottom-left pixel should be magenta")
        assertTrue(colors[5].let { it.first < 100 && it.second < 100 && it.third > 150 }, "Bottom-right pixel should be blue")
    }

    @Test
    fun decodeRgbaScalesLargeImagesToExactMaximumSide() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val image = Bitmap.createBitmap(4000, 2000, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().use { output ->
            try {
                image.eraseColor(Color.RED)
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            } finally {
                image.recycle()
            }
        }
        val uri = Uri.parse("content://image-decoder-test/large.png")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(encoded)
        }

        val decoded = AndroidImageDecoder.decodeRgba(context, uri.toKmpUri())

        assertEquals(768, decoded.width)
        assertEquals(384, decoded.height)
    }

    @Test
    fun decodeRgbaRejectsFilesLargerThanMaximumEncodedSize() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://image-decoder-test/oversized.bin")
        val oversized = ByteArray(20 * 1024 * 1024 + 1)
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(oversized)
        }

        val error = assertFailsWith<java.io.IOException> {
            AndroidImageDecoder.decodeRgba(context, uri.toKmpUri())
        }

        assertTrue(error.message.orEmpty().contains("maximum allowed size"))
    }

    @Test
    fun decodeRgbaPreservesSmallImageDimensions() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().use { output ->
            try {
                image.eraseColor(Color.BLUE)
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            } finally {
                image.recycle()
            }
        }
        val uri = Uri.parse("content://image-decoder-test/small.png")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(encoded)
        }

        val decoded = AndroidImageDecoder.decodeRgba(context, uri.toKmpUri())

        assertEquals(640, decoded.width)
        assertEquals(480, decoded.height)
    }

    @Test
    fun invalidExifOrientationFallsBackToNormal() {
        assertEquals(1, encodedOriginFromExifOrientation(0))
        assertEquals(1, encodedOriginFromExifOrientation(9))
    }

    private fun removeExifApp1Segment(jpeg: ByteArray): ByteArray {
        assertTrue(jpeg.size >= 4)
        assertEquals(0xFF, jpeg[0].toInt() and 0xFF)
        assertEquals(0xD8, jpeg[1].toInt() and 0xFF)

        var offset = 2
        while (offset + 4 <= jpeg.size) {
            assertEquals(0xFF, jpeg[offset].toInt() and 0xFF)
            val marker = jpeg[offset + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break

            val segmentLength =
                ((jpeg[offset + 2].toInt() and 0xFF) shl 8) or
                    (jpeg[offset + 3].toInt() and 0xFF)
            assertTrue(segmentLength >= 2)
            val segmentEnd = offset + 2 + segmentLength
            assertTrue(segmentEnd <= jpeg.size)

            if (marker == 0xE1) {
                return jpeg.copyOfRange(0, offset) + jpeg.copyOfRange(segmentEnd, jpeg.size)
            }
            offset = segmentEnd
        }
        error("JPEG does not contain an EXIF APP1 segment")
    }

    private companion object {
        // Valid 3x2 JPEG generated with EXIF Orientation=6 (rotate 90° clockwise).
        const val EXIF_ORIENTATION_6_JPEG = "/9j/4AAQSkZJRgABAQAAAQABAAD/4QAiRXhpZgAATU0AKgAAAAgAAQESAAMAAAABAAYAAAAAAAD/2wBDAAIBAQEBAQIBAQECAgICAgQDAgICAgUEBAMEBgUGBgYFBgYGBwkIBgcJBwYGCAsICQoKCgoKBggLDAsKDAkKCgr/2wBDAQICAgICAgUDAwUKBwYHCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgr/wAARCAACAAMDAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDnf2+fgj8F7f8Aa98b2dv8IvC8cNtqEMFvEmgWwWKKO2iRI1ATCqqqqgDgAADgV/b/ANEvM8ywf0Z+Eo4etOClgcPUkoyavOrBVKk3Z6zqVJyqTk9ZzlKUm5Nt/wBx/RY4H4L4r8H1m2d5Zh8Xi62YZ06latRp1as3/bOPV51JxlOTskrybdkl0P/Z"
    }
}
