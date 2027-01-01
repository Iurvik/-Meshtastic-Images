package org.meshtastic.feature.messaging.images

import android.util.Base64
import java.io.ByteArrayInputStream
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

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
    fun invalidExifOrientationFallsBackToNormal() {
        assertEquals(1, encodedOriginFromExifOrientation(0))
        assertEquals(1, encodedOriginFromExifOrientation(9))
    }

    private companion object {
        // Valid 3x2 JPEG generated with EXIF Orientation=6 (rotate 90° clockwise).
        const val EXIF_ORIENTATION_6_JPEG = "/9j/4AAQSkZJRgABAQAAAQABAAD/4QAiRXhpZgAATU0AKgAAAAgAAQESAAMAAAABAAYAAAAAAAD/2wBDAAIBAQEBAQIBAQECAgICAgQDAgICAgUEBAMEBgUGBgYFBgYGBwkIBgcJBwYGCAsICQoKCgoKBggLDAsKDAkKCgr/2wBDAQICAgICAgUDAwUKBwYHCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgr/wAARCAACAAMDAREAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDnf2+fgj8F7f8Aa98b2dv8IvC8cNtqEMFvEmgWwWKKO2iRI1ATCqqqqgDgAADgV/b/ANEvM8ywf0Z+Eo4etOClgcPUkoyavOrBVKk3Z6zqVJyqTk9ZzlKUm5Nt/wBx/RY4H4L4r8H1m2d5Zh8Xi62YZ06latRp1as3/bOPV51JxlOTskrybdkl0P/Z"
    }
}
