/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.data.manager

import org.meshtastic.core.repository.images.Dither24Codec
import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24Renderer

/** Validates and renders a complete, index-ordered set of durable Dither24 codec packets. */
internal fun assembleIncomingImage(
    fragments: List<ByteArray>,
    fragmentCount: Int,
    encodedSize: Int,
    expectedCrc32: Long,
): Dither24Renderer.RgbaImage {
    require(fragmentCount in 1..16 && fragments.size == fragmentCount) {
        "Incoming image fragment set is incomplete"
    }
    require(fragments.all { it.size in 4..192 }) { "Invalid Dither24 fragment size" }
    val actualSize = fragments.sumOf { it.size }
    require(actualSize == encodedSize) { "Incoming image encoded size mismatch" }

    val encoded = ByteArray(actualSize)
    var offset = 0
    fragments.forEach { fragment ->
        fragment.copyInto(encoded, destinationOffset = offset)
        offset += fragment.size
    }
    require(imageTransferCrc32(encoded) == expectedCrc32) { "Incoming image CRC32 mismatch" }

    val transfer = Dither24Codec.validateCompleteTransfer(fragments)
    require(transfer.packetCount == fragmentCount) {
        "Outer and codec fragment counts do not match"
    }
    return Dither24Renderer.render(Dither24Decoder.decode(fragments))
}

/** CRC-32/ISO-HDLC over the concatenated encoded packet bytes. */
internal fun imageTransferCrc32(data: ByteArray): Long {
    var crc = 0xFFFF_FFFFL
    data.forEach { byte ->
        crc = crc xor (byte.toLong() and 0xFF)
        repeat(8) {
            crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xEDB88320L else crc ushr 1
        }
    }
    return crc xor 0xFFFF_FFFFL
}
