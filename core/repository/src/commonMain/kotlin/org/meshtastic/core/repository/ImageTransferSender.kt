/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.repository

import kotlinx.coroutines.CoroutineScope

/** Starts the durable, single-worker image-fragment outbox for the lifetime of the mesh service. */
interface ImageTransferSender {
    fun start(scope: CoroutineScope)
}
