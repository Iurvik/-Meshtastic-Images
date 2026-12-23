/*
 * Copyright (c) 2026 Meshtastic LLC
 * Licensed under the GNU General Public License v3.0 or later.
 */
package org.meshtastic.core.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.meshtastic.sdk.QueueReceipt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferSenderReliabilityTest {
    @Test
    fun onlyExplicitNegativeReceiptsPermitFragmentRetry() {
        assertEquals(true, isImageFragmentRetryable(QueueReceipt.Rejected))
        assertEquals(true, isImageFragmentRetryable(QueueReceipt.NotDispatched))
        assertEquals(false, isImageFragmentRetryable(QueueReceipt.Unconfirmed))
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
}
