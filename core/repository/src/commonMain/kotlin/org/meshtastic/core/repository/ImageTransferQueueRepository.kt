/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.repository

/** Persists a complete outgoing image and its original codec fragments before the sender worker can dispatch it. */
interface ImageTransferQueueRepository {
    /** @return The durable protocol image ID. */
    suspend fun enqueue(contactKey: String, encodedFragments: List<ByteArray>): Long
}
