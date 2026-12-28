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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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


    @Test
    fun boundedAdmissionCoalescesDuplicatesWithoutSpendingCapacity() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
        val first = persistenceKey(0, "first")

        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, first, 1, 6))
        assertEquals(IncomingFragmentAdmission.DUPLICATE, reserveIncomingFragmentPersistence(pending, first, 1, 6))
        assertEquals(1, pending.value.size)
        assertEquals(5, pending.value.sumOf { it.fragmentData.size })
        assertEquals(IncomingFragmentAdmission.REJECTED, reserveIncomingFragmentPersistence(pending, persistenceKey(1, "x"), 1, 6))
    }

    @Test
    fun boundedAdmissionEnforcesAggregateByteLimitAndReleasesCapacity() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
        val first = persistenceKey(0, "1234")
        val second = persistenceKey(1, "567")

        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, first, 4, 6))
        assertEquals(IncomingFragmentAdmission.REJECTED, reserveIncomingFragmentPersistence(pending, second, 4, 6))
        releaseIncomingFragmentPersistence(pending, first)
        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, second, 4, 6))
    }

    @Test
    fun conflictingPacketsConsumeSeparateBoundedReservations() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
        val original = persistenceKey(0, "data")
        val conflict = original.copy(fragmentData = "evil".encodeToByteArray().toList())

        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, original, 2, 8))
        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, conflict, 2, 8))
        assertEquals(IncomingFragmentAdmission.REJECTED, reserveIncomingFragmentPersistence(pending, persistenceKey(1, "x"), 2, 8))
    }

    @Test
    fun concurrentAdmissionNeverExceedsConfiguredLimits() = runTest {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
        val results = (0 until 32).map { index ->
            async {
                reserveIncomingFragmentPersistence(pending, persistenceKey(index, "1234"), 5, 20)
            }
        }.awaitAll()

        assertEquals(5, results.count { it == IncomingFragmentAdmission.RESERVED })
        assertEquals(27, results.count { it == IncomingFragmentAdmission.REJECTED })
        assertEquals(5, pending.value.size)
        assertEquals(20, pending.value.sumOf { it.fragmentData.size })
    }

    @Test
    fun rejectedFragmentCanSeedFullTransferRecoveryWithoutRoomState() {
        val rejected = persistenceKey(index = 3, data = "fragment")

        val request = recoveryRequestForRejectedIncomingFragment(rejected, round = 1)

        assertEquals(7L, request.imageId)
        assertEquals(42L, request.targetSenderNode)
        assertEquals(123L, request.imageCrc32)
        assertEquals(16, request.fragmentCount)
        assertEquals(1, request.round)
        assertEquals(0xFFFF, request.missingMask)
    }


    @Test
    fun recoveryHintsCoalesceFragmentsForTheSameTransfer() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>(emptyMap())
        val first = recoveryHint(index = 0)
        val laterFragment = first.copy()

        assertEquals(IncomingRecoveryHintAdmission.RESERVED, reserveIncomingRecoveryHint(pending, first, 1))
        assertEquals(IncomingRecoveryHintAdmission.DUPLICATE, reserveIncomingRecoveryHint(pending, laterFragment, 1))
        assertEquals(mapOf(first.key to first), pending.value)
    }

    @Test
    fun recoveryHintsRejectConflictingTransferMetadataWithoutReplacingOriginal() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>(emptyMap())
        val first = recoveryHint(index = 0)

        assertEquals(IncomingRecoveryHintAdmission.RESERVED, reserveIncomingRecoveryHint(pending, first))
        assertEquals(
            IncomingRecoveryHintAdmission.CONFLICT,
            reserveIncomingRecoveryHint(pending, first.copy(imageCrc32 = 999L)),
        )
        assertEquals(mapOf(first.key to first), pending.value)
    }

    @Test
    fun recoveryHintRegistryHasAnAtomicTransferLimit() {
        val pending = kotlinx.coroutines.flow.MutableStateFlow<Map<IncomingRecoveryHintKey, IncomingRecoveryHint>>(emptyMap())
        val first = recoveryHint(index = 0)
        val second = first.copy(key = first.key.copy(imageId = 8L))

        assertEquals(IncomingRecoveryHintAdmission.RESERVED, reserveIncomingRecoveryHint(pending, first, 1))
        assertEquals(IncomingRecoveryHintAdmission.REJECTED, reserveIncomingRecoveryHint(pending, second, 1))
        assertEquals(IncomingRecoveryHintAdmission.DUPLICATE, reserveIncomingRecoveryHint(pending, first, 1))
        assertEquals(1, pending.value.size)
    }


    @Test
    fun rejectedRecoveryHintCanBeRemovedWithoutClearingAReplacement() {
        val first = recoveryHint(index = 0)
        val replacement = first.copy(imageCrc32 = 999L)
        val pending = kotlinx.coroutines.flow.MutableStateFlow(mapOf(first.key to first))

        removeIncomingRecoveryHintIfUnchanged(pending, replacement)
        assertEquals(mapOf(first.key to first), pending.value)
        removeIncomingRecoveryHintIfUnchanged(pending, first)
        assertEquals(emptyMap(), pending.value)
    }

    @Test
    fun acceptedRecoveryHintStopsWithoutConsumingMoreRounds() {
        assertEquals(
            IncomingRecoveryHintRetryDecision.STOP,
            incomingRecoveryHintRetryDecision(1, 1, IncomingRecoveryHintDispatchOutcome.ACCEPTED),
        )
    }

    @Test
    fun explicitLocalRejectionRetriesSameRoundWithinAttemptLimit() {
        assertEquals(
            IncomingRecoveryHintRetryDecision.RETRY_SAME_ROUND,
            incomingRecoveryHintRetryDecision(1, 1, IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.RETRY_SAME_ROUND,
            incomingRecoveryHintRetryDecision(1, 2, IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.STOP,
            incomingRecoveryHintRetryDecision(1, 3, IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT),
        )
    }

    @Test
    fun ambiguousRecoveryDispatchAdvancesRoundButNeverExceedsMaximum() {
        assertEquals(
            IncomingRecoveryHintRetryDecision.ADVANCE_ROUND,
            incomingRecoveryHintRetryDecision(1, 1, IncomingRecoveryHintDispatchOutcome.AMBIGUOUS),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.ADVANCE_ROUND,
            incomingRecoveryHintRetryDecision(2, 1, IncomingRecoveryHintDispatchOutcome.AMBIGUOUS),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.STOP,
            incomingRecoveryHintRetryDecision(3, 1, IncomingRecoveryHintDispatchOutcome.AMBIGUOUS),
        )
    }

    @Test
    fun recoveryRetryDecisionRejectsInvalidRoundAndAttemptState() {
        assertFailsWith<IllegalArgumentException> {
            incomingRecoveryHintRetryDecision(0, 1, IncomingRecoveryHintDispatchOutcome.AMBIGUOUS)
        }
        assertFailsWith<IllegalArgumentException> {
            incomingRecoveryHintRetryDecision(4, 1, IncomingRecoveryHintDispatchOutcome.AMBIGUOUS)
        }
        assertFailsWith<IllegalArgumentException> {
            incomingRecoveryHintRetryDecision(1, 0, IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT)
        }
    }

    @Test
    fun recoveryRetryDecisionHonorsInjectedBounds() {
        assertEquals(
            IncomingRecoveryHintRetryDecision.RETRY_SAME_ROUND,
            incomingRecoveryHintRetryDecision(
                round = 1,
                attemptsInRound = 1,
                outcome = IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT,
                maxRounds = 2,
                maxAttemptsPerRound = 2,
            ),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.STOP,
            incomingRecoveryHintRetryDecision(
                round = 1,
                attemptsInRound = 2,
                outcome = IncomingRecoveryHintDispatchOutcome.DEFINITELY_NOT_SENT,
                maxRounds = 2,
                maxAttemptsPerRound = 2,
            ),
        )
        assertEquals(
            IncomingRecoveryHintRetryDecision.STOP,
            incomingRecoveryHintRetryDecision(
                round = 2,
                attemptsInRound = 1,
                outcome = IncomingRecoveryHintDispatchOutcome.AMBIGUOUS,
                maxRounds = 2,
                maxAttemptsPerRound = 2,
            ),
        )
    }

    private fun recoveryHint(index: Int) = IncomingRecoveryHint(
        key = IncomingRecoveryHintKey(
            address = "radio-A",
            sessionGeneration = 4L,
            senderNode = 42L,
            imageId = 7L,
        ),
        fragmentCount = 16,
        encodedSize = 100,
        imageCrc32 = 123L,
        contactKey = "contact",
    )

    private fun persistenceKey(index: Int, data: String) = IncomingFragmentPersistenceKey(
        address = "radio-A",
        senderNode = 42L,
        imageId = 7L,
        fragmentIndex = index,
        fragmentCount = 16,
        encodedSize = 100,
        imageCrc32 = 123L,
        contactKey = "contact",
        fragmentData = data.encodeToByteArray().toList(),
    )


    @Test
    fun rejectedRecoveryWaitsWhenClientIsNotReadyWithinActiveSession() {
        assertEquals(
            IncomingRecoveryReadinessDecision.WAIT,
            incomingRecoveryReadinessDecision(
                sessionActive = true,
                clientAvailable = false,
                identityAvailable = true,
            ),
        )
    }

    @Test
    fun rejectedRecoveryWaitsWhenHandshakeIdentityIsNotReady() {
        assertEquals(
            IncomingRecoveryReadinessDecision.WAIT,
            incomingRecoveryReadinessDecision(
                sessionActive = true,
                clientAvailable = true,
                identityAvailable = false,
            ),
        )
    }

    @Test
    fun rejectedRecoveryStopsWhenItsRadioSessionEnds() {
        assertEquals(
            IncomingRecoveryReadinessDecision.STOP,
            incomingRecoveryReadinessDecision(
                sessionActive = false,
                clientAvailable = false,
                identityAvailable = false,
            ),
        )
    }

    @Test
    fun rejectedRecoveryIsReadyOnlyWhenClientAndIdentityBelongToActiveSession() {
        assertEquals(
            IncomingRecoveryReadinessDecision.READY,
            incomingRecoveryReadinessDecision(
                sessionActive = true,
                clientAvailable = true,
                identityAvailable = true,
            ),
        )
    }
}
