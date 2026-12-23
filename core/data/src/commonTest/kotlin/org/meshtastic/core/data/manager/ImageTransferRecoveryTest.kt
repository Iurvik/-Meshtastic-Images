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
}
