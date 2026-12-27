/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import kotlinx.coroutines.flow.Flow
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.database.entity.ImageTransferRecoveryRequestEntity

/**
 * Resolves the active per-device database for every transfer operation.
 *
 * Writes use [DatabaseProvider.withDb] so transport database merges cannot retire a database while transfer state is
 * being persisted. Reads use [DatabaseProvider.withReadDb], while long-lived observation re-latches on DB switches.
 */
class SwitchingImageTransferDao(private val dbManager: DatabaseProvider) : ImageTransferDao {
    override suspend fun insertTransfer(transfer: ImageTransferEntity) {
        dbManager.withDb { it.imageTransferDao().insertTransfer(transfer) }
    }

    override suspend fun insertOutgoingTransfer(
        transfer: ImageTransferEntity,
        fragments: List<ImageTransferFragmentEntity>,
    ): Boolean =
        dbManager.withDb { it.imageTransferDao().insertOutgoingTransfer(transfer, fragments) }
            ?: error("No active database is available for image transfer")

    override suspend fun updateTransfer(transfer: ImageTransferEntity) {
        dbManager.withDb { it.imageTransferDao().updateTransfer(transfer) }
    }

    override suspend fun countIncompleteIncomingTransfers(state: String): Int =
        dbManager.withReadDb { it.imageTransferDao().countIncompleteIncomingTransfers(state) }

    override suspend fun countIncompleteIncomingTransfersForSender(senderNode: Long, state: String): Int =
        dbManager.withReadDb { it.imageTransferDao().countIncompleteIncomingTransfersForSender(senderNode, state) }

    override suspend fun getTransfer(senderNode: Long, imageId: Long): ImageTransferEntity? =
        dbManager.withReadDb { it.imageTransferDao().getTransfer(senderNode, imageId) }

    override suspend fun getAllTransfersSnapshot(): List<ImageTransferEntity> =
        dbManager.withReadDb { it.imageTransferDao().getAllTransfersSnapshot() }

    override suspend fun insertTransferIgnore(transfer: ImageTransferEntity): Long =
        dbManager.withDb { it.imageTransferDao().insertTransferIgnore(transfer) } ?: -1L

    override suspend fun insertFragmentsIgnore(fragments: List<ImageTransferFragmentEntity>): List<Long> =
        dbManager.withDb { it.imageTransferDao().insertFragmentsIgnore(fragments) } ?: emptyList()

    override suspend fun getTransfersByState(state: String): List<ImageTransferEntity> =
        dbManager.withReadDb { it.imageTransferDao().getTransfersByState(state) }

    override suspend fun getOutgoingTransfersInProgress(state: String): List<ImageTransferEntity> =
        dbManager.withReadDb { it.imageTransferDao().getOutgoingTransfersInProgress(state) }

    override suspend fun getPendingOutgoingFragments(
        senderNode: Long,
        imageId: Long,
        status: String,
    ): List<ImageTransferFragmentEntity> =
        dbManager.withReadDb { it.imageTransferDao().getPendingOutgoingFragments(senderNode, imageId, status) }

    override suspend fun claimFragmentForDispatch(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        updatedAt: Long,
        pendingStatus: String,
        dispatchingStatus: String,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().claimFragmentForDispatch(
                senderNode, imageId, fragmentIndex, updatedAt, pendingStatus, dispatchingStatus,
            )
        } ?: 0

    override suspend fun recoverInterruptedDispatches(
        updatedAt: Long,
        dispatchingStatus: String,
        pendingStatus: String,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().recoverInterruptedDispatches(updatedAt, dispatchingStatus, pendingStatus)
        } ?: 0

    override suspend fun recordFragmentQueueReceipt(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        queueReceipt: String?,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().recordFragmentQueueReceipt(
                senderNode, imageId, fragmentIndex, queueReceipt, updatedAt,
            )
        } ?: 0

    override suspend fun setFragmentStatus(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        status: String,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().setFragmentStatus(senderNode, imageId, fragmentIndex, status, updatedAt)
        } ?: 0

    override suspend fun getExpiredTransfers(cutoff: Long): List<ImageTransferEntity> =
        dbManager.withReadDb { it.imageTransferDao().getExpiredTransfers(cutoff) }

    override fun observeExpiredTransfers(cutoff: Long): Flow<List<ImageTransferEntity>> =
        dbManager.observeCurrentDb("ImageTransferDao.observeExpiredTransfers") {
            it.imageTransferDao().observeExpiredTransfers(cutoff)
        }

    override suspend fun insertFragmentIgnore(fragment: ImageTransferFragmentEntity): Long =
        dbManager.withDb { it.imageTransferDao().insertFragmentIgnore(fragment) } ?: -1L

    override suspend fun updateFragment(fragment: ImageTransferFragmentEntity) {
        dbManager.withDb { it.imageTransferDao().updateFragment(fragment) }
    }

    override suspend fun getFragments(senderNode: Long, imageId: Long): List<ImageTransferFragmentEntity> =
        dbManager.withReadDb { it.imageTransferDao().getFragments(senderNode, imageId) }

    override suspend fun getFragment(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
    ): ImageTransferFragmentEntity? =
        dbManager.withReadDb { it.imageTransferDao().getFragment(senderNode, imageId, fragmentIndex) }

    override suspend fun getFragmentsByStatus(
        senderNode: Long,
        imageId: Long,
        status: String,
    ): List<ImageTransferFragmentEntity> =
        dbManager.withReadDb { it.imageTransferDao().getFragmentsByStatus(senderNode, imageId, status) }

    override suspend fun recordFragmentDispatch(
        senderNode: Long,
        imageId: Long,
        fragmentIndex: Int,
        status: String,
        dispatchedAt: Long?,
        queueReceipt: String?,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().recordFragmentDispatch(
                senderNode,
                imageId,
                fragmentIndex,
                status,
                dispatchedAt,
                queueReceipt,
                updatedAt,
            )
        } ?: 0

    override suspend fun recordInitialDispatch(senderNode: Long, imageId: Long, dispatchedAt: Long, updatedAt: Long): Int =
        dbManager.withDb {
            it.imageTransferDao().recordInitialDispatch(senderNode, imageId, dispatchedAt, updatedAt)
        } ?: 0

    override suspend fun claimRecoveryRound(
        senderNode: Long,
        imageId: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
        inProgressState: String,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().claimRecoveryRound(
                senderNode, imageId, round, requestedMask, updatedAt, inProgressState,
            )
        } ?: 0

    override suspend fun getRecoveryRequests(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
    ): List<ImageTransferRecoveryRequestEntity> =
        dbManager.withReadDb { it.imageTransferDao().getRecoveryRequests(senderNode, imageId, requesterNode) }

    override suspend fun getRecoveryRequest(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
    ): ImageTransferRecoveryRequestEntity? =
        dbManager.withReadDb { it.imageTransferDao().getRecoveryRequest(senderNode, imageId, requesterNode) }

    override suspend fun getAllRecoveryRequests(
        senderNode: Long,
        imageId: Long,
    ): List<ImageTransferRecoveryRequestEntity> =
        dbManager.withReadDb { it.imageTransferDao().getAllRecoveryRequests(senderNode, imageId) }


    override suspend fun insertRecoveryRequestIgnore(request: ImageTransferRecoveryRequestEntity): Long =
        dbManager.withDb { it.imageTransferDao().insertRecoveryRequestIgnore(request) } ?: -1L

    override suspend fun updateRecoveryRequest(request: ImageTransferRecoveryRequestEntity) {
        dbManager.withDb { it.imageTransferDao().updateRecoveryRequest(request) }
    }

    override suspend fun claimRecoveryFragments(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().claimRecoveryFragments(
                senderNode, imageId, requesterNode, round, requestedMask, updatedAt,
            )
        } ?: 0

    override suspend fun markRecoveryFragmentDispatched(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        fragmentBit: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().markRecoveryFragmentDispatched(
                senderNode, imageId, requesterNode, round, fragmentBit, updatedAt,
            )
        } ?: 0


    override suspend fun releaseRecoveryFragments(
        senderNode: Long,
        imageId: Long,
        requesterNode: Long,
        round: Int,
        releasedMask: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().releaseRecoveryFragments(
                senderNode, imageId, requesterNode, round, releasedMask, updatedAt,
            )
        } ?: 0

    override suspend fun claimIncomingRecoveryRound(
        expectedTransfer: ImageTransferEntity,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().claimIncomingRecoveryRound(expectedTransfer, round, requestedMask, updatedAt)
        } ?: 0

    override suspend fun releaseIncomingRecoveryRound(
        expectedTransfer: ImageTransferEntity,
        round: Int,
        requestedMask: Int,
        previousRound: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().releaseIncomingRecoveryRound(
                expectedTransfer, round, requestedMask, previousRound, updatedAt,
            )
        } ?: 0

    override suspend fun updateRecoveryState(
        senderNode: Long,
        imageId: Long,
        round: Int,
        requestedMask: Int,
        updatedAt: Long,
    ): Int =
        dbManager.withDb {
            it.imageTransferDao().updateRecoveryState(senderNode, imageId, round, requestedMask, updatedAt)
        } ?: 0

    override suspend fun deleteTransfer(senderNode: Long, imageId: Long): Int =
        dbManager.withDb { it.imageTransferDao().deleteTransfer(senderNode, imageId) } ?: 0

    override suspend fun deleteExpiredTransfers(cutoff: Long): Int =
        dbManager.withDb { it.imageTransferDao().deleteExpiredTransfers(cutoff) } ?: 0

    override suspend fun saveTransferWithFragment(
        transfer: ImageTransferEntity,
        fragment: ImageTransferFragmentEntity,
    ): Long =
        dbManager.withDb { it.imageTransferDao().saveTransferWithFragment(transfer, fragment) } ?: -1L

    override suspend fun insertCompletedImageIgnore(image: ImageMessageEntity): Long =
        dbManager.withDb { it.imageTransferDao().insertCompletedImageIgnore(image) } ?: -1L

    override suspend fun getCompletedImage(imageId: Int, fromNum: Int): ImageMessageEntity? =
        dbManager.withReadDb { it.imageTransferDao().getCompletedImage(imageId, fromNum) }

    override suspend fun markIncomingTransferConflict(
        senderNode: Long,
        imageId: Long,
        updatedAt: Long,
        inProgressState: String,
        conflictState: String,
    ): Int = dbManager.withDb {
        it.imageTransferDao().markIncomingTransferConflict(
            senderNode, imageId, updatedAt, inProgressState, conflictState,
        )
    } ?: 0

    /** Keep image publication and transfer completion inside one resolved database transaction. */
    override suspend fun completeIncomingTransfer(
        senderNode: Long,
        imageId: Long,
        expectedTransfer: ImageTransferEntity,
        expectedFragments: List<ImageTransferFragmentEntity>,
        image: ImageMessageEntity,
        updatedAt: Long,
    ): Boolean = dbManager.withDb {
        it.imageTransferDao().completeIncomingTransfer(
            senderNode, imageId, expectedTransfer, expectedFragments, image, updatedAt,
        )
    } ?: false

    override suspend fun markIncomingTransferComplete(
        senderNode: Long,
        imageId: Long,
        updatedAt: Long,
        inProgressState: String,
        completeState: String,
    ): Int = dbManager.withDb {
        it.imageTransferDao().markIncomingTransferComplete(
            senderNode, imageId, updatedAt, inProgressState, completeState,
        )
    } ?: 0

}
