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
        const val EXIF_ORIENTATION_6_JPEG = "$fixture"
    }
}
