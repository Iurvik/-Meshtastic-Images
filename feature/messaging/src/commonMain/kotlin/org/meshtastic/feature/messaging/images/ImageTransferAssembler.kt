package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.ImageTransferProtocol

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * In-memory v1 fragment reassembler.
 *
 * Sender identity is supplied by MeshPacket.from and is part of the transfer key.
 * Persistence and recovery scheduling are intentionally handled by later layers.
 */
data class ImageTransferAssemblyProgress(
    val senderNode: Long,
    val imageId: Long,
    val receivedFragments: Int,
    val fragmentCount: Int,
    val missingMask: Int,
) {
    val progressPercent: Int
        get() = receivedFragments * 100 / fragmentCount
}

class ImageTransferAssembler(
    private val timeout: Duration = 24.hours,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private data class TransferKey(val senderNode: Long, val imageId: Long)

    private data class Assembly(
        val fragmentCount: Int,
        val encodedSize: Int,
        val imageCrc32: Long,
        var lastNewFragmentAt: TimeMark,
        val fragments: MutableMap<Int, ByteArray> = mutableMapOf(),
    )

    private val assemblies = mutableMapOf<TransferKey, Assembly>()

    /**
     * Adds a CRC16-validated fragment.
     *
     * Returns the complete encoded image only after exact-size and CRC32 validation.
     * Identical duplicates are ignored; conflicting duplicates and metadata are rejected.
     */
    fun add(senderNode: Long, fragment: ImageTransferProtocol.ImageFragmentPacket): ByteArray? {
        require(senderNode in 0L..UINT32_MAX) { "senderNode must be a uint32" }
        // Validate packet fields even when the caller constructed the model directly.
        ImageTransferProtocol.encodeImageFragment(fragment)
        cleanupExpired()

        val key = TransferKey(senderNode, fragment.imageId)
        val assembly = assemblies.getOrPut(key) {
            Assembly(
                fragmentCount = fragment.fragmentCount,
                encodedSize = fragment.encodedSize,
                imageCrc32 = fragment.imageCrc32,
                lastNewFragmentAt = timeSource.markNow(),
            )
        }

        require(
            assembly.fragmentCount == fragment.fragmentCount &&
                assembly.encodedSize == fragment.encodedSize &&
                assembly.imageCrc32 == fragment.imageCrc32,
        ) {
            "Inconsistent metadata for image transfer"
        }

        val existing = assembly.fragments[fragment.fragmentIndex]
        if (existing != null) {
            require(existing.contentEquals(fragment.fragmentData)) {
                "Conflicting duplicate image fragment"
            }
            return null
        }

        val newTotalSize = assembly.fragments.values.sumOf { it.size } + fragment.fragmentData.size
        require(newTotalSize <= assembly.encodedSize) {
            "Received fragment bytes exceed encodedSize"
        }

        assembly.fragments[fragment.fragmentIndex] = fragment.fragmentData.copyOf()
        assembly.lastNewFragmentAt = timeSource.markNow()

        if (assembly.fragments.size != assembly.fragmentCount) return null

        val result = ByteArray(newTotalSize)
        var offset = 0
        for (index in 0 until assembly.fragmentCount) {
            val bytes = assembly.fragments[index] ?: return null
            bytes.copyInto(result, destinationOffset = offset)
            offset += bytes.size
        }

        if (result.size != assembly.encodedSize) {
            assemblies.remove(key)
            throw IllegalArgumentException("Reassembled image size does not match encodedSize")
        }
        if (ImageCrc.calculate(result) != assembly.imageCrc32) {
            assemblies.remove(key)
            throw IllegalArgumentException("Reassembled image CRC32 mismatch")
        }

        assemblies.remove(key)
        return result
    }

    fun getProgress(senderNode: Long, imageId: Long): ImageTransferAssemblyProgress? {
        cleanupExpired()
        val assembly = assemblies[TransferKey(senderNode, imageId)] ?: return null
        val receivedMask = assembly.fragments.keys.fold(0) { mask, index ->
            mask or (1 shl index)
        }
        val allMask = (1 shl assembly.fragmentCount) - 1
        return ImageTransferAssemblyProgress(
            senderNode = senderNode,
            imageId = imageId,
            receivedFragments = assembly.fragments.size,
            fragmentCount = assembly.fragmentCount,
            missingMask = allMask and receivedMask.inv(),
        )
    }

    /** Removes transfers with no newly received valid fragment within the retention window. */
    fun cleanupExpired(): Int {
        val expired = assemblies.filterValues {
            it.lastNewFragmentAt.elapsedNow() >= timeout
        }.keys.toList()
        expired.forEach { assemblies.remove(it) }
        return expired.size
    }

    private companion object {
        const val UINT32_MAX = 0xFFFF_FFFFL
    }
}
