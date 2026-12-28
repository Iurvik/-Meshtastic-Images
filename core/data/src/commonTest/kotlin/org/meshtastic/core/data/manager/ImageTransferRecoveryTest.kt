package org.meshtastic.core.data.manager

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.meshtastic.sdk.QueueReceipt

class ImageTransferRecoveryTest {
    @Test
    fun staleSessionRecoveryHintCanBeRemovedWithoutAffectingReplacement() {
        val key = IncomingRecoveryHintKey("radio-A", 7L, 123L, 456L)
        val oldHint = IncomingRecoveryHint(key, 4, 512, 99L, "2^all")
        val replacement = oldHint.copy(key = key.copy(sessionGeneration = 8L))
        val pending = kotlinx.coroutines.flow.MutableStateFlow(mapOf(key to replacement))

        removeIncomingRecoveryHintIfUnchanged(pending, oldHint)
        assertEquals(mapOf(key to replacement), pending.value)

        removeIncomingRecoveryHintIfUnchanged(pending, replacement)
        assertTrue(pending.value.isEmpty())
    }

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
