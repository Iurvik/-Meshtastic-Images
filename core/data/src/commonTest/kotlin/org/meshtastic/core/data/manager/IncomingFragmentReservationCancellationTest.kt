/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.data.manager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IncomingFragmentReservationCancellationTest {
    @Test
    fun cancellationReleasesPendingFragmentReservation() = runTest {
        val pending = MutableStateFlow<Set<IncomingFragmentPersistenceKey>>(emptySet())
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

        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, key))
        val started = CompletableDeferred<Unit>()
        val job = launch {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                releaseIncomingFragmentPersistence(pending, key)
            }
        }

        started.await()
        job.cancelAndJoin()

        assertEquals(emptySet(), pending.value)
        assertEquals(IncomingFragmentAdmission.RESERVED, reserveIncomingFragmentPersistence(pending, key))
    }
}
