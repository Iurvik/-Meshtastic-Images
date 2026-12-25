/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.data.manager

import kotlinx.coroutines.CancellationException
import org.meshtastic.core.repository.ConnectionIdentity
import org.meshtastic.core.repository.RadioSessionContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferIncomingPersistenceTest {
    @Test
    fun localIdentityIsAcceptedOnlyForTheExactActiveSession() {
        val session = RadioSessionContext(generation = 7L, address = "radio-A")
        val identity = ConnectionIdentity(
            sessionGeneration = 7L,
            address = "radio-A",
            nodeNum = 0x12345678,
            deviceId = null,
        )

        assertEquals(0x12345678, localNodeNumForImageSessionIdentity(session, identity))
        assertEquals(null, localNodeNumForImageSessionIdentity(session, identity.copy(address = "radio-B")))
        assertEquals(null, localNodeNumForImageSessionIdentity(session, identity.copy(sessionGeneration = 6L)))
        assertEquals(null, localNodeNumForImageSessionIdentity(session, null))
    }

    @Test
    fun identityFromPreviousRadioCannotBeUsedAfterDeviceSwitch() {
        val newSession = RadioSessionContext(generation = 12L, address = "radio-B")
        val staleIdentity = ConnectionIdentity(
            sessionGeneration = 11L,
            address = "radio-A",
            nodeNum = 101,
            deviceId = null,
        )

        assertEquals(null, localNodeNumForImageSessionIdentity(newSession, staleIdentity))
    }

    @Test
    fun transientDatabaseFailureIsRetriedUntilWriteSucceeds() = runTest {
        var attempts = 0

        val result = retryIncomingImagePersistence(retryDelayMillis = 0, maxAttempts = 5) {
            attempts++
            if (attempts < 3) error("temporary database outage")
            "saved"
        }

        assertEquals("saved", result)
        assertEquals(3, attempts)
    }

    @Test
    fun permanentDatabaseFailureStopsAfterConfiguredAttempts() = runTest {
        var attempts = 0

        val failure = assertFailsWith<IllegalStateException> {
            retryIncomingImagePersistence(
                retryDelayMillis = 0,
                maxRetryDelayMillis = 0,
                maxAttempts = 4,
            ) {
                attempts++
                throw IllegalStateException("database remains unavailable")
            }
        }

        assertEquals("database remains unavailable", failure.message)
        assertEquals(4, attempts)
    }

    @Test
    fun invalidRetryConfigurationIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> {
            retryIncomingImagePersistence(maxAttempts = 0) { "unused" }
        }
    }

    @Test
    fun identicalPendingPacketsAreCoalescedButConflictingPacketsAreNot() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
        val key = IncomingFragmentPersistenceKey(
            address = "radio-A",
            senderNode = 42L,
            imageId = 7L,
            fragmentIndex = 0,
            fragmentCount = 2,
            encodedSize = 100,
            imageCrc32 = 123L,
            contactKey = "contact",
            fragmentData = "fragment".encodeToByteArray().toList(),
        )

        assertEquals(true, claimIncomingFragmentPersistence(pending, key))
        assertEquals(false, claimIncomingFragmentPersistence(pending, key))
        val conflicting = key.copy(fragmentData = "different".encodeToByteArray().toList())
        assertEquals(true, claimIncomingFragmentPersistence(pending, conflicting))

        releaseIncomingFragmentPersistence(pending, key)
        assertEquals(true, claimIncomingFragmentPersistence(pending, key))
        assertEquals(setOf(key, conflicting), pending.value)
    }

    @Test
    fun persistenceRetriesAfterBoundedBatchFailsWhileSessionRemainsActive() = runTest {
        var attempts = 0

        val result = retryIncomingImagePersistenceWhileActive(
            retryDelayMillis = 0,
            isActive = { true },
        ) {
            attempts++
            if (attempts == 6) "saved" else error("temporary database outage")
        }

        assertEquals("saved", result)
        assertEquals(6, attempts)
    }

    @Test
    fun persistenceStopsWhenRadioSessionEnds() = runTest {
        var active = true
        var attempts = 0

        assertFailsWith<CancellationException> {
            retryIncomingImagePersistenceWhileActive(
                retryDelayMillis = 0,
                isActive = { active },
            ) {
                attempts++
                active = false
                error("database unavailable")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun protocolConflictIsNotRetried() = runTest {
        var attempts = 0

        assertFailsWith<IllegalArgumentException> {
            retryIncomingImagePersistence(retryDelayMillis = 0) {
                attempts++
                throw IllegalArgumentException("conflicting fragment")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun cancellationIsPropagatedImmediately() = runTest {
        var attempts = 0

        assertFailsWith<CancellationException> {
            retryIncomingImagePersistence(retryDelayMillis = 0) {
                attempts++
                throw CancellationException("service stopped")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun collectorRetryRestartsAfterBoundedPersistenceBatchExhaustion() = runTest {
        var attempts = 0

        val result = retryIncomingImagePersistenceWhileActive(retryDelayMillis = 0, isActive = { true }) {
            retryIncomingImagePersistence(retryDelayMillis = 0, maxAttempts = 5) {
                attempts++
                if (attempts <= 5) error("temporary database outage")
                "recovered"
            }
        }

        assertEquals("recovered", result)
        assertEquals(6, attempts)
    }

    @Test
    fun collectorRetryDoesNotRetryProtocolConflicts() = runTest {
        var attempts = 0

        assertFailsWith<IllegalArgumentException> {
            retryIncomingImagePersistenceWhileActive(retryDelayMillis = 0, isActive = { true }) {
                retryIncomingImagePersistence(retryDelayMillis = 0) {
                    attempts++
                    throw IllegalArgumentException("conflicting transfer metadata")
                }
            }
        }

        assertEquals(1, attempts)
    }

}
