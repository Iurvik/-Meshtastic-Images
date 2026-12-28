/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import kotlinx.coroutines.flow.Flow
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.database.entity.ImageTransferRecoveryRequestEntity

private const val MAX_INCOMPLETE_INCOMING_TRANSFERS = 32
private const val MAX_INCOMPLETE_INCOMING_TRANSFERS_PER_SENDER = 4
private const val MAX_RECOVERY_REQUESTERS_PER_TRANSFER = 16
private const val MAX_RECOVERY_FRAGMENTS_PER_REQUEST = 16
private const val MAX_RECOVERY_DISPATCHES_PER_TRANSFER = 48
const val INCOMING_TRANSFER_ADMISSION_REJECTED = -2L

enum class RecoveryFragmentClaimStatus {
    ACCEPTED,
    DUPLICATE,
    STALE_ROUND,
    FUTURE_ROUND,
    REJECTED,
}

data class RecoveryFragmentClaimResult(
    val status: RecoveryFragmentClaimStatus,
    val latestRound: Int?,
    val requestedMask: Int,
    val acceptedMask: Int,
)


@Dao
interface ImageTransferDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransfer(transfer: ImageTransferEntity)

    /** Inserts an outgoing transfer and every immutable fragment as one durable outbox transaction. */
    @Transaction
    suspend fun insertOutgoingTransfer(
        transfer: ImageTransferEntity,
        fragments: List<ImageTransferFragmentEntity>,
    ): Boolean {
        require(transfer.isOutgoing) { "Outgoing transfer required" }
        require(fragments.size == transfer.fragmentCount) { "Fragment count mismatch" }
        // Allocate the ID and insert the outbox rows in one transaction. A collision is a normal
        // allocation miss, not a failed enqueue; the caller can safely try another random ID.
        if (insertTransferIgnore(transfer) == -1L) return false
        val inserted = insertFragmentsIgnore(fragments)
        check(inserted.size == fragments.size && inserted.all { it != -1L }) {
            "Could not persist every outgoing image fragment"
        }
        return true
    }

    @Update
    suspend fun updateTransfer(transfer: ImageTransferEntity)

    @Query("SELECT COUNT(*) FROM image_transfer WHERE is_outgoing = 0 AND state = :state")
    suspend fun countIncompleteIncomingTransfers(state: String = ImageTransferEntity.STATE_IN_PROGRESS): Int

    @Query("SELECT COUNT(*) FROM image_transfer WHERE is_outgoing = 0 AND state = :state AND sender_node = :senderNode")
    suspend fun countIncompleteIncomingTransfersForSender(senderNode: Long, state: String = ImageTransferEntity.STATE_IN_PROGRESS): Int

    @Query("SELECT * FROM image_transfer WHERE sender_node = :senderNode AND image_id = :imageId LIMIT 1")
    suspend fun getTransfer(senderNode: Long, imageId: Long): ImageTransferEntity?

    @Query("SELECT * FROM image_transfer ORDER BY sender_node, image_id")
    suspend fun getAllTransfersSnapshot(): List<ImageTransferEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTransferIgnore(transfer: ImageTransferEntity): Long

    @Query(
        "SELECT * FROM image_transfer WHERE state = :state ORDER BY updated_at ASC",
    )
    suspend fun getTransfersByState(state: String): List<ImageTransferEntity>

    @Query(
        "SELECT * FROM image_transfer WHERE is_outgoing = 1 AND state = :state " +
            "ORDER BY created_at ASC, sender_node ASC, image_id ASC",
    )
    suspend fun getOutgoingTransfersInProgress(
        state: String = ImageTransferEntity.STATE_IN_PROGRESS,
    ): List<ImageTransferEntity>

    @Query(
        "SELECT * FROM image_transfer_fragment " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND status = :status " +
            "ORDER BY fragment_index ASC",
    )
    suspend fun getPendingOutgoingFragments(
        senderNode: Long,
        imageId: Long,
        status: String = ImageTransferFragmentEntity.STATUS_PENDING,
    ): List<ImageTransferFragmentEntity>

    /**
     * Durably reserves a pending outgoing fragment before handing it to the SDK.
     * A process crash after this transition is treated as an ambiguous dispatch and is
     * deliberately excluded from the normal pending-send loop.
     */
    @Query(
        "UPDATE image_transfer_fragment SET status = :dispatchingStatus, queue_receipt = NULL, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND fragment_index = :fragmentIndex " +
            "AND status = :pendingStatus",
    )
    suspend fun claimFragmentForDispatch(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        updatedAt: Long,
        pendingStatus: String = ImageTransferFragmentEntity.STATUS_PENDING,
        dispatchingStatus: String = ImageTransferFragmentEntity.STATUS_DISPATCHING,
    ): Int

    /**
     * Requeues reservations left by a previous radio session/process before that session ended.
     * Duplicate fragment delivery is idempotent at the receiver, so retrying an interrupted
     * reservation prevents an image from becoming permanently stranded before its first packet.
     */
    @Query(
        "UPDATE image_transfer_fragment SET status = :pendingStatus, queue_receipt = NULL, updated_at = :updatedAt " +
            "WHERE status = :dispatchingStatus",
    )
    suspend fun recoverInterruptedDispatches(
        updatedAt: Long,
        dispatchingStatus: String = ImageTransferFragmentEntity.STATUS_DISPATCHING,
        pendingStatus: String = ImageTransferFragmentEntity.STATUS_PENDING,
    ): Int

    @Query(
        "UPDATE image_transfer_fragment SET queue_receipt = :queueReceipt, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND fragment_index = :fragmentIndex",
    )
    suspend fun recordFragmentQueueReceipt(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        queueReceipt: String?,
        updatedAt: Long,
    ): Int

    @Query(
        "UPDATE image_transfer_fragment SET status = :status, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND fragment_index = :fragmentIndex",
    )
    suspend fun setFragmentStatus(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        status: String,
        updatedAt: Long,
    ): Int


    @Query("SELECT * FROM image_transfer WHERE updated_at < :cutoff")
    suspend fun getExpiredTransfers(cutoff: Long): List<ImageTransferEntity>

    @Query("SELECT * FROM image_transfer WHERE updated_at < :cutoff")
    fun observeExpiredTransfers(cutoff: Long): Flow<List<ImageTransferEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFragmentIgnore(fragment: ImageTransferFragmentEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFragmentsIgnore(fragments: List<ImageTransferFragmentEntity>): List<Long>

    @Update
    suspend fun updateFragment(fragment: ImageTransferFragmentEntity)

    @Query(
        "SELECT * FROM image_transfer_fragment " +
            "WHERE sender_node = :senderNode AND image_id = :imageId ORDER BY fragment_index ASC",
    )
    suspend fun getFragments(senderNode: Long, imageId: Long): List<ImageTransferFragmentEntity>

    @Query(
        "SELECT * FROM image_transfer_fragment " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND fragment_index = :fragmentIndex LIMIT 1",
    )
    suspend fun getFragment(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
    ): ImageTransferFragmentEntity?

    @Query(
        "SELECT * FROM image_transfer_fragment " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND status = :status " +
            "ORDER BY fragment_index ASC",
    )
    suspend fun getFragmentsByStatus(
        senderNode: Long,
        imageId: Long,
        status: String,
    ): List<ImageTransferFragmentEntity>

    @Query(
        "UPDATE image_transfer_fragment SET status = :status, dispatched_at = :dispatchedAt, " +
            "queue_receipt = :queueReceipt, attempt_count = attempt_count + 1, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND fragment_index = :fragmentIndex",
    )
    suspend fun recordFragmentDispatch(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        status: String,
        dispatchedAt: Long?,
        queueReceipt: String?,
        updatedAt: Long,
    ): Int

    @Query(
        "UPDATE image_transfer SET last_initial_dispatch_at = :dispatchedAt, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId",
    )
    suspend fun recordInitialDispatch(senderNode: Long, imageId: Long, dispatchedAt: Long, updatedAt: Long): Int

    /** Atomically claims a strictly newer recovery round for an active outgoing transfer. */
    @Query(
        "UPDATE image_transfer SET recovery_round = :round, requested_mask = :requestedMask, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND is_outgoing = 1 " +
            "AND state = :inProgressState AND recovery_round < :round",
    )
    suspend fun claimRecoveryRound(
        senderNode: Long,
        imageId: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
        inProgressState: String = ImageTransferEntity.STATE_IN_PROGRESS,
    ): Int

    /**
     * Claims requested fragments independently for each receiver. Recovery rounds are local to a receiver;
     * sharing a single round on image_transfer would let one peer suppress another peer's delayed request.
     */
    /**
     * Compatibility wrapper for existing recovery dispatch callers. The typed result is used
     * by the protocol response path so a zero mask is no longer ambiguous.
     */
    suspend fun claimRecoveryFragments(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int = claimRecoveryFragmentsWithResult(
        senderNode = senderNode,
        imageId = imageId,
        requesterNode = requesterNode,
        round = round,
        requestedMask = requestedMask,
        updatedAt = updatedAt,
    ).acceptedMask

    /**
     * Claims requested fragments independently for each receiver and preserves why a claim
     * was not accepted. Recovery rounds are local to a receiver.
     */
    @Transaction
    suspend fun claimRecoveryFragmentsWithResult(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): RecoveryFragmentClaimResult {
        fun result(
            status: RecoveryFragmentClaimStatus,
            latestRound: Int?,
            acceptedMask: Int = 0,
        ) = RecoveryFragmentClaimResult(status, latestRound, requestedMask, acceptedMask)

        val transfer = getTransfer(senderNode, imageId)
        if (transfer == null || !transfer.isOutgoing ||
            transfer.state != ImageTransferEntity.STATE_IN_PROGRESS
        ) {
            return result(RecoveryFragmentClaimStatus.REJECTED, null)
        }
        if (requestedMask <= 0 || requestedMask.countOneBits() > MAX_RECOVERY_FRAGMENTS_PER_REQUEST) {
            return result(RecoveryFragmentClaimStatus.REJECTED, null)
        }

        val previousRequests = getRecoveryRequests(senderNode, imageId, requesterNode)
        val allRequests = getAllRecoveryRequests(senderNode, imageId)
        val latestRound = previousRequests.maxOfOrNull { it.round }
        if (previousRequests.isEmpty() &&
            allRequests.map { it.requesterNode }.distinct().size >= MAX_RECOVERY_REQUESTERS_PER_TRANSFER
        ) {
            return result(RecoveryFragmentClaimStatus.REJECTED, latestRound)
        }

        if (latestRound != null && round < latestRound) {
            return result(RecoveryFragmentClaimStatus.STALE_ROUND, latestRound)
        }
        if ((latestRound == null && round > 1) ||
            (latestRound != null && round > latestRound + 1)
        ) {
            return result(RecoveryFragmentClaimStatus.FUTURE_ROUND, latestRound)
        }
        if (round !in 1..3) {
            return result(
                if (round < 1) RecoveryFragmentClaimStatus.STALE_ROUND
                else RecoveryFragmentClaimStatus.REJECTED,
                latestRound,
            )
        }

        val currentRound = previousRequests.firstOrNull { it.round == round }
        val allowedMask = (1 shl transfer.fragmentCount) - 1
        if ((requestedMask and allowedMask) != requestedMask) {
            return result(RecoveryFragmentClaimStatus.REJECTED, latestRound)
        }
        val availableMask = getFragments(senderNode, imageId).fold(0) { mask, fragment ->
            mask or (1 shl fragment.fragmentIndex)
        }
        val alreadyClaimedInRound = currentRound?.requestedMask ?: 0
        val newMask = requestedMask and alreadyClaimedInRound.inv() and availableMask
        if (newMask == 0) {
            val duplicateMask = requestedMask and alreadyClaimedInRound
            return result(
                if (duplicateMask == requestedMask) RecoveryFragmentClaimStatus.DUPLICATE
                else RecoveryFragmentClaimStatus.REJECTED,
                latestRound,
            )
        }

        val usedBudget = allRequests.sumOf { (it.requestedMask or it.dispatchedMask).countOneBits() }
        if (usedBudget + newMask.countOneBits() > MAX_RECOVERY_DISPATCHES_PER_TRANSFER) {
            return result(RecoveryFragmentClaimStatus.REJECTED, latestRound)
        }

        val next = if (currentRound == null) {
            ImageTransferRecoveryRequestEntity(
                senderNode = senderNode,
                imageId = imageId,
                requesterNode = requesterNode,
                round = round,
                requestedMask = newMask,
                dispatchedMask = 0,
                updatedAt = updatedAt,
            )
        } else {
            currentRound.copy(
                requestedMask = currentRound.requestedMask or newMask,
                updatedAt = maxOf(currentRound.updatedAt, updatedAt),
            )
        }
        if (currentRound == null) insertRecoveryRequestIgnore(next) else updateRecoveryRequest(next)
        return result(RecoveryFragmentClaimStatus.ACCEPTED, maxOf(latestRound ?: 0, round), newMask)
    }

    @Query(
        "SELECT * FROM image_transfer_recovery_request " +
            "WHERE sender_node = :senderNode AND image_id = :imageId ORDER BY requester_node ASC, round ASC",
    )
    suspend fun getAllRecoveryRequests(senderNode: Long, imageId: Long): List<ImageTransferRecoveryRequestEntity>

    @Query(
        "SELECT * FROM image_transfer_recovery_request " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND requester_node = :requesterNode " +
            "ORDER BY round ASC",
    )
    suspend fun getRecoveryRequests(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
    ): List<ImageTransferRecoveryRequestEntity>

    /** Returns the newest round that still owns at least one reserved fragment. */
    suspend fun getRecoveryRequest(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
    ): ImageTransferRecoveryRequestEntity? =
        getRecoveryRequests(senderNode, imageId, requesterNode).lastOrNull { it.requestedMask != 0 }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRecoveryRequestIgnore(request: ImageTransferRecoveryRequestEntity): Long

    @Update
    suspend fun updateRecoveryRequest(request: ImageTransferRecoveryRequestEntity)

    /** Moves a claimed fragment into the durable aggregate dispatch budget before observing its receipt. */
    @Query(
        "UPDATE image_transfer_recovery_request SET requested_mask = requested_mask & ~:fragmentBit, " +
            "dispatched_mask = dispatched_mask | :fragmentBit, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND requester_node = :requesterNode " +
            "AND round = :round AND (requested_mask & :fragmentBit) != 0",
    )
    suspend fun markRecoveryFragmentDispatched(
        senderNode: Long, imageId: Long, requesterNode: Long, round: Int, fragmentBit: Int, updatedAt: Long,
    ): Int

    /** Releases definitely-unsent or explicitly-rejected bits for the exact receiver and recovery round. */
    @Transaction
    suspend fun releaseRecoveryFragments(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        releasedMask: Int,
        updatedAt: Long,
    ): Int {
        val requests = getRecoveryRequests(senderNode, imageId, requesterNode)
        // Once a newer round exists, a delayed failure callback from an older round is stale.
        if (requests.maxOfOrNull { it.round } != round) return 0
        val previous = requests.firstOrNull { it.round == round } ?: return 0
        if ((previous.requestedMask or previous.dispatchedMask) and releasedMask == 0) return 0
        updateRecoveryRequest(
            previous.copy(
                requestedMask = previous.requestedMask and releasedMask.inv(),
                dispatchedMask = previous.dispatchedMask and releasedMask.inv(),
                updatedAt = maxOf(previous.updatedAt, updatedAt),
            ),
        )
        return 1
    }

    /** Atomically claims the next recovery round for an active incoming transfer. */
    /** Claims a recovery round only for the exact transfer snapshot observed by its worker. */
    @Transaction
    suspend fun claimIncomingRecoveryRound(
        expectedTransfer: ImageTransferEntity,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int {
        val current = getTransfer(expectedTransfer.senderNode, expectedTransfer.imageId) ?: return 0
        if (current.isOutgoing || current.state != ImageTransferEntity.STATE_IN_PROGRESS ||
            current.createdAt != expectedTransfer.createdAt ||
            current.contactKey != expectedTransfer.contactKey ||
            current.fragmentCount != expectedTransfer.fragmentCount ||
            current.encodedSize != expectedTransfer.encodedSize ||
            current.imageCrc32 != expectedTransfer.imageCrc32 ||
            current.lastFragmentAt != expectedTransfer.lastFragmentAt ||
            current.recoveryRound >= round
        ) return 0
        updateTransfer(current.copy(
            recoveryRound = round,
            requestedMask = requestedMask,
            updatedAt = maxOf(current.updatedAt, updatedAt),
        ))
        return 1
    }

    /**
     * Applies a response only to the exact incoming recovery request still recorded in Room.
     * Delayed responses cannot overwrite a newer round or a replacement transfer.
     */
    @Transaction
    suspend fun reconcileIncomingRecoveryResponse(
        senderNode: Long,
        imageId: Long,
        expectedImageCrc32: Long,
        expectedFragmentCount: Int,
        expectedRound: Int,
        expectedMask: Int,
        reconciledRound: Int,
        updatedAt: Long,
    ): Int {
        if (expectedRound !in 1..3 || expectedMask <= 0 || reconciledRound !in 0..3) return 0
        val current = getTransfer(senderNode, imageId) ?: return 0
        if (current.isOutgoing || current.state != ImageTransferEntity.STATE_IN_PROGRESS ||
            current.imageCrc32 != expectedImageCrc32 ||
            current.fragmentCount != expectedFragmentCount ||
            current.recoveryRound != expectedRound ||
            current.requestedMask != expectedMask
        ) return 0
        updateTransfer(
            current.copy(
                recoveryRound = reconciledRound,
                requestedMask = 0,
                updatedAt = maxOf(current.updatedAt, updatedAt),
            ),
        )
        return 1
    }

    /**
     * Releases an incoming recovery-round reservation only when it still matches the failed send.
     * This compare-and-set prevents a stale failure from rolling back a newer round or mask.
     */
    /** Rolls back a reservation only while both its transfer identity and reservation still match. */
    @Transaction
    suspend fun releaseIncomingRecoveryRound(
        expectedTransfer: ImageTransferEntity,
        round: Int,
        requestedMask: Int,
        previousRound: Int,
        updatedAt: Long,
    ): Int {
        val current = getTransfer(expectedTransfer.senderNode, expectedTransfer.imageId) ?: return 0
        if (current.isOutgoing || current.state != ImageTransferEntity.STATE_IN_PROGRESS ||
            current.createdAt != expectedTransfer.createdAt ||
            current.contactKey != expectedTransfer.contactKey ||
            current.fragmentCount != expectedTransfer.fragmentCount ||
            current.encodedSize != expectedTransfer.encodedSize ||
            current.imageCrc32 != expectedTransfer.imageCrc32 ||
            current.recoveryRound != round || current.requestedMask != requestedMask
        ) return 0
        updateTransfer(current.copy(
            recoveryRound = previousRound,
            requestedMask = 0,
            updatedAt = maxOf(current.updatedAt, updatedAt),
        ))
        return 1
    }

    /** Unconditional state setter retained for deterministic DAO setup and migration tests. */
    @Query(
        "UPDATE image_transfer SET recovery_round = :round, requested_mask = :requestedMask, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId",
    )
    suspend fun updateRecoveryState(
        senderNode: Long,
        imageId: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM image_transfer WHERE sender_node = :senderNode AND image_id = :imageId")
    suspend fun deleteTransfer(senderNode: Long, imageId: Long): Int

    @Query("DELETE FROM image_transfer WHERE is_outgoing = 0 AND updated_at < :cutoff")
    suspend fun deleteExpiredTransfers(cutoff: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCompletedImageIgnore(image: ImageMessageEntity): Long

    @Query("SELECT * FROM image_message WHERE image_id = :imageId AND from_num = :fromNum LIMIT 1")
    suspend fun getCompletedImage(imageId: Int, fromNum: Int): ImageMessageEntity?

    @Query(
        "UPDATE image_transfer SET state = :completeState, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId AND is_outgoing = 0 AND state = :inProgressState",
    )
    suspend fun markIncomingTransferComplete(
        senderNode: Long,
        imageId: Long,
        updatedAt: Long,
        inProgressState: String = ImageTransferEntity.STATE_IN_PROGRESS,
        completeState: String = ImageTransferEntity.STATE_COMPLETE,
    ): Int

    /** Marks an active incoming transfer conflicted without overwriting a terminal state. */
    @Query(
        "UPDATE image_transfer SET state = :conflictState, updated_at = :updatedAt " +
            "WHERE sender_node = :senderNode AND image_id = :imageId " +
            "AND is_outgoing = 0 AND state = :inProgressState",
    )
    suspend fun markIncomingTransferConflict(
        senderNode: Long,
        imageId: Long,
        updatedAt: Long,
        inProgressState: String = ImageTransferEntity.STATE_IN_PROGRESS,
        conflictState: String = ImageTransferEntity.STATE_CONFLICT,
    ): Int

    /**
     * Marks a transfer conflicted only if the row and fragments still match the snapshot that failed assembly.
     * A cleanup/re-admission race may reuse the same sender/image key; stale assembly work must not poison it.
     */
    @Transaction
    suspend fun markIncomingTransferConflictIfUnchanged(
        expectedTransfer: ImageTransferEntity,
        expectedFragments: List<ImageTransferFragmentEntity>,
        updatedAt: Long,
    ): Int {
        val current = getTransfer(expectedTransfer.senderNode, expectedTransfer.imageId) ?: return 0
        if (current != expectedTransfer || current.isOutgoing ||
            current.state != ImageTransferEntity.STATE_IN_PROGRESS
        ) return 0

        val stored = getFragments(expectedTransfer.senderNode, expectedTransfer.imageId)
        if (stored.size != expectedFragments.size) return 0
        if (stored.indices.any { index ->
                val left = stored[index]
                val right = expectedFragments[index]
                left.fragmentIndex != right.fragmentIndex || !left.fragmentData.contentEquals(right.fragmentData)
            }
        ) return 0

        return markIncomingTransferConflict(expectedTransfer.senderNode, expectedTransfer.imageId, updatedAt)
    }

    /** Atomically publishes the rendered image and makes the transfer terminal. */
    @Transaction
    suspend fun completeIncomingTransfer(
        senderNode: Long,
        imageId: Long,
        expectedTransfer: ImageTransferEntity,
        expectedFragments: List<ImageTransferFragmentEntity>,
        image: ImageMessageEntity,
        updatedAt: Long,
    ): Boolean {
        val current = getTransfer(senderNode, imageId) ?: return false
        // A sender/image key can be reused after cleanup. Match immutable transfer identity
        // before accepting an assembly snapshot, even when the replacement has identical bytes.
        if (current.isOutgoing != expectedTransfer.isOutgoing ||
            current.contactKey != expectedTransfer.contactKey ||
            current.createdAt != expectedTransfer.createdAt ||
            current.fragmentCount != expectedTransfer.fragmentCount ||
            current.encodedSize != expectedTransfer.encodedSize ||
            current.imageCrc32 != expectedTransfer.imageCrc32
        ) return false
        if (current.state == ImageTransferEntity.STATE_COMPLETE) return getCompletedImage(image.imageId, image.fromNum) != null
        if (current.state != ImageTransferEntity.STATE_IN_PROGRESS) return false

        val stored = getFragments(senderNode, imageId)
        if (stored.size != current.fragmentCount || expectedFragments.size != stored.size) return false
        if (stored.indices.any { index ->
                val left = stored[index]
                val right = expectedFragments[index]
                left.fragmentIndex != right.fragmentIndex || !left.fragmentData.contentEquals(right.fragmentData)
            }
        ) return false

        val existingImage = getCompletedImage(image.imageId, image.fromNum)
        if (existingImage != null) {
            require(existingImage.imageData.contentEquals(image.imageData) &&
                existingImage.width == image.width && existingImage.height == image.height
            ) { "A different image already exists for this sender and image ID" }
        } else {
            insertCompletedImageIgnore(image)
        }
        return markIncomingTransferComplete(senderNode, imageId, updatedAt) == 1
    }

    @Transaction
    suspend fun saveTransferWithFragment(
        transfer: ImageTransferEntity,
        fragment: ImageTransferFragmentEntity,
    ): Long {
        val existing = getTransfer(transfer.senderNode, transfer.imageId)

        // Terminal transfers are immutable: ignore every late packet before validating its metadata,
        // so a stale/conflicting packet cannot turn a completed transfer into CONFLICT.
        if (existing != null && existing.state != ImageTransferEntity.STATE_IN_PROGRESS) return 0L

        if (existing != null) {
            require(
                existing.fragmentCount == transfer.fragmentCount &&
                    existing.encodedSize == transfer.encodedSize &&
                    existing.imageCrc32 == transfer.imageCrc32 &&
                    existing.isOutgoing == transfer.isOutgoing,
            ) { "Conflicting image transfer metadata" }
        }

        // A retransmitted identical fragment is not new progress. In particular, it must not refresh
        // lastFragmentAt, otherwise repeated duplicates could indefinitely postpone recovery.
        val previous = getFragment(fragment.senderNode, fragment.imageId, fragment.fragmentIndex)
        if (previous != null) {
            require(previous.fragmentData.contentEquals(fragment.fragmentData)) {
                "Conflicting duplicate image fragment"
            }
            return 0L
        }

        if (existing == null) {
            // Atomic admission; existing transfers remain writable at capacity.
            if (!transfer.isOutgoing &&
                (countIncompleteIncomingTransfers() >= MAX_INCOMPLETE_INCOMING_TRANSFERS ||
                    countIncompleteIncomingTransfersForSender(transfer.senderNode) >= MAX_INCOMPLETE_INCOMING_TRANSFERS_PER_SENDER)
            ) return INCOMING_TRANSFER_ADMISSION_REJECTED
            insertTransfer(transfer)
        } else {
            updateTransfer(
                transfer.copy(
                    contactKey = existing.contactKey,
                    createdAt = existing.createdAt,
                    lastFragmentAt = maxOf(existing.lastFragmentAt, transfer.lastFragmentAt),
                    lastInitialDispatchAt = existing.lastInitialDispatchAt,
                    recoveryRound = existing.recoveryRound,
                    requestedMask = existing.requestedMask,
                    state = existing.state,
                    updatedAt = maxOf(existing.updatedAt, transfer.updatedAt),
                ),
            )
        }
        return insertFragmentIgnore(fragment)
    }
}
