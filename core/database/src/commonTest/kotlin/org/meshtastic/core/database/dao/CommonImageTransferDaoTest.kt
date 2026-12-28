/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

abstract class CommonImageTransferDaoTest {
    private var database: org.meshtastic.core.database.MeshtasticDatabase? = null

    @AfterTest
    fun closeDb() {
        database?.close()
        database = null
    }

    @Test
    fun dispatchReservationIsDurableAndStillAvailableToPeerRecovery() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = 789L,
            isOutgoing = true,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_PENDING,
            updatedAt = 100L,
        )
        dao.insertOutgoingTransfer(transfer, listOf(fragment))

        assertEquals(1, dao.getPendingOutgoingFragments(123L, 456L).size)
        assertEquals(1, dao.claimFragmentForDispatch(123L, 456L, 0, updatedAt = 200L))
        assertEquals(
            ImageTransferFragmentEntity.STATUS_DISPATCHING,
            dao.getFragment(123L, 456L, 0)?.status,
        )
        assertEquals(0, dao.getPendingOutgoingFragments(123L, 456L).size)
        assertEquals(0, dao.claimFragmentForDispatch(123L, 456L, 0, updatedAt = 300L))

        // A receiver that observed an incomplete transfer can still explicitly request this fragment.
        assertEquals(
            1,
            dao.claimRecoveryFragments(
                senderNode = 123L,
                imageId = 456L,
                requesterNode = 789L,
                round = 1,
                requestedMask = 0b1,
                updatedAt = 400L,
            ),
        )
        assertEquals(0b1, dao.getRecoveryRequest(123L, 456L, 789L)?.requestedMask)
    }

    @Test
    fun incomingAdmissionQuotaRejectsNewTransfersButKeepsExistingTransfersWritable() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        fun transfer(sender: Long, imageId: Long) = ImageTransferEntity(senderNode = sender, imageId = imageId, fragmentCount = 2, encodedSize = 6, imageCrc32 = imageId, isOutgoing = false, contactKey = "node", createdAt = 100L, updatedAt = 100L, lastFragmentAt = 100L)
        fun fragment(sender: Long, imageId: Long, index: Int) = ImageTransferFragmentEntity(senderNode = sender, imageId = imageId, fragmentIndex = index, fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_RECEIVED, updatedAt = 100L)
        repeat(4) { index -> assertTrue(dao.saveTransferWithFragment(transfer(123L, index.toLong()), fragment(123L, index.toLong(), 0)) > 0L) }
        assertEquals(-2L, dao.saveTransferWithFragment(transfer(123L, 99L), fragment(123L, 99L, 0)))
        assertEquals(null, dao.getTransfer(123L, 99L))
        assertTrue(dao.saveTransferWithFragment(transfer(123L, 0L), fragment(123L, 0L, 1)) > 0L)
        assertEquals(listOf(0, 1), dao.getFragments(123L, 0L).map { it.fragmentIndex })
        assertTrue(dao.saveTransferWithFragment(transfer(456L, 99L), fragment(456L, 99L, 0)) > 0L)
    }

    @Test
    fun incomingAdmissionQuotaCapsTotalIncompleteTransfers() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        repeat(32) { index -> dao.insertTransfer(ImageTransferEntity(senderNode = 1000L + index, imageId = index.toLong(), fragmentCount = 1, encodedSize = 1, imageCrc32 = index.toLong(), isOutgoing = false, contactKey = "node", createdAt = 100L, updatedAt = 100L, lastFragmentAt = 100L)) }
        val transfer = ImageTransferEntity(senderNode = 9999L, imageId = 1L, fragmentCount = 1, encodedSize = 1, imageCrc32 = 1L, isOutgoing = false, contactKey = "node", createdAt = 100L, updatedAt = 100L, lastFragmentAt = 100L)
        val fragment = ImageTransferFragmentEntity(senderNode = 9999L, imageId = 1L, fragmentIndex = 0, fragmentData = byteArrayOf(1), status = ImageTransferFragmentEntity.STATUS_RECEIVED, updatedAt = 100L)
        assertEquals(-2L, dao.saveTransferWithFragment(transfer, fragment))
        assertEquals(32, dao.countIncompleteIncomingTransfers())
        assertEquals(null, dao.getTransfer(9999L, 1L))
    }

    @Test
    fun incomingRecoveryClaimFailsWhenANewerFragmentArrivedAfterTheQuietPeriod() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 3,
            encodedSize = 9,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 200L,
        )
        dao.insertTransfer(transfer)

        // The worker observed timestamp 200, but a new fragment was persisted before its claim.
        dao.updateTransfer(transfer.copy(updatedAt = 300L, lastFragmentAt = 300L))

        assertEquals(
            0,
            dao.claimIncomingRecoveryRound(
                expectedTransfer = transfer,
                round = 1,
                requestedMask = 0b110,
                updatedAt = 400L,
            ),
        )
        assertEquals(0, requireNotNull(dao.getTransfer(123L, 456L)).recoveryRound)
        assertEquals(
            1,
            dao.claimIncomingRecoveryRound(
                expectedTransfer = transfer.copy(updatedAt = 300L, lastFragmentAt = 300L),
                round = 1,
                requestedMask = 0b110,
                updatedAt = 400L,
            ),
        )
        assertEquals(1, requireNotNull(dao.getTransfer(123L, 456L)).recoveryRound)
    }

    @Test
    fun partialIncomingTransferRemainsRecoverableAfterReconnect() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 4,
            encodedSize = 12,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 200L,
            recoveryRound = 2,
        )

        // Two fragments were committed before the receive handler timed out.
        listOf(0, 2).forEach { index ->
            dao.saveTransferWithFragment(
                transfer.copy(updatedAt = 200L + index, lastFragmentAt = 200L + index),
                ImageTransferFragmentEntity(
                    senderNode = 123L,
                    imageId = 456L,
                    fragmentIndex = index,
                    fragmentData = byteArrayOf(index.toByte(), 1, 2),
                    status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                    updatedAt = 200L + index,
                ),
            )
        }

        // A new radio session re-reads Room rather than relying on the old handler's memory.
        val resumed = dao.getTransfersByState(ImageTransferEntity.STATE_IN_PROGRESS)
            .single { !it.isOutgoing && it.senderNode == 123L && it.imageId == 456L }
        val durableIndices = dao.getFragments(resumed.senderNode, resumed.imageId).map { it.fragmentIndex }

        assertEquals(listOf(0, 2), durableIndices)
        val receivedMask = durableIndices.fold(0) { mask, index -> mask or (1 shl index) }
        val missingMask = ((1 shl resumed.fragmentCount) - 1) and receivedMask.inv()
        assertEquals(0b1010, missingMask)
        assertEquals(2, resumed.recoveryRound, "the transfer remains eligible for bounded recovery")
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, resumed.state)
    }

    @Test
    fun deletingExpiredTransfersUsesStrictCutoffAndCascadesFragments() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        fun transfer(imageId: Long, updatedAt: Long) = ImageTransferEntity(
            senderNode = 123L,
            imageId = imageId,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = imageId,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = updatedAt,
            updatedAt = updatedAt,
            lastFragmentAt = updatedAt,
        )
        fun fragment(imageId: Long, updatedAt: Long) = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = imageId,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = updatedAt,
        )

        dao.insertTransfer(transfer(imageId = 1L, updatedAt = 99L))
        dao.insertTransfer(transfer(imageId = 2L, updatedAt = 100L))
        dao.insertTransfer(transfer(imageId = 3L, updatedAt = 101L))
        val oldOutgoing = transfer(imageId = 4L, updatedAt = 99L).copy(isOutgoing = true)
        dao.insertTransfer(oldOutgoing)
        dao.insertFragmentIgnore(fragment(imageId = 1L, updatedAt = 99L))
        dao.insertFragmentIgnore(fragment(imageId = 3L, updatedAt = 101L))
        dao.insertFragmentIgnore(fragment(imageId = 4L, updatedAt = 99L))

        assertEquals(1, dao.deleteExpiredTransfers(cutoff = 100L))
        assertEquals(null, dao.getTransfer(123L, 1L))
        assertEquals(0, dao.getFragments(123L, 1L).size)
        assertEquals(100L, dao.getTransfer(123L, 2L)?.updatedAt)
        assertEquals(101L, dao.getTransfer(123L, 3L)?.updatedAt)
        assertEquals(1, dao.getFragments(123L, 3L).size)
        assertEquals(oldOutgoing, dao.getTransfer(123L, 4L))
        assertEquals(1, dao.getFragments(123L, 4L).size)
    }

    @Test
    fun interruptedDispatchReservationsAreRequeuedWithoutTouchingDispatchedFragments() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 2, encodedSize = 6,
            imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
            createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
        )
        val fragments = (0..1).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte(), 2, 3),
                status = ImageTransferFragmentEntity.STATUS_PENDING,
                updatedAt = 10L,
            )
        }
        dao.insertOutgoingTransfer(transfer, fragments)
        assertEquals(1, dao.claimFragmentForDispatch(123L, 456L, 0, 20L))
        dao.recordFragmentDispatch(
            123L, 456L, 1, ImageTransferFragmentEntity.STATUS_DISPATCHED, 21L, "CONFIRMED", 21L,
        )

        assertEquals(1, dao.recoverInterruptedDispatches(updatedAt = 30L))
        assertEquals(ImageTransferFragmentEntity.STATUS_PENDING, dao.getFragment(123L, 456L, 0)?.status)
        assertEquals(null, dao.getFragment(123L, 456L, 0)?.queueReceipt)
        assertEquals(ImageTransferFragmentEntity.STATUS_DISPATCHED, dao.getFragment(123L, 456L, 1)?.status)
        assertEquals("CONFIRMED", dao.getFragment(123L, 456L, 1)?.queueReceipt)
        assertEquals(30L, dao.getFragment(123L, 456L, 0)?.updatedAt)
        assertEquals(0, dao.recoverInterruptedDispatches(updatedAt = 40L))
    }

    @Test
    fun savingAnotherFragmentPreservesPersistedRecoveryAndDispatchState() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val original = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 3,
            encodedSize = 9,
            imageCrc32 = 789L,
            isOutgoing = true,
            contactKey = "0!123",
            createdAt = 10L,
            updatedAt = 20L,
            lastFragmentAt = 20L,
        )
        val firstFragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_PENDING,
            updatedAt = 20L,
        )
        dao.saveTransferWithFragment(original, firstFragment)
        dao.recordInitialDispatch(123L, 456L, dispatchedAt = 30L, updatedAt = 30L)
        dao.updateRecoveryState(123L, 456L, round = 2, requestedMask = 0b101, updatedAt = 40L)

        // Simulate a second fragment arriving with a stale transfer snapshot.
        val staleTransfer = original.copy(contactKey = "0!999", updatedAt = 25L, lastFragmentAt = 25L)
        val secondFragment = firstFragment.copy(
            fragmentIndex = 1,
            fragmentData = byteArrayOf(4, 5, 6),
            updatedAt = 25L,
        )
        dao.saveTransferWithFragment(staleTransfer, secondFragment)

        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals("0!123", saved.contactKey)
        assertEquals(10L, saved.createdAt)
        assertEquals(30L, saved.lastInitialDispatchAt)
        assertEquals(2, saved.recoveryRound)
        assertEquals(0b101, saved.requestedMask)
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, saved.state)
        assertEquals(40L, saved.updatedAt)
        assertEquals(25L, saved.lastFragmentAt)
        assertEquals(2, dao.getFragments(123L, 456L).size)
    }

    @Test
    fun identicalDuplicateDoesNotRefreshLastFragmentTimestamp() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )
        dao.saveTransferWithFragment(transfer, fragment)

        val duplicateTransfer = transfer.copy(updatedAt = 900L, lastFragmentAt = 900L)
        val duplicateFragment = fragment.copy(updatedAt = 900L)
        assertEquals(0L, dao.saveTransferWithFragment(duplicateTransfer, duplicateFragment))

        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(100L, saved.lastFragmentAt)
        assertEquals(100L, saved.updatedAt)
        assertEquals(1, dao.getFragments(123L, 456L).size)
    }

    @Test
    fun conflictingDuplicateDoesNotReplaceOriginalFragment() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )
        dao.saveTransferWithFragment(transfer, fragment)

        assertFailsWith<IllegalArgumentException> {
            dao.saveTransferWithFragment(
                transfer.copy(updatedAt = 200L, lastFragmentAt = 200L),
                fragment.copy(fragmentData = byteArrayOf(7, 8, 9), updatedAt = 200L),
            )
        }
        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(100L, saved.lastFragmentAt)
        assertEquals(byteArrayOf(1, 2, 3).toList(), dao.getFragment(123L, 456L, 0)?.fragmentData?.toList())
    }
    @Test
    fun conflictTransitionCannotOverwriteTerminalTransfer() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val completed = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 100L,
            state = ImageTransferEntity.STATE_COMPLETE,
        )
        dao.insertTransfer(completed)

        assertEquals(0, dao.markIncomingTransferConflict(123L, 456L, 300L))
        assertEquals(ImageTransferEntity.STATE_COMPLETE, dao.getTransfer(123L, 456L)?.state)
        assertEquals(200L, dao.getTransfer(123L, 456L)?.updatedAt)

        val active = completed.copy(imageId = 457L, state = ImageTransferEntity.STATE_IN_PROGRESS)
        dao.insertTransfer(active)
        assertEquals(1, dao.markIncomingTransferConflict(123L, 457L, 400L))
        assertEquals(ImageTransferEntity.STATE_CONFLICT, dao.getTransfer(123L, 457L)?.state)
    }

    @Test
    fun terminalTransferDoesNotAcceptLateFragments() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 100L,
            state = ImageTransferEntity.STATE_COMPLETE,
        )
        val first = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )
        dao.insertTransfer(transfer)
        dao.insertFragmentIgnore(first)

        val late = first.copy(fragmentIndex = 1, fragmentData = byteArrayOf(4, 5, 6), updatedAt = 300L)
        assertEquals(0L, dao.saveTransferWithFragment(transfer.copy(updatedAt = 300L), late))
        // Conflicting metadata on a late packet must not mutate an already terminal transfer.
        assertEquals(
            0L,
            dao.saveTransferWithFragment(
                transfer.copy(imageCrc32 = 999L, updatedAt = 400L),
                late.copy(updatedAt = 400L),
            ),
        )
        assertEquals(1, dao.getFragments(123L, 456L).size)
        assertEquals(ImageTransferEntity.STATE_COMPLETE, dao.getTransfer(123L, 456L)?.state)
        assertEquals(200L, dao.getTransfer(123L, 456L)?.updatedAt)
    }


    @Test
    fun outgoingQueueQueriesReturnOnlyPendingFragmentsInOrder() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val outgoing = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = true,
            contactKey = "0!123",
            createdAt = 10L,
            updatedAt = 10L,
            lastFragmentAt = 10L,
        )
        val incoming = outgoing.copy(imageId = 457L, isOutgoing = false)
        val completed = outgoing.copy(imageId = 458L, state = ImageTransferEntity.STATE_COMPLETE)
        dao.insertTransfer(outgoing)
        dao.insertTransfer(incoming)
        dao.insertTransfer(completed)
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 1,
                fragmentData = byteArrayOf(4), status = ImageTransferFragmentEntity.STATUS_PENDING, updatedAt = 10L,
            ),
        )
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 0,
                fragmentData = byteArrayOf(3), status = ImageTransferFragmentEntity.STATUS_PENDING, updatedAt = 10L,
            ),
        )
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 2,
                fragmentData = byteArrayOf(2), status = ImageTransferFragmentEntity.STATUS_DISPATCHED, updatedAt = 10L,
            ),
        )

        assertEquals(listOf(456L), dao.getOutgoingTransfersInProgress().map { it.imageId })
        assertEquals(
            listOf(0, 1),
            dao.getPendingOutgoingFragments(123L, 456L).map { it.fragmentIndex },
        )
    }

    @Test
    fun queueReceiptAndStatusUpdatesDoNotIncrementDispatchAttempts() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 1, encodedSize = 1,
            imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
            createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L, imageId = 456L, fragmentIndex = 0,
            fragmentData = byteArrayOf(1), status = ImageTransferFragmentEntity.STATUS_PENDING, updatedAt = 10L,
        )
        dao.insertTransfer(transfer)
        dao.insertFragmentIgnore(fragment)

        dao.recordFragmentDispatch(
            senderNode = 123L, imageId = 456L, fragmentIndex = 0,
            status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
            dispatchedAt = 20L, queueReceipt = null, updatedAt = 20L,
        )
        dao.recordFragmentQueueReceipt(123L, 456L, 0, "CONFIRMED", 21L)
        dao.setFragmentStatus(123L, 456L, 0, ImageTransferFragmentEntity.STATUS_DISPATCHED, 22L)

        val saved = requireNotNull(dao.getFragment(123L, 456L, 0))
        assertEquals(1, saved.attemptCount)
        assertEquals("CONFIRMED", saved.queueReceipt)
        assertEquals(ImageTransferFragmentEntity.STATUS_DISPATCHED, saved.status)
        assertEquals(22L, saved.updatedAt)
    }


    @Test
    fun typedRecoveryClaimReportsAcceptedDuplicateAndCurrentRound() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 3, encodedSize = 9,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentsIgnore((0 until 3).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        })

        val accepted = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 0b010, 20L)
        assertEquals(RecoveryFragmentClaimStatus.ACCEPTED, accepted.status)
        assertEquals(1, accepted.latestRound)
        assertEquals(0b010, accepted.requestedMask)
        assertEquals(0b010, accepted.acceptedMask)

        val duplicate = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 0b010, 21L)
        assertEquals(RecoveryFragmentClaimStatus.DUPLICATE, duplicate.status)
        assertEquals(1, duplicate.latestRound)
        assertEquals(0, duplicate.acceptedMask)
    }

    @Test
    fun typedRecoveryClaimReportsStaleAndFutureRoundsWithoutChangingReservations() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 4, encodedSize = 12,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentsIgnore((0 until 4).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        })
        assertEquals(
            RecoveryFragmentClaimStatus.ACCEPTED,
            dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 0b0001, 20L).status,
        )
        assertEquals(
            RecoveryFragmentClaimStatus.ACCEPTED,
            dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 2, 0b0010, 21L).status,
        )

        val stale = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 0b0100, 22L)
        assertEquals(RecoveryFragmentClaimStatus.STALE_ROUND, stale.status)
        assertEquals(2, stale.latestRound)
        val future = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 4, 0b0100, 23L)
        assertEquals(RecoveryFragmentClaimStatus.FUTURE_ROUND, future.status)
        assertEquals(2, future.latestRound)
        assertEquals(listOf(1, 2), dao.getRecoveryRequests(123L, 456L, 900L).map { it.round })
    }

    @Test
    fun typedRecoveryClaimRejectsUnavailableFragmentsAndInvalidTransferRequests() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val missing = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 1, 20L)
        assertEquals(RecoveryFragmentClaimStatus.REJECTED, missing.status)
        assertEquals(null, missing.latestRound)

        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 2, encodedSize = 6,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        val unavailable = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 1, 21L)
        assertEquals(RecoveryFragmentClaimStatus.REJECTED, unavailable.status)
        assertEquals(0, unavailable.acceptedMask)
        val invalidMask = dao.claimRecoveryFragmentsWithResult(123L, 456L, 900L, 1, 0b100, 22L)
        assertEquals(RecoveryFragmentClaimStatus.REJECTED, invalidMask.status)
    }

    @Test
    fun sameRecoveryRoundUnionsOnlyNewFragmentRequests() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 4, encodedSize = 12,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentsIgnore((0 until 4).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        })

        assertEquals(0b0010, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b0010, 20L))
        assertEquals(0b1000, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b1010, 21L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b0010, 22L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 900L, 0, 0b0001, 23L))
        assertEquals(0b0100, dao.claimRecoveryFragments(123L, 456L, 900L, 2, 0b0100, 24L))

        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(2, dao.getRecoveryRequest(123L, 456L, 900L)?.round)
        assertEquals(0b0100, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
    }

    @Test
    fun dispatchedFragmentCanBeRequestedAgainInANewerRecoveryRound() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 2, encodedSize = 6,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 1,
                fragmentData = byteArrayOf(1, 2, 3), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            ),
        )

        // Round one was dispatched but its packet may have been lost after leaving this node.
        assertEquals(0b10, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b10, 20L))
        // The same fragment is eligible again in round two, but not twice within round two.
        assertEquals(0b10, dao.claimRecoveryFragments(123L, 456L, 900L, 2, 0b10, 21L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 900L, 2, 0b10, 22L))

        val requests = dao.getRecoveryRequests(123L, 456L, 900L)
        assertEquals(listOf(1, 2), requests.map { it.round })
        assertEquals(listOf(0b10, 0b10), requests.map { it.requestedMask })
        assertEquals(2, dao.getRecoveryRequest(123L, 456L, 900L)?.round)
        // Cleanup from the previous round remains stale and cannot clear the new reservation.
        assertEquals(0, dao.releaseRecoveryFragments(123L, 456L, 900L, 1, 0b10, 23L))
        assertEquals(0b10, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
    }

    @Test
    fun recoveryRoundsAreIndependentForDifferentRequestingPeers() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 4, encodedSize = 12,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentsIgnore((0 until 4).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        })

        // A forged first request cannot start at round three or skip round two.
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 700L, 3, 0b0100, 19L))
        assertEquals(0b0001, dao.claimRecoveryFragments(123L, 456L, 700L, 1, 0b0001, 20L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 700L, 3, 0b0100, 21L))
        assertEquals(0b0010, dao.claimRecoveryFragments(123L, 456L, 700L, 2, 0b0010, 22L))
        assertEquals(0b0100, dao.claimRecoveryFragments(123L, 456L, 700L, 3, 0b0100, 23L))

        // Peer B's first recovery round remains independent of Peer A's progress.
        assertEquals(0b0010, dao.claimRecoveryFragments(123L, 456L, 800L, 1, 0b0010, 24L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 800L, 1, 0b0010, 25L))
        // Peer B may advance only one round at a time.
        assertEquals(0b0011, dao.claimRecoveryFragments(123L, 456L, 800L, 2, 0b0011, 26L))
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 800L, 4, 0b0011, 27L))

        // Rolling back peer B's unsent suffix must not clear peer A's reservation.
        assertEquals(1, dao.releaseRecoveryFragments(123L, 456L, 800L, 2, 0b0001, 24L))
        assertEquals(0b0100, dao.getRecoveryRequest(123L, 456L, 700L)?.requestedMask)
        assertEquals(0b0010, dao.getRecoveryRequest(123L, 456L, 800L)?.requestedMask)
    }

    @Test
    fun concurrentRequestsInSameRecoveryRoundDoNotLoseNewBits() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 4, encodedSize = 12,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentsIgnore((0 until 4).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        })

        val claimedMasks = listOf(0b0001, 0b0010, 0b0100, 0b1000).mapIndexed { index, mask ->
            async { dao.claimRecoveryFragments(123L, 456L, 900L, 1, mask, 20L + index) }
        }.awaitAll()

        assertEquals(0b1111, claimedMasks.reduce { left, right -> left or right })
        assertEquals(4, claimedMasks.sumOf { it.countOneBits() })
        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(1, dao.getRecoveryRequest(123L, 456L, 900L)?.round)
        assertEquals(0b1111, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
    }

    @Test
    fun missingRecoveryFragmentIsNotConsumedAndCanBeClaimedLater() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 2, encodedSize = 6,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 0,
                fragmentData = byteArrayOf(1, 2, 3), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            ),
        )

        assertEquals(0b01, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b11, 20L))
        assertEquals(0b01, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
        dao.insertFragmentIgnore(
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = 1,
                fragmentData = byteArrayOf(4, 5, 6), status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 21L,
            ),
        )

        assertEquals(0b10, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b11, 22L))
        assertEquals(0b11, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
    }

    @Test
    fun interruptedRecoveryBatchResumesFromDurableRoomStateAfterReconnect() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertTransfer(
            ImageTransferEntity(
                senderNode = 123L, imageId = 456L, fragmentCount = 4, encodedSize = 12,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
                createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
            ),
        )
        val originalFragments = (0 until 4).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte(), 42),
                status = ImageTransferFragmentEntity.STATUS_DISPATCHED,
                updatedAt = 10L,
            )
        }
        dao.insertFragmentsIgnore(originalFragments)

        assertEquals(0b1111, dao.claimRecoveryFragments(123L, 456L, 900L, 1, 0b1111, 20L))
        // Fragment zero reached dispatch; the remaining three were interrupted before dispatch.
        assertEquals(1, dao.releaseRecoveryFragments(123L, 456L, 900L, 1, 0b1110, 21L))
        assertEquals(0b0001, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)

        // A replacement sender session reconstructs its work exclusively from durable Room state.
        val resumedTransfer = requireNotNull(dao.getTransfer(123L, 456L))
        val resumedRequest = requireNotNull(dao.getRecoveryRequest(123L, 456L, 900L))
        val resumedFragments = dao.getFragments(123L, 456L)
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, resumedTransfer.state)
        assertEquals(1, resumedRequest.round)
        assertEquals(0b0001, resumedRequest.requestedMask)
        assertEquals((0 until 4).toList(), resumedFragments.map { it.fragmentIndex })
        assertEquals(
            originalFragments.map { it.fragmentData.toList() },
            resumedFragments.map { it.fragmentData.toList() },
        )

        // A repeated request in the same round reclaims only the interrupted suffix.
        assertEquals(0b1110, dao.claimRecoveryFragments(
            resumedTransfer.senderNode,
            resumedTransfer.imageId,
            900L,
            resumedRequest.round,
            0b1111,
            22L,
        ))
        assertEquals(0b1111, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)

        // Release one unsent fragment from round one so a later round can reserve it.
        assertEquals(1, dao.releaseRecoveryFragments(123L, 456L, 900L, 1, 0b0010, 23L))
        assertEquals(0b1101, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)

        // A later round owns that released fragment; delayed cleanup from round one cannot clear it.
        assertEquals(0b0010, dao.claimRecoveryFragments(123L, 456L, 900L, 2, 0b0010, 24L))
        assertEquals(0, dao.releaseRecoveryFragments(123L, 456L, 900L, 1, 0b1111, 25L))
        assertEquals(0b0010, dao.getRecoveryRequest(123L, 456L, 900L)?.requestedMask)
        assertEquals(2, dao.getRecoveryRequest(123L, 456L, 900L)?.round)
    }

    @Test
    fun recoveryRoundCanBeClaimedOnlyOnceAndOnlyForOutgoingActiveTransfer() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val outgoing = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 3, encodedSize = 9,
            imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
            createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
        )
        dao.insertTransfer(outgoing)
        assertEquals(1, dao.claimRecoveryRound(123L, 456L, 1, 0b010, 20L))
        assertEquals(0, dao.claimRecoveryRound(123L, 456L, 1, 0b100, 21L))
        assertEquals(0, dao.claimRecoveryRound(123L, 456L, 0, 0b001, 22L))
        assertEquals(1, dao.claimRecoveryRound(123L, 456L, 2, 0b101, 23L))
        assertEquals(2, dao.getTransfer(123L, 456L)?.recoveryRound)
        assertEquals(0b101, dao.getTransfer(123L, 456L)?.requestedMask)

        val incoming = outgoing.copy(imageId = 457L, isOutgoing = false)
        dao.insertTransfer(incoming)
        assertEquals(0, dao.claimRecoveryRound(123L, 457L, 1, 1, 24L))
        val completed = outgoing.copy(imageId = 458L, state = ImageTransferEntity.STATE_COMPLETE)
        dao.insertTransfer(completed)
        assertEquals(0, dao.claimRecoveryRound(123L, 458L, 1, 1, 24L))
    }

    @Test
    fun incomingRecoveryClaimCanBeReleasedOnlyWhenRoundAndMaskStillMatch() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 3, encodedSize = 9,
            imageCrc32 = 789L, isOutgoing = false, contactKey = "0!123",
            createdAt = 10L, updatedAt = 10L, lastFragmentAt = 10L,
        )
        dao.insertTransfer(transfer)

        assertEquals(1, dao.claimIncomingRecoveryRound(transfer, 1, 0b011, 20L))
        assertEquals(0, dao.releaseIncomingRecoveryRound(transfer, 1, 0b001, 0, 21L))

        // A new fragment may arrive after the request was reserved but before its explicit radio rejection.
        // The same reservation is still safe to roll back; preserve the newer fragment timestamp.
        val updatedByFragment = transfer.copy(
            updatedAt = 21L,
            lastFragmentAt = 21L,
            recoveryRound = 1,
            requestedMask = 0b011,
        )
        dao.updateTransfer(updatedByFragment)
        assertEquals(1, dao.releaseIncomingRecoveryRound(transfer, 1, 0b011, 0, 22L))
        val released = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(0, released.recoveryRound)
        assertEquals(0, released.requestedMask)
        assertEquals(21L, released.lastFragmentAt)

        assertEquals(1, dao.claimIncomingRecoveryRound(released, 1, 0b101, 23L))
        assertEquals(1, dao.claimIncomingRecoveryRound(released, 2, 0b010, 24L))
        assertEquals(0, dao.releaseIncomingRecoveryRound(released, 1, 0b101, 0, 25L))
        assertEquals(2, dao.getTransfer(123L, 456L)?.recoveryRound)
        assertEquals(0b010, dao.getTransfer(123L, 456L)?.requestedMask)
    }


    @Test
    fun staleRecoveryWorkerCannotClaimOrReleaseReplacementTransferWithSameFragmentTimestamp() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val original = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 3, encodedSize = 9,
            imageCrc32 = 789L, isOutgoing = false, contactKey = "0!123",
            createdAt = 10L, updatedAt = 10L, lastFragmentAt = 20L,
        )
        dao.insertTransfer(original)

        assertEquals(1, dao.claimIncomingRecoveryRound(original, 1, 0b011, 30L))
        dao.deleteTransfer(123L, 456L)
        val replacement = original.copy(createdAt = 40L, updatedAt = 40L, recoveryRound = 0, requestedMask = 0)
        dao.insertTransfer(replacement)

        assertEquals(0, dao.claimIncomingRecoveryRound(original, 1, 0b011, 50L))
        assertEquals(0, dao.releaseIncomingRecoveryRound(original, 1, 0b011, 0, 50L))
        assertEquals(replacement, dao.getTransfer(123L, 456L))
    }

    @Test
    fun concurrentDifferentFragmentsAreBothPersistedWithoutLosingProgress() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )

        val results = listOf(0, 1).map { index ->
            async {
                dao.saveTransferWithFragment(
                    transfer.copy(updatedAt = 200L + index, lastFragmentAt = 200L + index),
                    ImageTransferFragmentEntity(
                        senderNode = 123L,
                        imageId = 456L,
                        fragmentIndex = index,
                        fragmentData = byteArrayOf(index.toByte(), 1, 2),
                        status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                        updatedAt = 200L + index,
                    ),
                )
            }
        }.awaitAll()

        assertTrue(results.all { it > 0L })
        val savedFragments = dao.getFragments(123L, 456L)
        assertEquals(listOf(0, 1), savedFragments.map { it.fragmentIndex })
        assertEquals(listOf(listOf(0.toByte(), 1.toByte(), 2.toByte()), listOf(1.toByte(), 1.toByte(), 2.toByte())), savedFragments.map { it.fragmentData.toList() })
        assertEquals(201L, dao.getTransfer(123L, 456L)?.lastFragmentAt)
    }

    @Test
    fun concurrentIdenticalFragmentArrivalsPersistOnlyOneCopy() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )

        val results = List(2) {
            async {
                dao.saveTransferWithFragment(
                    transfer.copy(updatedAt = 200L, lastFragmentAt = 200L),
                    fragment.copy(updatedAt = 200L),
                )
            }
        }.awaitAll()

        assertEquals(1, results.count { it > 0L })
        assertEquals(1, results.count { it == 0L })
        val savedFragments = dao.getFragments(123L, 456L)
        assertEquals(1, savedFragments.size)
        assertTrue(fragment.fragmentData.contentEquals(savedFragments.single().fragmentData))
        assertEquals(200L, dao.getTransfer(123L, 456L)?.lastFragmentAt)
    }

    @Test
    fun staleAssemblyConflictCannotPoisonTransferRecreatedAfterCleanup() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val oldTransfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 100L,
            lastFragmentAt = 100L,
        )
        val oldFragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )
        dao.insertTransfer(oldTransfer)
        dao.insertFragmentIgnore(oldFragment)

        // Cleanup removes the expired transfer; a new packet reuses its key before old assembly fails.
        dao.deleteTransfer(123L, 456L)
        val replacement = oldTransfer.copy(createdAt = 300L, updatedAt = 300L, lastFragmentAt = 300L)
        val replacementFragment = oldFragment.copy(fragmentData = byteArrayOf(4, 5, 6), updatedAt = 300L)
        dao.insertTransfer(replacement)
        dao.insertFragmentIgnore(replacementFragment)

        assertEquals(0, dao.markIncomingTransferConflictIfUnchanged(oldTransfer, listOf(oldFragment), 400L))
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, dao.getTransfer(123L, 456L)?.state)
        assertTrue(
            replacementFragment.fragmentData.contentEquals(
                requireNotNull(dao.getFragment(123L, 456L, 0)).fragmentData,
            ),
        )
    }

    @Test
    fun staleAssemblyCannotCompleteReplacementTransferWithIdenticalFragments() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val oldTransfer = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 1, encodedSize = 3,
            imageCrc32 = 789L, isOutgoing = false, contactKey = "0!123",
            createdAt = 100L, updatedAt = 100L, lastFragmentAt = 100L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L, imageId = 456L, fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3), status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 100L,
        )
        dao.insertTransfer(oldTransfer)
        dao.insertFragmentIgnore(fragment)

        // Cleanup/re-admission reuses the key and payload but belongs to a new channel/session identity.
        dao.deleteTransfer(123L, 456L)
        val replacement = oldTransfer.copy(
            contactKey = "0!456", createdAt = 300L, updatedAt = 300L, lastFragmentAt = 300L,
        )
        val replacementFragment = fragment.copy(updatedAt = 300L)
        dao.insertTransfer(replacement)
        dao.insertFragmentIgnore(replacementFragment)

        val staleImage = ImageMessageEntity(
            imageId = 456, contactKey = oldTransfer.contactKey, fromNum = 123, toNum = 0,
            receivedTime = oldTransfer.lastFragmentAt, isOutgoing = false,
            width = 1, height = 1, imageData = byteArrayOf(10, 20, 30),
        )
        assertEquals(
            false,
            dao.completeIncomingTransfer(123L, 456L, oldTransfer, listOf(fragment), staleImage, 400L),
        )
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, dao.getTransfer(123L, 456L)?.state)
        assertEquals(null, dao.getCompletedImage(456, 123))
        assertEquals("0!456", dao.getTransfer(123L, 456L)?.contactKey)
    }

    @Test
    fun completeIncomingTransferPublishesImageAndCompletesTransferAtomically() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 200L,
        )
        val fragments = (0..1).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L,
                imageId = 456L,
                fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte(), 1, 2),
                status = ImageTransferFragmentEntity.STATUS_RECEIVED,
                updatedAt = 200L + index,
            )
        }
        dao.insertTransfer(transfer)
        dao.insertFragmentsIgnore(fragments)
        val image = ImageMessageEntity(
            imageId = 456,
            contactKey = "0!123",
            fromNum = 123,
            toNum = 0,
            receivedTime = 300L,
            isOutgoing = false,
            width = 2,
            height = 1,
            imageData = byteArrayOf(10, 20, 30),
        )

        assertTrue(dao.completeIncomingTransfer(123L, 456L, transfer, fragments, image, 300L))
        assertEquals(ImageTransferEntity.STATE_COMPLETE, dao.getTransfer(123L, 456L)?.state)
        val savedImage = requireNotNull(dao.getCompletedImage(image.imageId, image.fromNum))
        assertEquals(image.imageId, savedImage.imageId)
        assertEquals(image.contactKey, savedImage.contactKey)
        assertEquals(image.fromNum, savedImage.fromNum)
        assertEquals(image.toNum, savedImage.toNum)
        assertEquals(image.receivedTime, savedImage.receivedTime)
        assertEquals(image.isOutgoing, savedImage.isOutgoing)
        assertEquals(image.width, savedImage.width)
        assertEquals(image.height, savedImage.height)
        assertTrue(image.imageData.contentEquals(savedImage.imageData))
    }

    @Test
    fun incompleteIncomingTransferDoesNotPublishImageOrBecomeComplete() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 200L,
        )
        val storedFragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(0, 1, 2),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 200L,
        )
        val expectedFragments = listOf(
            storedFragment,
            storedFragment.copy(fragmentIndex = 1, fragmentData = byteArrayOf(1, 1, 2)),
        )
        dao.insertTransfer(transfer)
        dao.insertFragmentIgnore(storedFragment)
        val image = ImageMessageEntity(
            imageId = 456,
            contactKey = "0!123",
            fromNum = 123,
            toNum = 0,
            receivedTime = 300L,
            isOutgoing = false,
            imageData = byteArrayOf(10, 20, 30),
        )

        assertEquals(false, dao.completeIncomingTransfer(123L, 456L, transfer, expectedFragments, image, 300L))
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, dao.getTransfer(123L, 456L)?.state)
        assertEquals(null, dao.getCompletedImage(image.imageId, image.fromNum))
    }

    @Test
    fun conflictingExistingImageRollsBackIncomingTransferCompletion() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentCount = 1,
            encodedSize = 3,
            imageCrc32 = 789L,
            isOutgoing = false,
            contactKey = "0!123",
            createdAt = 100L,
            updatedAt = 200L,
            lastFragmentAt = 200L,
        )
        val fragment = ImageTransferFragmentEntity(
            senderNode = 123L,
            imageId = 456L,
            fragmentIndex = 0,
            fragmentData = byteArrayOf(1, 2, 3),
            status = ImageTransferFragmentEntity.STATUS_RECEIVED,
            updatedAt = 200L,
        )
        val existingImage = ImageMessageEntity(
            imageId = 456,
            contactKey = "0!123",
            fromNum = 123,
            toNum = 0,
            receivedTime = 250L,
            isOutgoing = false,
            imageData = byteArrayOf(9, 9, 9),
        )
        val attemptedImage = existingImage.copy(receivedTime = 300L, imageData = byteArrayOf(1, 2, 3))
        dao.insertTransfer(transfer)
        dao.insertFragmentIgnore(fragment)
        db.imageMessageDao().insert(existingImage)

        assertFailsWith<IllegalArgumentException> {
            dao.completeIncomingTransfer(123L, 456L, transfer, listOf(fragment), attemptedImage, 300L)
        }
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, dao.getTransfer(123L, 456L)?.state)
        val savedImage = requireNotNull(dao.getCompletedImage(existingImage.imageId, existingImage.fromNum))
        assertEquals(existingImage.imageId, savedImage.imageId)
        assertEquals(existingImage.contactKey, savedImage.contactKey)
        assertEquals(existingImage.fromNum, savedImage.fromNum)
        assertEquals(existingImage.toNum, savedImage.toNum)
        assertEquals(existingImage.receivedTime, savedImage.receivedTime)
        assertEquals(existingImage.isOutgoing, savedImage.isOutgoing)
        assertEquals(existingImage.width, savedImage.width)
        assertEquals(existingImage.height, savedImage.height)
        assertTrue(existingImage.imageData.contentEquals(savedImage.imageData))
    }


    @Test
    fun recoveryAdmissionCapsUniqueRequestersAtSixteen() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertOutgoingTransfer(
            ImageTransferEntity(senderNode = 123L, imageId = 456L, fragmentCount = 16, encodedSize = 48,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123", createdAt = 100L,
                updatedAt = 100L, lastFragmentAt = 100L),
            (0 until 16).map { index ->
                ImageTransferFragmentEntity(senderNode = 123L, imageId = 456L, fragmentIndex = index,
                    fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_PENDING,
                    updatedAt = 100L)
            },
        )
        repeat(16) { requester ->
            assertEquals(1 shl requester,
                dao.claimRecoveryFragments(123L, 456L, 1_000L + requester, 1, 1 shl requester, 200L + requester))
        }
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 9_999L, 1, 1, 300L))
        assertEquals(16, dao.getAllRecoveryRequests(123L, 456L).map { it.requesterNode }.distinct().size)
    }

    @Test
    fun recoveryAdmissionCapsAggregateReservedAndDispatchedFragmentsAtFortyEight() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertOutgoingTransfer(
            ImageTransferEntity(senderNode = 123L, imageId = 456L, fragmentCount = 16, encodedSize = 48,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123", createdAt = 100L,
                updatedAt = 100L, lastFragmentAt = 100L),
            (0 until 16).map { index ->
                ImageTransferFragmentEntity(senderNode = 123L, imageId = 456L, fragmentIndex = index,
                    fragmentData = byteArrayOf(index.toByte()), status = ImageTransferFragmentEntity.STATUS_PENDING,
                    updatedAt = 100L)
            },
        )
        repeat(16) { requester ->
            repeat(3) { roundIndex ->
                val round = roundIndex + 1
                val mask = 1 shl ((requester + roundIndex) % 16)
                assertEquals(mask, dao.claimRecoveryFragments(123L, 456L, 1_000L + requester, round, mask,
                    400L + requester * 3 + roundIndex))
                assertEquals(1, dao.markRecoveryFragmentDispatched(123L, 456L, 1_000L + requester, round, mask,
                    500L + requester * 3 + roundIndex))
            }
        }
        assertEquals(48, dao.getAllRecoveryRequests(123L, 456L).sumOf { it.dispatchedMask.countOneBits() })
        assertEquals(0, dao.claimRecoveryFragments(123L, 456L, 1_000L, 3, 0b100000, 900L))
    }

    @Test
    fun pendingRecoveryClaimsRemainResumableAfterProcessRestart() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        val transfer = ImageTransferEntity(
            senderNode = 123L, imageId = 456L, fragmentCount = 2, encodedSize = 6,
            imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123",
            createdAt = 100L, updatedAt = 100L, lastFragmentAt = 100L,
        )
        val fragments = (0..1).map { index ->
            ImageTransferFragmentEntity(
                senderNode = 123L, imageId = 456L, fragmentIndex = index,
                fragmentData = byteArrayOf(index.toByte(), 2, 3),
                status = ImageTransferFragmentEntity.STATUS_PENDING, updatedAt = 100L,
            )
        }
        dao.insertOutgoingTransfer(transfer, fragments)

        // The process may die after the durable claim but before dispatching either fragment.
        assertEquals(0b11, dao.claimRecoveryFragments(123L, 456L, 789L, 3, 0b11, 200L))
        var pending = dao.getAllRecoveryRequests(123L, 456L).single()
        assertEquals(0b11, pending.requestedMask)
        assertEquals(0, pending.dispatchedMask)

        // If only the first fragment was dispatched before the crash, startup replays only the suffix.
        assertEquals(1, dao.markRecoveryFragmentDispatched(123L, 456L, 789L, 3, 0b01, 201L))
        pending = dao.getAllRecoveryRequests(123L, 456L).single()
        assertEquals(0b10, pending.requestedMask)
        assertEquals(0b01, pending.dispatchedMask)
        assertEquals(1, dao.getOutgoingTransfersInProgress().size)
    }

    @Test
    fun explicitRecoveryRejectionReleasesAggregateBudgetForRetry() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageTransferDao()
        dao.insertOutgoingTransfer(
            ImageTransferEntity(senderNode = 123L, imageId = 456L, fragmentCount = 1, encodedSize = 3,
                imageCrc32 = 789L, isOutgoing = true, contactKey = "0!123", createdAt = 100L,
                updatedAt = 100L, lastFragmentAt = 100L),
            listOf(ImageTransferFragmentEntity(senderNode = 123L, imageId = 456L, fragmentIndex = 0,
                fragmentData = byteArrayOf(1, 2, 3), status = ImageTransferFragmentEntity.STATUS_PENDING,
                updatedAt = 100L)),
        )
        assertEquals(1, dao.claimRecoveryFragments(123L, 456L, 789L, 1, 1, 200L))
        assertEquals(1, dao.markRecoveryFragmentDispatched(123L, 456L, 789L, 1, 1, 201L))
        assertEquals(1, dao.releaseRecoveryFragments(123L, 456L, 789L, 1, 1, 202L))
        assertEquals(1, dao.claimRecoveryFragments(123L, 456L, 789L, 1, 1, 203L))
        val row = dao.getRecoveryRequest(123L, 456L, 789L)
        assertEquals(1, row?.requestedMask)
        assertEquals(0, row?.dispatchedMask)
    }
}
