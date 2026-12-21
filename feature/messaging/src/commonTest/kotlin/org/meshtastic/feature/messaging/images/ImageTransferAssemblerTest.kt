package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.ImageTransferProtocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ImageTransferAssemblerTest {
    private fun packet(
        index: Int,
        count: Int,
        encoded: ByteArray,
        crc: Long = ImageCrc.calculate(encoded),
        imageId: Long = 42,
        encodedSize: Int = encoded.size,
    ) = ImageTransferProtocol.ImageFragmentPacket(
        imageId = imageId,
        fragmentIndex = index,
        fragmentCount = count,
        encodedSize = encodedSize,
        imageCrc32 = crc,
        fragmentData = encoded.copyOfRange(index * 3, index * 3 + 3).also {
            it[0] = ((it[0].toInt() and 0xF0) or index).toByte()
        },
    )

    private fun twoPackets(imageId: Long = 42): Pair<ByteArray, List<ImageTransferProtocol.ImageFragmentPacket>> {
        val encoded = byteArrayOf(0x30, 1, 2, 0x31, 3, 4)
        return encoded to listOf(packet(0, 2, encoded, imageId = imageId), packet(1, 2, encoded, imageId = imageId))
    }

    @Test
    fun reassemblesOutOfOrderFragmentsAndChecksWholeImageCrc32() {
        val (encoded, packets) = twoPackets()
        val assembler = ImageTransferAssembler()

        assertNull(assembler.add(0xAABBCCDDL, packets[1]))
        assertContentEquals(encoded, assembler.add(0xAABBCCDDL, packets[0]))
        assertNull(assembler.getProgress(0xAABBCCDDL, 42))
    }

    @Test
    fun identicalDuplicateDoesNotCompleteOrCorruptTransfer() {
        val (encoded, packets) = twoPackets()
        val assembler = ImageTransferAssembler()

        assertNull(assembler.add(1, packets[0]))
        assertNull(assembler.add(1, packets[0]))
        assertContentEquals(encoded, assembler.add(1, packets[1]))
    }

    @Test
    fun sameImageIdFromDifferentSendersIsKeptSeparate() {
        val (_, packets) = twoPackets()
        val assembler = ImageTransferAssembler()

        assertNull(assembler.add(10, packets[0]))
        assertNull(assembler.add(20, packets[1]))
        assertEquals(1, assembler.getProgress(10, 42)?.receivedFragments)
        assertEquals(1, assembler.getProgress(20, 42)?.receivedFragments)
        assertEquals(0b10, assembler.getProgress(10, 42)?.missingMask)
        assertEquals(0b01, assembler.getProgress(20, 42)?.missingMask)
    }

    @Test
    fun rejectsConflictingDuplicateBytes() {
        val (_, packets) = twoPackets()
        val assembler = ImageTransferAssembler()
        assembler.add(1, packets[0])

        assertFailsWith<IllegalArgumentException> {
            assembler.add(1, packets[0].copy(fragmentData = byteArrayOf(0x30, 9, 9)))
        }
        assertEquals(1, assembler.getProgress(1, 42)?.receivedFragments)
    }

    @Test
    fun rejectsInconsistentTransferMetadata() {
        val (_, packets) = twoPackets()
        val assembler = ImageTransferAssembler()
        assembler.add(1, packets[0])

        assertFailsWith<IllegalArgumentException> {
            assembler.add(1, packets[1].copy(imageCrc32 = packets[1].imageCrc32 xor 1L))
        }
    }

    @Test
    fun rejectsCompletedImageWithWrongEncodedSize() {
        val (encoded, _) = twoPackets()
        val packets = listOf(
            packet(0, 2, encoded, encodedSize = encoded.size + 1),
            packet(1, 2, encoded, encodedSize = encoded.size + 1),
        )
        val assembler = ImageTransferAssembler()
        assertNull(assembler.add(1, packets[0]))

        assertFailsWith<IllegalArgumentException> {
            assembler.add(1, packets[1])
        }
        assertNull(assembler.getProgress(1, 42))
    }

    @Test
    fun rejectsCompletedImageWithWrongCrc32AndDropsInvalidAssembly() {
        val (encoded, packets) = twoPackets()
        val wrongCrc = ImageCrc.calculate(encoded) xor 1L
        val corruptedPackets = packets.map { it.copy(imageCrc32 = wrongCrc) }
        val assembler = ImageTransferAssembler()
        assembler.add(1, corruptedPackets[0])

        assertFailsWith<IllegalArgumentException> {
            assembler.add(1, corruptedPackets[1])
        }
        assertNull(assembler.getProgress(1, 42))
    }

    @Test
    fun expiresIncompleteTransfersAfterConfiguredTimeout() {
        val (_, packets) = twoPackets()
        val assembler = ImageTransferAssembler(timeout = kotlin.time.Duration.ZERO)
        assembler.add(1, packets[0])

        assertEquals(1, assembler.cleanupExpired())
        assertNull(assembler.getProgress(1, 42))
    }

    @Test
    fun rejectsSenderNodeOutsideUint32Range() {
        val (_, packets) = twoPackets()
        assertFailsWith<IllegalArgumentException> {
            ImageTransferAssembler().add(0x1_0000_0000L, packets[0])
        }
    }
}
