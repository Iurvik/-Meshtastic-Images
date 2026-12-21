/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import kotlinx.coroutines.test.runTest
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.database.entity.ImageTransferFragmentEntity
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

abstract class CommonImageTransferDaoTest {
    private var database: org.meshtastic.core.database.MeshtasticDatabase? = null

    @AfterTest
    fun closeDb() {
        database?.close()
        database = null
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
        val staleTransfer = original.copy(updatedAt = 25L, lastFragmentAt = 25L)
        val secondFragment = firstFragment.copy(
            fragmentIndex = 1,
            fragmentData = byteArrayOf(4, 5, 6),
            updatedAt = 25L,
        )
        dao.saveTransferWithFragment(staleTransfer, secondFragment)

        val saved = requireNotNull(dao.getTransfer(123L, 456L))
        assertEquals(10L, saved.createdAt)
        assertEquals(30L, saved.lastInitialDispatchAt)
        assertEquals(2, saved.recoveryRound)
        assertEquals(0b101, saved.requestedMask)
        assertEquals(ImageTransferEntity.STATE_IN_PROGRESS, saved.state)
        assertEquals(40L, saved.updatedAt)
        assertEquals(25L, saved.lastFragmentAt)
        assertEquals(2, dao.getFragments(123L, 456L).size)
    }
}
