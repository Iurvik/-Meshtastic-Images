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
package org.meshtastic.core.data.repository

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.ImageMessage
import org.meshtastic.core.model.ImageMessageMetadata
import org.meshtastic.core.repository.ImageRepository

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageRepositoryImpl(
    private val dbManager: DatabaseProvider,
    private val dispatchers: CoroutineDispatchers,
) : ImageRepository {

    override fun observeImageMetadata(contactKey: String): Flow<List<ImageMessageMetadata>> =
        dbManager.observeCurrentDbWithIdentity("ImageRepository.observeImageMetadata") { db, sourceId ->
            db.imageMessageDao().observeImageMetadata(contactKey).map { rows ->
                rows.map { it.copy(sourceId = sourceId) }
            }
        }.map { (_, rows) -> rows }

    override fun observeImages(contactKey: String): Flow<List<ImageMessage>> =
        dbManager
            .observeCurrentDb("ImageRepository.observeImages") { db ->
                db.imageMessageDao().observeImages(contactKey)
            }
            .map { images -> images.map { it.toModel() } }

    override suspend fun insert(image: ImageMessage): Long =
        withContext(dispatchers.io + NonCancellable) {
            checkNotNull(
                dbManager.withDb {
                    it.imageMessageDao().insert(image.toEntity())
                },
            )
        }

    override suspend fun getImage(imageId: Int, fromNum: Int): ImageMessage? =
        dbManager
            .withReadDb { it.imageMessageDao().getImage(imageId, fromNum) }
            ?.toModel()

    override suspend fun getImageById(sourceId: Long, id: Long): ImageMessage? =
        dbManager
            .withReadDbIfCurrent(sourceId) { it.imageMessageDao().getImageById(id) }
            ?.toModel()

    override suspend fun delete(id: Long) {
        withContext(dispatchers.io + NonCancellable) {
            dbManager.withDb { it.imageMessageDao().delete(id) }
        }
    }

    override suspend fun deleteForContact(contactKey: String) {
        withContext(dispatchers.io + NonCancellable) {
            dbManager.withDb { it.imageMessageDao().deleteForContact(contactKey) }
        }
    }

    private fun ImageMessageEntity.toModel() = ImageMessage(
        id = id,
        imageId = imageId,
        contactKey = contactKey,
        fromNum = fromNum,
        toNum = toNum,
        receivedTime = receivedTime,
        isOutgoing = isOutgoing,
        width = width,
        height = height,
        imageData = imageData,
    )

    private fun ImageMessage.toEntity() = ImageMessageEntity(
        id = id,
        imageId = imageId,
        contactKey = contactKey,
        fromNum = fromNum,
        toNum = toNum,
        receivedTime = receivedTime,
        isOutgoing = isOutgoing,
        width = width,
        height = height,
        imageData = imageData,
    )
}
