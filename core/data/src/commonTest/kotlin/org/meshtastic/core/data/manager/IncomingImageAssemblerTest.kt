package org.meshtastic.core.data.manager

import org.meshtastic.core.repository.images.Dither24RasterPipeline
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IncomingImageAssemblerTest {
    private fun encodedPackets(): List<ByteArray> {
        val pixels = ByteArray(32 * 24 * 4) { index ->
            when (index % 4) { 0 -> (index * 13).toByte(); 1 -> (index * 7).toByte(); 2 -> (index * 3).toByte(); else -> 0xFF.toByte() }
        }
        return Dither24RasterPipeline.encode(pixels, 32, 24, packetCount = 5).packets
    }

    @Test
    fun validatesOuterCrcAndRendersCompleteDither24Image() {
        val packets = encodedPackets()
        val bytes = packets.fold(ByteArray(0)) { acc, item -> acc + item }
        val image = assembleIncomingImage(packets, packets.size, bytes.size, imageTransferCrc32(bytes))
        assertEquals(4, image.pixels.size / (image.width * image.height))
        assertEquals(image.width * image.height * 4, image.pixels.size)
    }

    @Test
    fun rejectsIncompleteOrWrongSizeFragmentSets() {
        val packets = encodedPackets()
        val bytes = packets.fold(ByteArray(0)) { acc, item -> acc + item }
        assertFailsWith<IllegalArgumentException> {
            assembleIncomingImage(packets.dropLast(1), packets.size, bytes.size, imageTransferCrc32(bytes))
        }
        assertFailsWith<IllegalArgumentException> {
            assembleIncomingImage(packets, packets.size, bytes.size + 1, imageTransferCrc32(bytes))
        }
    }

    @Test
    fun rejectsCorruptedOuterCrcBeforeCodecDecode() {
        val packets = encodedPackets()
        val bytes = packets.fold(ByteArray(0)) { acc, item -> acc + item }
        assertFailsWith<IllegalArgumentException> {
            assembleIncomingImage(packets, packets.size, bytes.size, imageTransferCrc32(bytes) xor 1L)
        }
    }

    @Test
    fun crcIsIndependentOfArrayIdentity() {
        assertEquals(imageTransferCrc32(byteArrayOf(1, 2, 3)), imageTransferCrc32(byteArrayOf(1, 2, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3))
    }
}
