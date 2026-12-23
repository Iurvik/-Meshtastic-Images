/*
 * Copyright (c) 2026 Meshtastic LLC
 * Licensed under the GNU General Public License v3.0 or later.
 */
package org.meshtastic.core.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.meshtastic.sdk.QueueReceipt

/** Retries transient persistence failures. Cancellation is never swallowed. */
internal suspend fun <T> retryImageTransferPersistence(
    retryDelayMillis: Long = 1_000L,
    operation: suspend () -> T,
): T {
    require(retryDelayMillis >= 0)
    while (true) {
        try {
            return operation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            delay(retryDelayMillis)
        }
    }
}

/** Only explicit negative SDK receipts make a fragment safe to enqueue again. */
internal fun isImageFragmentRetryable(receipt: QueueReceipt): Boolean =
    receipt == QueueReceipt.Rejected || receipt == QueueReceipt.NotDispatched
