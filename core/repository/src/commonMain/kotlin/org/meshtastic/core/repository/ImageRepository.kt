/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.core.repository

import kotlinx.coroutines.flow.Flow
import org.meshtastic.core.model.ImageMessage
import org.meshtastic.core.model.ImageMessageMetadata

/**
 * Repository for storing and observing image messages separately from text messages.
 */
interface ImageRepository {

    /** Observes lightweight rows without loading image pixel data. */
    fun observeImageMetadata(contactKey: String): Flow<List<ImageMessageMetadata>>

    /** Legacy full-image stream; avoid using it for chat timeline observation. */
    fun observeImages(contactKey: String): Flow<List<ImageMessage>>

    suspend fun insert(image: ImageMessage): Long

    suspend fun getImage(imageId: Int, fromNum: Int): ImageMessage?

    /** Loads pixel data for one image row. */
    suspend fun getImageById(sourceId: Long, id: Long): ImageMessage?

    suspend fun delete(id: Long)

    suspend fun deleteForContact(contactKey: String)
}
