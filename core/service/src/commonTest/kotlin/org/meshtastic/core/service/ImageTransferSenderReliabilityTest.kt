/*
 * Copyright (c) 2026 Meshtastic LLC
 * Licensed under the GNU General Public License v3.0 or later.
 */
package org.meshtastic.core.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.database.entity.ImageTransferEntity
import org.meshtastic.core.repository.ConnectionIdentity
import org.meshtastic.core.repository.RadioSessionContext
import org.meshtastic.sdk.QueueReceipt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferSenderReliabilityTest {
    @Test
    fun senderRequiresIdentityFromTheExactActiveSession() {
        val session = RadioSessionContext(generation = 8L, address = "tcp://radio-a")
        val current = ConnectionIdentity(
            sessionGeneration = 8L,
            address = "tcp://radio-a",
            nodeNum = 0x12345678,
            deviceId = "device-a",
        )
        assertEquals(0x12345678, localNodeNumForImageSession(current, session))
        assertEquals(
            null,
            localNodeNumForImageSession(current.copy(sessionGeneration = 7L), session),
        )
        assertEquals(
            null,
            localNodeNumForImageSession(current.copy(address = "tcp://radio-b"), session),
        )
        assertEquals(null, localNodeNumForImageSession(null, session))
    }

    @Test
    fun resumedTransfersAreScheduledBeforeNewImages() {
        fun transfer(imageId: Long, createdAt: Long, lastDispatch: Long?) = ImageTransferEntity(
            senderNode = 123L,
            imageId = imageId,
            fragmentCount = 2,
            encodedSize = 6,
            imageCrc32 = 789L,
            isOutgoing = true,
            contactKey = "0!123",
            createdAt = createdAt,
            updatedAt = createdAt,
            lastFragmentAt = createdAt,
            lastInitialDispatchAt = lastDispatch,
        )

        val olderNew = transfer(imageId = 1L, createdAt = 10L, lastDispatch = null)
        val newerResumed = transfer(imageId = 2L, createdAt = 20L, lastDispatch = 15L)
        val olderResumed = transfer(imageId = 3L, createdAt = 5L, lastDispatch = 12L)

        assertEquals(
            listOf(olderResumed.imageId, newerResumed.imageId, olderNew.imageId),
            prioritizeImageTransfersForScheduling(listOf(olderNew, newerResumed, olderResumed)).map { it.imageId },
        )
    }

    @Test
    fun onlyTheFirstFragmentRecordsAnInitialImageDispatch() {
        assertEquals(true, shouldRecordInitialImageDispatch(fragmentIndex = 0))
        assertEquals(false, shouldRecordInitialImageDispatch(fragmentIndex = 1))
        assertEquals(false, shouldRecordInitialImageDispatch(fragmentIndex = 2))
    }

    @Test
    fun onlyExplicitNegativeReceiptsPermitFragmentRetry() {
        assertEquals(true, isImageFragmentRetryable(QueueReceipt.Rejected))
        assertEquals(true, isImageFragmentRetryable(QueueReceipt.NotDispatched))
        assertEquals(false, isImageFragmentRetryable(QueueReceipt.Unconfirmed))
    }

    @Test
    fun ambiguousDispatchUsesNormalPacingButExplicitRejectionUsesShortRetry() {
        assertEquals(10_000L, imageFragmentDelayMillis(QueueReceipt.Unconfirmed, 10_000L, 1_000L))
        assertEquals(1_000L, imageFragmentDelayMillis(QueueReceipt.Rejected, 10_000L, 1_000L))
        assertEquals(1_000L, imageFragmentDelayMillis(QueueReceipt.NotDispatched, 10_000L, 1_000L))
    }

    @Test
    fun cancellationDuringAdmissionWaitsForDispatchAndPersistsBeforePropagating() = runTest {
        val admission = CompletableDeferred<Boolean>()
        val dispatch = CompletableDeferred<Boolean>()
        var persisted = false

        val sender = launch {
            awaitImageAdmissionOrPersistOnCancellation(
                awaitAdmission = { admission.await() },
                awaitDispatch = { dispatch.await() },
                persistDispatched = { persisted = true },
            )
        }
        runCurrent()
        sender.cancel()
        runCurrent()
        assertEquals(false, sender.isCompleted)

        admission.complete(true)
        runCurrent()
        assertEquals(false, sender.isCompleted)
        dispatch.complete(true)
        runCurrent()

        assertEquals(true, persisted)
        assertEquals(true, sender.isCancelled)
    }

    @Test
    fun cancellationDuringAdmissionDoesNotPersistWhenSdkRejectsBeforeAdmission() = runTest {
        val admission = CompletableDeferred<Boolean>()
        val dispatch = CompletableDeferred<Boolean>()
        var persisted = false

        val sender = launch {
            awaitImageAdmissionOrPersistOnCancellation(
                awaitAdmission = { admission.await() },
                awaitDispatch = { dispatch.await() },
                persistDispatched = { persisted = true },
            )
        }
        runCurrent()
        sender.cancel()
        runCurrent()
        admission.complete(false)
        runCurrent()

        assertEquals(false, persisted)
        assertEquals(true, sender.isCancelled)
    }

    @Test
    fun wrappedTransportCancellationIsRecognizedThroughCauseChain() {
        val cancellation = CancellationException("radio session stopped")
        val wrapped = IllegalStateException("transport failed", IllegalArgumentException("sdk wrapper", cancellation))
        assertEquals(cancellation, imageTransferCancellationCause(wrapped))
        assertEquals(null, imageTransferCancellationCause(IllegalStateException("ordinary failure")))
    }

    @Test
    fun wrappedDispatchCancellationPersistsAmbiguousOutcomeBeforePropagating() = runTest {
        var persisted = false
        val cancellation = CancellationException("radio session stopped")
        assertFailsWith<CancellationException> {
            awaitImageDispatchOrPersistOnCancellation(
                awaitDispatch = { throw IllegalStateException("transport failed", cancellation) },
                persistAmbiguous = { persisted = true },
            )
        }
        assertEquals(true, persisted)
    }

    @Test
    fun wrappedAdmissionCancellationWaitsForDispatchAndPersistsBeforePropagating() = runTest {
        val admission = CompletableDeferred<Boolean>()
        val dispatch = CompletableDeferred<Boolean>()
        val cancellation = CancellationException("radio session stopped")
        var persisted = false
        var attempts = 0

        val sender = launch {
            awaitImageAdmissionOrPersistOnCancellation(
                awaitAdmission = {
                    attempts++
                    if (attempts == 1) throw IllegalStateException("transport failed", cancellation)
                    admission.await()
                },
                awaitDispatch = { dispatch.await() },
                persistDispatched = { persisted = true },
            )
        }
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(false, sender.isCompleted)
        admission.complete(true)
        runCurrent()
        assertEquals(false, persisted)
        dispatch.complete(true)
        runCurrent()

        assertEquals(true, persisted)
        assertEquals(true, sender.isCancelled)
    }

    @Test
    fun cancellationDuringDispatchPersistsAmbiguousOutcomeBeforePropagating() = runTest {
        var persisted = false
        assertFailsWith<CancellationException> {
            awaitImageDispatchOrPersistOnCancellation(
                awaitDispatch = { throw CancellationException("radio session stopped") },
                persistAmbiguous = { persisted = true },
            )
        }
        assertEquals(true, persisted)
    }

    @Test
    fun persistenceRetriesTransientFailuresUntilSaved() = runTest {
        var attempts = 0
        val result = retryImageTransferPersistence(retryDelayMillis = 10) {
            attempts++
            if (attempts < 3) error("temporary database failure")
            "saved"
        }
        assertEquals("saved", result)
        assertEquals(3, attempts)
    }

    @Test
    fun persistenceDoesNotSwallowCancellation() = runTest {
        var attempts = 0
        assertFailsWith<CancellationException> {
            retryImageTransferPersistence(retryDelayMillis = 10) {
                attempts++
                throw CancellationException("session ended")
            }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun persistenceDoesNotRetrySuccessfulWrites() = runTest {
        var attempts = 0
        val result = retryImageTransferPersistence(retryDelayMillis = 10) {
            attempts++
            42
        }
        assertEquals(42, result)
        assertEquals(1, attempts)
    }

    @Test
    fun enqueueAndAwaitReturnsOnlyAfterTheDurableReservationCompletes() = runTest {
        val serviceScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val queue = ImageTransferPersistenceQueue(serviceScope)
        var committed = false

        val result = queue.enqueueAndAwait {
            committed = true
            "reserved"
        }

        assertEquals("reserved", result)
        assertEquals(true, committed)
        serviceScope.cancel()
    }

    @Test
    fun persistenceOutlivesRadioSessionAndReplacementWaitsForIt() = runTest {
        val serviceScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val queue = ImageTransferPersistenceQueue(serviceScope)
        val writeStarted = CompletableDeferred<Unit>()
        val allowWrite = CompletableDeferred<Unit>()
        var saved = false

        queue.enqueue {
            writeStarted.complete(Unit)
            allowWrite.await()
            saved = true
        }
        runCurrent()
        assertEquals(true, writeStarted.isCompleted)

        var replacementReadStarted = false
        val replacementSession = launch {
            queue.awaitIdle()
            replacementReadStarted = true
        }
        runCurrent()
        assertEquals(false, replacementReadStarted)

        // Cancelling the replacement session does not cancel the service-lifetime write.
        replacementSession.cancel()
        allowWrite.complete(Unit)
        advanceUntilIdle()
        queue.awaitIdle()
        assertEquals(true, saved)
        serviceScope.cancel()
    }


    @Test
    fun persistenceQueuePreservesFifoAndAwaitIdleWaitsForEveryQueuedWrite() = runTest {
        val serviceScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val queue = ImageTransferPersistenceQueue(serviceScope)
        val events = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        queue.enqueue {
            events += "first-start"
            firstStarted.complete(Unit)
            releaseFirst.await()
            events += "first-finished"
        }
        queue.enqueue { events += "second" }
        queue.enqueue { events += "third" }
        runCurrent()

        assertEquals(true, firstStarted.isCompleted)
        assertEquals(listOf("first-start"), events)

        var idleReturned = false
        val idleWaiter = launch {
            queue.awaitIdle()
            idleReturned = true
        }
        runCurrent()
        assertEquals(false, idleReturned)

        releaseFirst.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            listOf("first-start", "first-finished", "second", "third"),
            events,
        )
        assertEquals(true, idleReturned)
        assertEquals(true, idleWaiter.isCompleted)
        serviceScope.cancel()
    }

    @Test
    fun permanentPersistenceFailureDoesNotHoldRadioSessionOpen() = runTest {
        val serviceScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val queue = ImageTransferPersistenceQueue(serviceScope)
        var sessionFinished = false

        val radioSession = launch {
            queue.enqueue { error("permanent database failure") }
            sessionFinished = true
        }
        runCurrent()

        assertEquals(true, sessionFinished)
        assertEquals(true, radioSession.isCompleted)
        // The retry remains owned by the service scope and is cancelled only with service shutdown.
        serviceScope.cancel()
    }

}
