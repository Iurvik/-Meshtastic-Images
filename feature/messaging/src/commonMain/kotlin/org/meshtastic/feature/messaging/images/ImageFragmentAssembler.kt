package org.meshtastic.feature.messaging.images

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Progress information for an image being received.
 */
data class ImageFragmentProgress(
    val imageId: Int,
    val receivedFragments: Int,
    val totalFragments: Int,
    val missingFragmentIndices: List<Int>,
) {
    val progressPercent: Int
        get() = receivedFragments * 100 / totalFragments
}

/**
 * Collects image fragments and reconstructs the original image.
 */
class ImageFragmentAssembler(
    private val timeout: Duration = 2.minutes,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {

    private data class ImageAssembly(
        val totalFragments: Int,
        val crc32: Long?,
        var lastActivity: TimeMark,
        val fragments: MutableMap<Int, ByteArray> = mutableMapOf(),
    )

    private val assemblies = mutableMapOf<Int, ImageAssembly>()

    fun add(fragment: ImageFragment): ByteArray? {
        cleanupExpired()

        require(fragment.totalFragments in 1..MAX_FRAGMENTS) {
            "Invalid total fragments count"
        }
        require(fragment.index in 0 until fragment.totalFragments) {
            "Invalid fragment index"
        }
        require(fragment.data.isNotEmpty()) {
            "Fragment data must not be empty"
        }
        require(fragment.data.size <= ImageFragmenter.FRAGMENT_SIZE_BYTES) {
            "Fragment data is too large"
        }

        val assembly = assemblies.getOrPut(fragment.imageId) {
            ImageAssembly(
                totalFragments = fragment.totalFragments,
                crc32 = fragment.crc32,
                lastActivity = timeSource.markNow(),
            )
        }

        require(assembly.totalFragments == fragment.totalFragments) {
            "Inconsistent total fragments count"
        }

        require(assembly.crc32 == fragment.crc32) {
            "Inconsistent CRC-32 checksum"
        }

        assembly.lastActivity = timeSource.markNow()

        val existing = assembly.fragments[fragment.index]

        if (existing != null) {
            require(existing.contentEquals(fragment.data)) {
                "Conflicting duplicate fragment"
            }
        } else {
            assembly.fragments[fragment.index] = fragment.data.copyOf()
        }

        if (assembly.fragments.size != assembly.totalFragments) {
            return null
        }

        val result = (0 until assembly.totalFragments)
            .flatMap { index -> assembly.fragments.getValue(index).toList() }
            .toByteArray()

        if (assembly.crc32 != null) {
            if (ImageCrc.calculate(result) != assembly.crc32) {
                assemblies.remove(fragment.imageId)
                throw IllegalArgumentException("CRC-32 checksum mismatch")
            }
        }

        assemblies.remove(fragment.imageId)

        return result
    }

    /**
     * Returns progress for an incomplete image.
     */
    fun getProgress(imageId: Int): ImageFragmentProgress? {
        cleanupExpired()

        val assembly = assemblies[imageId] ?: return null
        val missingIndices = (0 until assembly.totalFragments)
            .filter { it !in assembly.fragments }

        return ImageFragmentProgress(
            imageId = imageId,
            receivedFragments = assembly.fragments.size,
            totalFragments = assembly.totalFragments,
            missingFragmentIndices = missingIndices,
        )
    }

    /**
     * Removes incomplete images that have been inactive for too long.
     *
     * @return Number of removed image assemblies.
     */
    fun cleanupExpired(): Int {
        val expiredIds = assemblies
            .filterValues { it.lastActivity.elapsedNow() >= timeout }
            .keys
            .toList()

        expiredIds.forEach { assemblies.remove(it) }

        return expiredIds.size
    }

    companion object {
        private const val MAX_FRAGMENTS = 64
    }
}
