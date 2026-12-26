/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.data.manager

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.model.ContactKey
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.core.repository.ImageTransferQueueRepository
import org.meshtastic.core.repository.NodeManager
import org.meshtastic.core.repository.RadioInterfaceService
import org.meshtastic.core.repository.RadioSessionContext
import kotlin.random.Random

/** Validates codec output and atomically stores a complete outgoing transfer in the active device database. */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageTransferQueueRepositoryImpl(
    private val databaseProvider: DatabaseProvider,
    private val nodeManager: NodeManager,
    private val radioInterfaceService: RadioInterfaceService,
) : ImageTransferQueueRepository {

    override suspend fun enqueue(contactKey: String, encodedFragments: List<ByteArray>): Long {
        require(contactKey.isNotBlank()) { "A conversation is required" }
        imageTransferChannel(contactKey)
        require(encodedFragments.size in 1..MAX_FRAGMENT_COUNT) { "Image must contain 1–16 fragments" }
        encodedFragments.forEachIndexed { index, bytes ->
            require(bytes.size in MIN_FRAGMENT_SIZE..MAX_FRAGMENT_SIZE) { "Invalid codec fragment size at $index" }
            require((bytes[0].toInt() and 0x0F) == index) { "Codec fragment index mismatch at $index" }
        }
        val encodedSize = encodedFragments.sumOf { it.size }
        require(encodedSize in 1..MAX_ENCODED_SIZE) { "Encoded image is too large" }
        // Bind the sender identity and durable outbox write to one radio session. Reading the
        // global node number and current database independently can otherwise pair device A's
        // node ID with device B's database during a fast selection change.
        val session = requireNotNull(radioInterfaceService.activeSession.value) {
            "No active radio session is available for image transfer"
        }
        check(radioInterfaceService.isSessionActive(session)) { "Radio session is no longer active" }
        val localNode = requireNotNull(
            localNodeNumForImageSessionIdentity(session, nodeManager.connectionIdentity.value),
        ) { "Local node identity is not ready for the active radio session" }
        check(
            isImageTransferQueueSessionCurrent(
                session,
                radioInterfaceService.activeSession.value,
                radioInterfaceService.isSessionActive(session),
            ),
        ) { "Radio session changed while preparing image transfer" }
        val senderNode = localNode.toLong() and UINT32_MAX
        val now = nowMillis
        val imageCrc32 = crc32(encodedFragments)
        repeat(IMAGE_ID_ATTEMPTS) {
            val candidate = Random.nextLong(1L, UINT32_MAX + 1L)
            val transfer = ImageTransferEntity(
                senderNode = senderNode,
                imageId = candidate,
                fragmentCount = encodedFragments.size,
                encodedSize = encodedSize,
                imageCrc32 = imageCrc32,
                isOutgoing = true,
                contactKey = contactKey,
                createdAt = now,
                updatedAt = now,
                lastFragmentAt = now,
            )
            val fragments = encodedFragments.mapIndexed { index, bytes ->
                ImageTransferFragmentEntity(
                    senderNode = senderNode,
                    imageId = candidate,
                    fragmentIndex = index,
                    fragmentData = bytes.copyOf(),
                    status = ImageTransferFragmentEntity.STATUS_PENDING,
                    updatedAt = now,
                )
            }
            val inserted = databaseProvider.withDbForAddress(session.address) { db ->
                db.imageTransferDao().insertOutgoingTransfer(transfer, fragments)
            } ?: error("No database is available for the active image-transfer session")
            if (inserted) return candidate
        }
        error("Could not allocate a unique image ID")
    }

    private fun crc32(fragments: List<ByteArray>): Long {
        var crc = 0xFFFF_FFFFL
        fragments.forEach { bytes ->
            bytes.forEach { byte ->
                crc = crc xor (byte.toLong() and 0xFFL)
                repeat(8) {
                    crc = if ((crc and 1L) != 0L) (crc ushr 1) xor CRC32_POLYNOMIAL else crc ushr 1
                }
            }
        }
        return crc xor 0xFFFF_FFFFL
    }

    private companion object {
        const val MAX_FRAGMENT_COUNT = 16
        const val MIN_FRAGMENT_SIZE = 3
        const val MAX_FRAGMENT_SIZE = 192
        const val MAX_ENCODED_SIZE = MAX_FRAGMENT_COUNT * MAX_FRAGMENT_SIZE
        const val IMAGE_ID_ATTEMPTS = 16
        const val UINT32_MAX = 0xFFFF_FFFFL
        const val CRC32_POLYNOMIAL = 0xEDB88320L
    }
}

/** Image v1 is broadcast-only; retain the selected channel so receivers file it in the same conversation. */
internal fun imageTransferChannel(contactKey: String): Int {
    val key = ContactKey(contactKey)
    require(!key.isRetired) { "Cannot send images to a retired conversation" }
    require(key.address == NodeAddress.Broadcast) {
        "Image transfer currently supports broadcast channel conversations only"
    }
    val channel = key.channelOrNull
    require(channel != null && channel in 0..7) { "A valid broadcast channel is required" }
    return channel
}


/** Recovery traffic is broadcast-only too: a request must arrive on the transfer's original channel. */
internal fun isRecoveryRequestOnTransferChannel(
    requestContactKey: String,
    transferContactKey: String,
): Boolean =
    runCatching { imageTransferChannel(requestContactKey) == imageTransferChannel(transferContactKey) }
        .getOrDefault(false)

/** Rejects a queue operation if device selection replaced or revoked its captured radio session. */
internal fun isImageTransferQueueSessionCurrent(
    capturedSession: RadioSessionContext,
    activeSession: RadioSessionContext?,
    sessionActive: Boolean,
): Boolean = capturedSession == activeSession && sessionActive
