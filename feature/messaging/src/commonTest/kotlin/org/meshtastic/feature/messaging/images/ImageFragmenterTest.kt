
package org.meshtastic.feature.messaging.images

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageFragmenterTest {

    @Test
    fun splits768BytesIntoSixFragments() {
        val imageData = ByteArray(768) { it.toByte() }

        val fragments = ImageFragmenter.split(123, imageData)

        assertEquals(6, fragments.size)

        fragments.forEachIndexed { index, fragment ->
            assertEquals(123, fragment.imageId)
            assertEquals(index, fragment.index)
            assertEquals(6, fragment.totalFragments)
            assertEquals(128, fragment.data.size)
        }
    }

    @Test
    fun lastFragmentCanBeShorter() {
        val imageData = ByteArray(300) { it.toByte() }

        val fragments = ImageFragmenter.split(1, imageData)

        assertEquals(3, fragments.size)
        assertEquals(128, fragments[0].data.size)
        assertEquals(128, fragments[1].data.size)
        assertEquals(44, fragments[2].data.size)
    }

    @Test
    fun fragmentsCanReconstructOriginalImage() {
        val imageData = ByteArray(768) { it.toByte() }

        val fragments = ImageFragmenter.split(123, imageData)
        val reconstructed = fragments.flatMap { it.data.toList() }.toByteArray()

        assertContentEquals(imageData, reconstructed)
    }

    @Test
    fun rejectsEmptyImageData() {
        assertFailsWith<IllegalArgumentException> {
            ImageFragmenter.split(1, byteArrayOf())
   
        }
    }

    @Test
    fun assignsSameCrc32ToEveryFragment() {
        val original = ByteArray(768) { it.toByte() }

        val fragments = ImageFragmenter.split(123, original)
        val expectedCrc = ImageCrc.calculate(original)

        assertEquals(expectedCrc, fragments.first().crc32)
        assertEquals(true, fragments.all { it.crc32 == expectedCrc })
    }
}
