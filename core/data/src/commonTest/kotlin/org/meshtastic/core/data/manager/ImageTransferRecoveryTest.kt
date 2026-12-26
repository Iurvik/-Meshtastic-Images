package org.meshtastic.core.data.manager

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.meshtastic.sdk.QueueReceipt

class ImageTransferRecoveryTest {
    @Test
    fun recoveryRequestMustMatchTheOriginalBroadcastChannel() {
        assertTrue(isRecoveryRequestOnTransferChannel("2^all", "2^all"))
        assertFalse(isRecoveryRequestOnTransferChannel("3^all", "2^all"))
        assertFalse(isRecoveryRequestOnTransferChannel("8^all", "2^all"))
        assertFalse(isRecoveryRequestOnTransferChannel("2!12345678", "2^all"))
        assertFalse(isRecoveryRequestOnTransferChannel("~retired^all", "2^all"))
    }

    @Test
    fun missingMaskSelectsOnlyRequestedFragmentsInIndexOrder() {
        assertEquals(listOf(0, 2, 5), imageRecoveryFragmentIndices(0b100101, 6))
    }

    @Test
    fun fullMaskSelectsEveryFragment() {
        assertEquals((0..3).toList(), imageRecoveryFragmentIndices(0b1111, 4))
    }

    @Test
    fun emptyOrOutOfRangeMaskIsRejected() {
        assertFailsWith<IllegalArgumentException> { imageRecoveryFragmentIndices(0, 4) }
        assertFailsWith<IllegalArgumentException> { imageRecoveryFragmentIndices(0b10000, 4) }
    }

    @Test
    fun invalidFragmentCountIsRejected() {
        assertFailsWith<IllegalArgumentException> { imageRecoveryFragmentIndices(1, 0) }
        assertFailsWith<IllegalArgumentException> { imageRecoveryFragmentIndices(1, 17) }
    }

    @Test
    fun missingMaskIncludesOnlyFragmentsNotYetReceived() {
        assertEquals(0b1010, imageMissingFragmentMask(4, listOf(0, 2)))
        assertEquals(0, imageMissingFragmentMask(3, listOf(0, 1, 2)))
    }

    @Test
    fun missingMaskRejectsInvalidFragmentIndices() {
        assertFailsWith<IllegalArgumentException> { imageMissingFragmentMask(3, listOf(3)) }
        assertFailsWith<IllegalArgumentException> { imageMissingFragmentMask(0, emptyList()) }
        assertFailsWith<IllegalArgumentException> { imageMissingFragmentMask(17, emptyList()) }
    }


    @Test
    fun peerRequestCoveringAllMissingFragmentsSuppressesLocalRequest() {
        assertEquals(0, remainingRecoveryMask(localMissingMask = 0b1010, observedMask = 0b1010, fragmentCount = 4))
    }

    @Test
    fun peerRequestCoveringSomeMissingFragmentsLeavesOnlyUncoveredBits() {
        assertEquals(0b1000, remainingRecoveryMask(localMissingMask = 0b1010, observedMask = 0b0010, fragmentCount = 4))
    }

    @Test
    fun peerRequestForUnneededFragmentsDoesNotChangeLocalMask() {
        assertEquals(0b0101, remainingRecoveryMask(localMissingMask = 0b0101, observedMask = 0b1010, fragmentCount = 4))
    }

    @Test
    fun recoveryMaskSuppressionRejectsBitsOutsideTransfer() {
        assertFailsWith<IllegalArgumentException> {
            remainingRecoveryMask(localMissingMask = 0b1000, observedMask = 0, fragmentCount = 3)
        }
        assertFailsWith<IllegalArgumentException> {
            remainingRecoveryMask(localMissingMask = 1, observedMask = 0b1000, fragmentCount = 3)
        }
    }
    @Test
    fun reconnectDoesNotScheduleTheSameIncompleteTransferTwice() {
        val key = ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey(
            address = "radio-A",
            sessionGeneration = 7L,
            senderNode = 123L,
            imageId = 456L,
        )
        val once = addIncomingRecoverySchedule(emptySet(), key)
        val twice = addIncomingRecoverySchedule(once, key)

        assertEquals(setOf(key), once)
        assertEquals(once, twice)
    }

    @Test
    fun reconnectGenerationCanScheduleTheSameTransferIndependently() {
        val previousSession = ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey(
            address = "radio-A",
            sessionGeneration = 7L,
            senderNode = 123L,
            imageId = 456L,
        )
        val reconnectedSession = previousSession.copy(sessionGeneration = 8L)

        val scheduled = addIncomingRecoverySchedule(setOf(previousSession), reconnectedSession)

        assertEquals(setOf(previousSession, reconnectedSession), scheduled)
    }

    @Test
    fun oneTransferIdentityOwnsOnlyOneRecoveryTimerAcrossNewFragments() {
        val firstArrival = ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey(
            address = "radio-A",
            sessionGeneration = 7L,
            senderNode = 123L,
            imageId = 456L,
        )
        val laterArrival = firstArrival.copy()

        val scheduled = addIncomingRecoverySchedule(
            addIncomingRecoverySchedule(emptySet(), firstArrival),
            laterArrival,
        )

        assertEquals(setOf(firstArrival), scheduled)
    }

    @Test
    fun futureDatedRecoveryObservationIsNotFreshAfterClockRegression() {
        val future = ImageTransferPacketHandlerImpl.RecoveryObservation(missingMask = 0b0010, observedAt = 200L)
        val current = ImageTransferPacketHandlerImpl.RecoveryObservation(missingMask = 0b0001, observedAt = 100L)

        assertEquals(false, isRecoveryObservationFresh(future, nowMillis = 100L, retentionMillis = 60L))
        assertEquals(true, isRecoveryObservationFresh(current, nowMillis = 160L, retentionMillis = 60L))
        assertEquals(false, isRecoveryObservationFresh(current, nowMillis = 161L, retentionMillis = 60L))
    }

    @Test
    fun recoveryObservationsAreBoundedAndKeepNewestEntries() {
        fun key(imageId: Long) = ImageTransferPacketHandlerImpl.RecoveryObservationKey(
            address = "radio-A",
            channel = 0,
            senderNode = 123L,
            imageId = imageId,
            imageCrc32 = 456L,
            fragmentCount = 4,
            round = 1,
        )
        val first = key(1)
        val second = key(2)
        val third = key(3)
        val initial = mapOf(
            first to ImageTransferPacketHandlerImpl.RecoveryObservation(1, 10L),
            second to ImageTransferPacketHandlerImpl.RecoveryObservation(2, 20L),
        )
        val bounded = updateRecoveryObservations(initial, third, 4, 30L, 60_000L, 2)

        assertEquals(2, bounded.size)
        assertEquals(setOf(second, third), bounded.keys)
    }

    @Test
    fun recoveryObservationTrimmingIsDeterministicWhenTimestampsTie() {
        fun key(imageId: Long) = ImageTransferPacketHandlerImpl.RecoveryObservationKey(
            address = "radio-A",
            channel = 0,
            senderNode = 123L,
            imageId = imageId,
            imageCrc32 = 456L,
            fragmentCount = 4,
            round = 1,
        )
        val first = key(1)
        val second = key(2)
        val third = key(3)
        val firstOrder = linkedMapOf(
            third to ImageTransferPacketHandlerImpl.RecoveryObservation(4, 10L),
            first to ImageTransferPacketHandlerImpl.RecoveryObservation(1, 10L),
            second to ImageTransferPacketHandlerImpl.RecoveryObservation(2, 10L),
        )
        val reverseOrder = linkedMapOf(
            second to ImageTransferPacketHandlerImpl.RecoveryObservation(2, 10L),
            first to ImageTransferPacketHandlerImpl.RecoveryObservation(1, 10L),
            third to ImageTransferPacketHandlerImpl.RecoveryObservation(4, 10L),
        )

        val firstResult = updateRecoveryObservations(firstOrder, key(4), 8, 10L, 60_000L, 2)
        val reverseResult = updateRecoveryObservations(reverseOrder, key(4), 8, 10L, 60_000L, 2)

        assertEquals(firstResult.keys, reverseResult.keys)
        assertEquals(setOf(third, key(4)), firstResult.keys)
    }

    @Test
    fun recoveryObservationsDropExpiredAndFutureDatedEntries() {
        fun key(imageId: Long) = ImageTransferPacketHandlerImpl.RecoveryObservationKey(
            address = "radio-A",
            channel = 0,
            senderNode = 123L,
            imageId = imageId,
            imageCrc32 = 456L,
            fragmentCount = 4,
            round = 1,
        )
        val expired = key(1)
        val future = key(2)
        val fresh = key(3)
        val result = updateRecoveryObservations(
            previous = mapOf(
                expired to ImageTransferPacketHandlerImpl.RecoveryObservation(1, 1L),
                future to ImageTransferPacketHandlerImpl.RecoveryObservation(2, 200L),
            ),
            key = fresh,
            missingMask = 4,
            observedAt = 100L,
            retentionMillis = 60L,
            maxEntries = 10,
        )

        assertEquals(setOf(fresh), result.keys)
    }

    @Test
    fun recoveryObservationsFromDifferentChannelsRemainIndependent() {
        val channelZero = ImageTransferPacketHandlerImpl.RecoveryObservationKey(
            address = "radio-A",
            channel = 0,
            senderNode = 123L,
            imageId = 456L,
            imageCrc32 = 789L,
            fragmentCount = 4,
            round = 1,
        )
        val channelOne = channelZero.copy(channel = 1)
        val result = updateRecoveryObservations(
            previous = mapOf(channelZero to ImageTransferPacketHandlerImpl.RecoveryObservation(0b0001, 90L)),
            key = channelOne,
            missingMask = 0b0100,
            observedAt = 100L,
            retentionMillis = 60_000L,
            maxEntries = 10,
        )

        assertEquals(2, result.size)
        assertEquals(0b0001, result.getValue(channelZero).missingMask)
        assertEquals(0b0100, result.getValue(channelOne).missingMask)
    }

    @Test
    fun repeatedRecoveryObservationUnionsMasks() {
        val key = ImageTransferPacketHandlerImpl.RecoveryObservationKey(
            address = "radio-A",
            channel = 0,            senderNode = 123L,
            imageId = 456L,
            imageCrc32 = 789L,
            fragmentCount = 4,
            round = 1,
        )
        val result = updateRecoveryObservations(
            previous = mapOf(key to ImageTransferPacketHandlerImpl.RecoveryObservation(0b0001, 90L)),
            key = key,
            missingMask = 0b0100,
            observedAt = 100L,
            retentionMillis = 60_000L,
            maxEntries = 10,
        )

        assertEquals(0b0101, result.getValue(key).missingMask)
        assertEquals(100L, result.getValue(key).observedAt)
    }

    @Test
    fun onlyExplicitNegativeReceiptsReleaseRecoveryFragmentReservations() {
        assertTrue(isImageRecoveryFragmentRetryable(QueueReceipt.Rejected))
        assertTrue(isImageRecoveryFragmentRetryable(QueueReceipt.NotDispatched))
        assertFalse(isImageRecoveryFragmentRetryable(QueueReceipt.Accepted))
        assertFalse(isImageRecoveryFragmentRetryable(QueueReceipt.Unconfirmed))
    }

    @Test
    fun onlyExplicitNegativeReceiptsReleaseIncomingRecoveryRequestReservations() {
        assertTrue(isImageRecoveryRequestRetryable(QueueReceipt.Rejected))
        assertTrue(isImageRecoveryRequestRetryable(QueueReceipt.NotDispatched))
        assertFalse(isImageRecoveryRequestRetryable(QueueReceipt.Accepted))
        assertFalse(isImageRecoveryRequestRetryable(QueueReceipt.Unconfirmed))
    }

}
