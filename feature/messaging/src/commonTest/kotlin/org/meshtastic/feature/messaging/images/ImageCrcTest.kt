package org.meshtastic.feature.messaging.images

import kotlin.test.Test
import kotlin.test.assertEquals

class ImageCrcTest {

    @Test
    fun calculatesCrc32ForStandardTestString() {
        val data = "123456789".encodeToByteArray()

        assertEquals(
            0xCBF43926L,
            ImageCrc.calculate(data),
        )
    }

    @Test
    fun calculatesCrc32ForEmptyData() {
        assertEquals(
            0L,
            ImageCrc.calculate(byteArrayOf()),
        )
    }

    @Test
    fun calculatesCrc32ForSingleZeroByte() {
        assertEquals(
            0xD202EF8DL,
            ImageCrc.calculate(byteArrayOf(0)),
        )
    }
}
