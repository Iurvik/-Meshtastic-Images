package org.meshtastic.core.repository.images

/**
 * Wire-format codec for Image Transfer Protocol v1.
 *
 * This layer is deliberately independent of radio, persistence, and image codecs.
 */
object ImageTransferProtocol {
    const val VERSION = 1
    const val IMAGE_FRAGMENT_TYPE = 1
    const val RECOVERY_REQUEST_TYPE = 2
    const val RECOVERY_RESPONSE_TYPE = 3
    const val IMAGE_FRAGMENT_HEADER_SIZE = 18
    const val RECOVERY_REQUEST_SIZE = 20
    const val RECOVERY_RESPONSE_SIZE = 20
    const val MAX_FRAGMENT_COUNT = 16
    const val MAX_CODEC_FRAGMENT_SIZE = 192
    const val MAX_ENCODED_SIZE = MAX_FRAGMENT_COUNT * MAX_CODEC_FRAGMENT_SIZE

    private const val MAGIC_0 = 0x4D
    private const val MAGIC_1 = 0x49
    private const val CODEC_WRAPPER_SIZE = 3
    private const val MAX_RECOVERY_ROUNDS = 3
    private const val UINT32_MAX = 0xFFFF_FFFFL

    data class ImageFragmentPacket(
        val imageId: Long,
        val fragmentIndex: Int,
        val fragmentCount: Int,
        val encodedSize: Int,
        val imageCrc32: Long,
        val fragmentData: ByteArray,
    )

    data class RecoveryRequest(
        val imageId: Long,
        val targetSenderNode: Long,
        val imageCrc32: Long,
        val fragmentCount: Int,
        val round: Int,
        val missingMask: Int,
    )

    enum class RecoveryResponseStatus(val wireValue: Int) {
        ACCEPTED(1),
        DUPLICATE(2),
        STALE_ROUND(3),
        FUTURE_ROUND(4),
        REJECTED(5);

        companion object {
            fun fromWireValue(value: Int): RecoveryResponseStatus =
                entries.firstOrNull { it.wireValue == value }
                    ?: throw IllegalArgumentException("Unknown recovery response status")
        }
    }

    data class RecoveryResponse(
        val imageId: Long,
        val imageCrc32: Long,
        val fragmentCount: Int,
        val requestedRound: Int,
        val latestRound: Int,
        val status: RecoveryResponseStatus,
        val requestedMask: Int,
        val acceptedMask: Int,
    )

    fun encodeImageFragment(packet: ImageFragmentPacket): ByteArray {
        validateImageFragment(packet)
        val result = ByteArray(IMAGE_FRAGMENT_HEADER_SIZE + packet.fragmentData.size)
        writeMagicAndType(result, IMAGE_FRAGMENT_TYPE)
        writeUInt32(result, 4, packet.imageId)
        result[8] = packet.fragmentIndex.toByte()
        result[9] = packet.fragmentCount.toByte()
        writeUInt16(result, 10, packet.encodedSize)
        writeUInt32(result, 12, packet.imageCrc32)
        writeUInt16(result, 16, ImageTransferCrc16.calculate(packet.fragmentData))
        packet.fragmentData.copyInto(result, IMAGE_FRAGMENT_HEADER_SIZE)
        return result
    }

    fun decodeImageFragment(bytes: ByteArray): ImageFragmentPacket {
        require(bytes.size in (IMAGE_FRAGMENT_HEADER_SIZE + CODEC_WRAPPER_SIZE)..(IMAGE_FRAGMENT_HEADER_SIZE + MAX_CODEC_FRAGMENT_SIZE)) {
            "Invalid IMAGE_FRAGMENT packet length"
        }
        validateMagicAndType(bytes, IMAGE_FRAGMENT_TYPE)
        val packet = ImageFragmentPacket(
            imageId = readUInt32(bytes, 4),
            fragmentIndex = bytes[8].toInt() and 0xFF,
            fragmentCount = bytes[9].toInt() and 0xFF,
            encodedSize = readUInt16(bytes, 10),
            imageCrc32 = readUInt32(bytes, 12),
            fragmentData = bytes.copyOfRange(IMAGE_FRAGMENT_HEADER_SIZE, bytes.size),
        )
        validateImageFragment(packet)
        require(ImageTransferCrc16.calculate(packet.fragmentData) == readUInt16(bytes, 16)) {
            "IMAGE_FRAGMENT CRC16 mismatch"
        }
        return packet
    }

    fun encodeRecoveryRequest(request: RecoveryRequest): ByteArray {
        validateRecoveryRequest(request)
        return ByteArray(RECOVERY_REQUEST_SIZE).also { result ->
            writeMagicAndType(result, RECOVERY_REQUEST_TYPE)
            writeUInt32(result, 4, request.imageId)
            writeUInt32(result, 8, request.targetSenderNode)
            writeUInt32(result, 12, request.imageCrc32)
            result[16] = request.fragmentCount.toByte()
            result[17] = request.round.toByte()
            writeUInt16(result, 18, request.missingMask)
        }
    }

    fun decodeRecoveryRequest(bytes: ByteArray): RecoveryRequest {
        require(bytes.size == RECOVERY_REQUEST_SIZE) { "Invalid RECOVERY_REQUEST packet length" }
        validateMagicAndType(bytes, RECOVERY_REQUEST_TYPE)
        return RecoveryRequest(
            imageId = readUInt32(bytes, 4),
            targetSenderNode = readUInt32(bytes, 8),
            imageCrc32 = readUInt32(bytes, 12),
            fragmentCount = bytes[16].toInt() and 0xFF,
            round = bytes[17].toInt() and 0xFF,
            missingMask = readUInt16(bytes, 18),
        ).also(::validateRecoveryRequest)
    }

    fun encodeRecoveryResponse(response: RecoveryResponse): ByteArray {
        validateRecoveryResponse(response)
        return ByteArray(RECOVERY_RESPONSE_SIZE).also { result ->
            writeMagicAndType(result, RECOVERY_RESPONSE_TYPE)
            writeUInt32(result, 4, response.imageId)
            writeUInt32(result, 8, response.imageCrc32)
            result[12] = response.fragmentCount.toByte()
            result[13] = response.requestedRound.toByte()
            result[14] = response.latestRound.toByte()
            result[15] = response.status.wireValue.toByte()
            writeUInt16(result, 16, response.requestedMask)
            writeUInt16(result, 18, response.acceptedMask)
        }
    }

    fun decodeRecoveryResponse(bytes: ByteArray): RecoveryResponse {
        require(bytes.size == RECOVERY_RESPONSE_SIZE) { "Invalid RECOVERY_RESPONSE packet length" }
        validateMagicAndType(bytes, RECOVERY_RESPONSE_TYPE)
        return RecoveryResponse(
            imageId = readUInt32(bytes, 4),
            imageCrc32 = readUInt32(bytes, 8),
            fragmentCount = bytes[12].toInt() and 0xFF,
            requestedRound = bytes[13].toInt() and 0xFF,
            latestRound = bytes[14].toInt() and 0xFF,
            status = RecoveryResponseStatus.fromWireValue(bytes[15].toInt() and 0xFF),
            requestedMask = readUInt16(bytes, 16),
            acceptedMask = readUInt16(bytes, 18),
        ).also(::validateRecoveryResponse)
    }

    private fun validateRecoveryResponse(response: RecoveryResponse) {
        require(response.imageId in 1L..UINT32_MAX) { "imageId must be a non-zero uint32" }
        require(response.imageCrc32 in 0L..UINT32_MAX) { "imageCrc32 must be a uint32" }
        require(response.fragmentCount in 1..MAX_FRAGMENT_COUNT) { "Invalid fragmentCount" }
        require(response.requestedRound in 1..MAX_RECOVERY_ROUNDS) { "Invalid requested recovery round" }
        require(response.latestRound in 0..MAX_RECOVERY_ROUNDS) { "Invalid latest recovery round" }
        val allowedMask = (1 shl response.fragmentCount) - 1
        require(
            response.requestedMask in 1..0xFFFF &&
                (response.requestedMask and allowedMask) == response.requestedMask,
        ) { "requestedMask must be non-zero and contain only valid fragment bits" }
        require(
            response.acceptedMask in 0..0xFFFF &&
                (response.acceptedMask and allowedMask) == response.acceptedMask &&
                (response.acceptedMask and response.requestedMask) == response.acceptedMask,
        ) { "acceptedMask must be a subset of requestedMask" }
        if (response.status == RecoveryResponseStatus.ACCEPTED) {
            require(response.acceptedMask != 0) { "ACCEPTED response must include accepted fragments" }
        } else {
            require(response.acceptedMask == 0) { "Non-ACCEPTED response cannot include accepted fragments" }
        }
    }

    private fun validateImageFragment(packet: ImageFragmentPacket) {
        require(packet.imageId in 1L..UINT32_MAX) { "imageId must be a non-zero uint32" }
        require(packet.fragmentCount in 1..MAX_FRAGMENT_COUNT) { "Invalid fragmentCount" }
        require(packet.fragmentIndex in 0 until packet.fragmentCount) { "Invalid fragmentIndex" }
        require(packet.encodedSize in 1..MAX_ENCODED_SIZE) { "Invalid encodedSize" }
        require(packet.encodedSize >= packet.fragmentCount * CODEC_WRAPPER_SIZE) {
            "encodedSize is too small for fragmentCount"
        }
        require(packet.encodedSize <= packet.fragmentCount * MAX_CODEC_FRAGMENT_SIZE) {
            "encodedSize is too large for fragmentCount"
        }
        require(packet.imageCrc32 in 0L..UINT32_MAX) { "imageCrc32 must be a uint32" }
        require(packet.fragmentData.size in CODEC_WRAPPER_SIZE..MAX_CODEC_FRAGMENT_SIZE) {
            "fragmentData must contain the 3-byte codec wrapper and be at most 192 bytes"
        }
        val embeddedIndex = packet.fragmentData[0].toInt() and 0x0F
        require(embeddedIndex == packet.fragmentIndex) {
            "Codec fragment index does not match outer fragmentIndex"
        }
    }

    private fun validateRecoveryRequest(request: RecoveryRequest) {
        require(request.imageId in 1L..UINT32_MAX) { "imageId must be a non-zero uint32" }
        require(request.targetSenderNode in 0L..UINT32_MAX) { "targetSenderNode must be a uint32" }
        require(request.imageCrc32 in 0L..UINT32_MAX) { "imageCrc32 must be a uint32" }
        require(request.fragmentCount in 1..MAX_FRAGMENT_COUNT) { "Invalid fragmentCount" }
        require(request.round in 1..MAX_RECOVERY_ROUNDS) { "Invalid recovery round" }
        val allowedMask = (1 shl request.fragmentCount) - 1
        require(
            request.missingMask in 1..0xFFFF &&
                (request.missingMask and allowedMask) == request.missingMask,
        ) {
            "missingMask must be non-zero and contain only valid fragment bits"
        }
    }

    private fun writeMagicAndType(destination: ByteArray, type: Int) {
        destination[0] = MAGIC_0.toByte()
        destination[1] = MAGIC_1.toByte()
        destination[2] = VERSION.toByte()
        destination[3] = type.toByte()
    }

    private fun validateMagicAndType(bytes: ByteArray, expectedType: Int) {
        require((bytes[0].toInt() and 0xFF) == MAGIC_0 && (bytes[1].toInt() and 0xFF) == MAGIC_1) {
            "Invalid image protocol magic"
        }
        require((bytes[2].toInt() and 0xFF) == VERSION) { "Unsupported image protocol version" }
        require((bytes[3].toInt() and 0xFF) == expectedType) { "Unexpected image packet type" }
    }

    private fun writeUInt16(destination: ByteArray, offset: Int, value: Int) {
        destination[offset] = (value ushr 8).toByte()
        destination[offset + 1] = value.toByte()
    }

    private fun readUInt16(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 8) or (source[offset + 1].toInt() and 0xFF)

    private fun writeUInt32(destination: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 4) {
            destination[offset + index] = (value ushr (24 - index * 8)).toByte()
        }
    }

    private fun readUInt32(source: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 4) {
            value = (value shl 8) or (source[offset + index].toLong() and 0xFFL)
        }
        return value
    }
}

/** CRC-16/CCITT-FALSE, calculated over fragmentData only. */
object ImageTransferCrc16 {
    fun calculate(data: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc
    }
}
