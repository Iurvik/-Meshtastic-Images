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
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferIncomingPersistenceTest {
    @Test
    fun transientDatabaseFailureIsRetriedUntilWriteSucceeds() = runTest {
        var attempts = 0

        val result = retryIncomingImagePersistence(retryDelayMillis = 0) {
            attempts++
            if (attempts < 3) error("temporary database outage")
            "saved"
        }

        assertEquals("saved", result)
        assertEquals(3, attempts)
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
}
