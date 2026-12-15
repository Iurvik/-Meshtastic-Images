package org.meshtastic.feature.messaging.images

/**
 * Calculates CRC-32 checksum for image data.
 */
object ImageCrc {

    fun calculate(data: ByteArray): Long {
        var crc = 0xFFFFFFFFL

        for (byte in data) {
            crc = crc xor (byte.toLong() and 0xFF)

            repeat(8) {
                crc = if ((crc and 1L) != 0L) {
                    (crc ushr 1) xor 0xEDB88320L
                } else {
                    crc ushr 1
                }
            }
        }

        return crc xor 0xFFFFFFFFL
    }
}
