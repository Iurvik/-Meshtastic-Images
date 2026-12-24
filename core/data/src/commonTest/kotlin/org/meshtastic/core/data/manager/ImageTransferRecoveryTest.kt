package org.meshtastic.core.data.manager

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferRecoveryTest {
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
            senderNode = 123L,
            imageId = 456L,
            observedAt = 1_000L,
        )
        val once = addIncomingRecoverySchedule(emptySet(), key)
        val twice = addIncomingRecoverySchedule(once, key)

        assertEquals(setOf(key), once)
        assertEquals(once, twice)
    }

    @Test
    fun aNewFragmentTimestampGetsItsOwnRecoveryTimer() {
        val first = ImageTransferPacketHandlerImpl.IncomingRecoveryScheduleKey(
            address = "radio-A",
            senderNode = 123L,
            imageId = 456L,
            observedAt = 1_000L,
        )
        val nextFragment = first.copy(observedAt = 2_000L)

        val scheduled = addIncomingRecoverySchedule(addIncomingRecoverySchedule(emptySet(), first), nextFragment)

        assertEquals(setOf(first, nextFragment), scheduled)
    }

}
