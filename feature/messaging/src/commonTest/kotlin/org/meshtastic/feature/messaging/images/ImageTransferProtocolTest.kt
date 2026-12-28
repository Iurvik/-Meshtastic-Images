package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.ImageTransferProtocol
import org.meshtastic.core.repository.images.ImageTransferCrc16

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferProtocolTest {
    @Test
    fun imageFragmentRoundTripsUnsignedFieldsAndPayload() {
        val packet = ImageTransferProtocol.ImageFragmentPacket(
            imageId = 0xFEDC_BA98L,
            fragmentIndex = 2,
            fragmentCount = 3,
            encodedSize = 500,
            imageCrc32 = 0x89AB_CDEFL,
            fragmentData = byteArrayOf(0x32, 0x10, 0x7F, 1, 2, 3),
        )
        val encoded = ImageTransferProtocol.encodeImageFragment(packet)
        val decoded = ImageTransferProtocol.decodeImageFragment(encoded)

        assertEquals(24, encoded.size)
        assertEquals(packet.imageId, decoded.imageId)
        assertEquals(packet.fragmentIndex, decoded.fragmentIndex)
        assertEquals(packet.fragmentCount, decoded.fragmentCount)
        assertEquals(packet.encodedSize, decoded.encodedSize)
        assertEquals(packet.imageCrc32, decoded.imageCrc32)
        assertContentEquals(packet.fragmentData, decoded.fragmentData)
    }

    @Test
    fun imageFragmentUsesBigEndianAndExactHeaderLayout() {
        val encoded = ImageTransferProtocol.encodeImageFragment(
            ImageTransferProtocol.ImageFragmentPacket(
                imageId = 0x01020304L,
                fragmentIndex = 0,
                fragmentCount = 1,
                encodedSize = 3,
                imageCrc32 = 0xA1B2C3D4L,
                fragmentData = byteArrayOf(0x30, 0, 0),
            ),
        )

        assertContentEquals(
            byteArrayOf(
                0x4D, 0x49, 1, 1,
                1, 2, 3, 4,
                0, 1,
                0, 3,
                0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte(),
                0x09, 0x39,
                0x30, 0, 0,
            ),
            encoded,
        )
    }

    @Test
    fun rejectsFragmentWithCorruptCrc16() {
        val encoded = ImageTransferProtocol.encodeImageFragment(
            ImageTransferProtocol.ImageFragmentPacket(
                imageId = 1,
                fragmentIndex = 0,
                fragmentCount = 1,
                encodedSize = 3,
                imageCrc32 = 0,
                fragmentData = byteArrayOf(0x30, 0, 0),
            ),
        )
        encoded[18] = 1
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.decodeImageFragment(encoded)
        }
    }

    @Test
    fun rejectsCodecIndexMismatch() {
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeImageFragment(
                ImageTransferProtocol.ImageFragmentPacket(
                    imageId = 1,
                    fragmentIndex = 1,
                    fragmentCount = 2,
                    encodedSize = 6,
                    imageCrc32 = 0,
                    fragmentData = byteArrayOf(0x30, 0, 0),
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidFragmentCountAndLength() {
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeImageFragment(
                ImageTransferProtocol.ImageFragmentPacket(
                    imageId = 1,
                    fragmentIndex = 0,
                    fragmentCount = 17,
                    encodedSize = 3,
                    imageCrc32 = 0,
                    fragmentData = byteArrayOf(0x30, 0, 0),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.decodeImageFragment(ByteArray(17))
        }
    }

    @Test
    fun recoveryRequestRoundTripsAndHasFixedLength() {
        val request = ImageTransferProtocol.RecoveryRequest(
            imageId = 0xFEDC_BA98L,
            targetSenderNode = 0x89AB_CDEFL,
            imageCrc32 = 0x1020_3040L,
            fragmentCount = 16,
            round = 3,
            missingMask = 0x8001,
        )
        val encoded = ImageTransferProtocol.encodeRecoveryRequest(request)
        val decoded = ImageTransferProtocol.decodeRecoveryRequest(encoded)

        assertEquals(20, encoded.size)
        assertEquals(request, decoded)
    }

    @Test
    fun rejectsRecoveryMaskBitsOutsideFragmentCount() {
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryRequest(
                ImageTransferProtocol.RecoveryRequest(
                    imageId = 1,
                    targetSenderNode = 2,
                    imageCrc32 = 0,
                    fragmentCount = 3,
                    round = 1,
                    missingMask = 0x0009,
                ),
            )
        }
    }

    @Test
    fun rejectsZeroRecoveryMaskAndInvalidRound() {
        val base = ImageTransferProtocol.RecoveryRequest(
            imageId = 1,
            targetSenderNode = 2,
            imageCrc32 = 0,
            fragmentCount = 1,
            round = 1,
            missingMask = 1,
        )
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryRequest(base.copy(missingMask = 0))
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryRequest(base.copy(round = 4))
        }
    }


    @Test
    fun recoveryResponseRoundTripsWithFixedWireLayout() {
        val response = ImageTransferProtocol.RecoveryResponse(
            imageId = 0xFEDC_BA98L,
            imageCrc32 = 0x1020_3040L,
            fragmentCount = 16,
            requestedRound = 2,
            latestRound = 2,
            status = ImageTransferProtocol.RecoveryResponseStatus.ACCEPTED,
            requestedMask = 0x8001,
            acceptedMask = 0x8001,
        )
        val encoded = ImageTransferProtocol.encodeRecoveryResponse(response)

        assertEquals(20, encoded.size)
        assertContentEquals(
            byteArrayOf(
                0x4D, 0x49, 1, 3,
                0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte(), 0x98.toByte(),
                0x10, 0x20, 0x30, 0x40,
                16, 2, 2, 1,
                0x80.toByte(), 0x01, 0x80.toByte(), 0x01,
            ),
            encoded,
        )
        assertEquals(response, ImageTransferProtocol.decodeRecoveryResponse(encoded))
    }

    @Test
    fun recoveryResponseSupportsAllDefinedStatuses() {
        val base = ImageTransferProtocol.RecoveryResponse(
            imageId = 1,
            imageCrc32 = 0,
            fragmentCount = 2,
            requestedRound = 1,
            latestRound = 0,
            status = ImageTransferProtocol.RecoveryResponseStatus.REJECTED,
            requestedMask = 3,
            acceptedMask = 0,
        )
        ImageTransferProtocol.RecoveryResponseStatus.entries.forEach { status ->
            val acceptedMask = if (status == ImageTransferProtocol.RecoveryResponseStatus.ACCEPTED) 1 else 0
            val response = base.copy(status = status, acceptedMask = acceptedMask)
            assertEquals(response, ImageTransferProtocol.decodeRecoveryResponse(
                ImageTransferProtocol.encodeRecoveryResponse(response),
            ))
        }
    }

    @Test
    fun rejectsMalformedRecoveryResponses() {
        val base = ImageTransferProtocol.RecoveryResponse(
            imageId = 1,
            imageCrc32 = 0,
            fragmentCount = 2,
            requestedRound = 1,
            latestRound = 0,
            status = ImageTransferProtocol.RecoveryResponseStatus.REJECTED,
            requestedMask = 3,
            acceptedMask = 0,
        )
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryResponse(base.copy(requestedMask = 0))
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryResponse(base.copy(acceptedMask = 1))
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryResponse(
                base.copy(status = ImageTransferProtocol.RecoveryResponseStatus.ACCEPTED, acceptedMask = 0),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.encodeRecoveryResponse(base.copy(latestRound = 4))
        }
        val unknownStatus = ImageTransferProtocol.encodeRecoveryResponse(base).also { it[15] = 99 }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.decodeRecoveryResponse(unknownStatus)
        }
        assertFailsWith<IllegalArgumentException> {
            ImageTransferProtocol.decodeRecoveryResponse(ByteArray(19))
        }
    }

    @Test
    fun crc16MatchesCcittFalseCheckValue() {
        assertEquals(0x29B1, ImageTransferCrc16.calculate("123456789".encodeToByteArray()))
    }
}
