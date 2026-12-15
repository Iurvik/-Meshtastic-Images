package org.meshtastic.feature.messaging.images

/**
 * One fragment of an encoded image.
 *
 * @param imageId Identifies the image being transferred.
 * @param index Zero-based fragment index.
 * @param totalFragments Total number of fragments.
 * @param data Fragment payload.
 * @param crc32 CRC-32 checksum of the complete image.
 */
data class ImageFragment(
    val imageId: Int,
    val index: Int,
    val totalFragments: Int,
    val data: ByteArray,
    val crc32: Long? = null,
)

/**
 * Splits an encoded image into smaller fragments.
 */
object ImageFragmenter {

    const val FRAGMENT_SIZE_BYTES = 128

    fun split(
        imageId: Int,
        imageData: ByteArray,
    ): List<ImageFragment> {
        require(imageData.isNotEmpty()) {
            "Image data must not be empty"
        }

        val totalFragments =
            (imageData.size + FRAGMENT_SIZE_BYTES - 1) / FRAGMENT_SIZE_BYTES

        val crc32 = ImageCrc.calculate(imageData)

        return List(totalFragments) { index ->
            val start = index * FRAGMENT_SIZE_BYTES
            val end = minOf(start + FRAGMENT_SIZE_BYTES, imageData.size)

            ImageFragment(
                imageId = imageId,
                index = index,
                totalFragments = totalFragments,
                data = imageData.copyOfRange(start, end),
                crc32 = crc32,
            )
        }
    }
}
