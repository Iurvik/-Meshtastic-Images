/*
 * Copyright (c) 2026 Meshtastic LLC
 * Licensed under the GNU General Public License v3.0 or later.
 */
package org.meshtastic.core.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes image-send persistence in the service lifetime rather than a radio-session lifetime.
 *
 * A radio session may be revoked while Room is temporarily unavailable. The pending write must continue without
 * holding up radio teardown, and a replacement session must wait for that write before reading PENDING fragments.
 */
internal class ImageTransferPersistenceQueue(private val serviceScope: CoroutineScope) {
    private val mutex = Mutex()

    suspend fun enqueue(operation: suspend () -> Unit) {
        withContextNonCancellable {
            serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                mutex.withLock {
                    retryImageTransferPersistence(operation = operation)
                }
            }
        }
    }

    suspend fun awaitIdle() {
        mutex.withLock { }
    }

    private suspend fun withContextNonCancellable(block: suspend () -> Unit) {
        kotlinx.coroutines.withContext(NonCancellable) { block() }
    }
}
