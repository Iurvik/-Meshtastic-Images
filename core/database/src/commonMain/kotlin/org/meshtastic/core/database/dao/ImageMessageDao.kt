/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.model.ImageMessageMetadata

@Dao
interface ImageMessageDao {

    @Insert
    suspend fun insert(image: ImageMessageEntity): Long

    @Query("SELECT * FROM image_message ORDER BY received_time ASC, id ASC")
    suspend fun getAllSnapshot(): List<ImageMessageEntity>

    @Query(
        "SELECT id, image_id AS imageId, contact_key AS contactKey, " +
            "from_num AS fromNum, to_num AS toNum, received_time AS receivedTime, " +
            "is_outgoing AS isOutgoing, width, height, 0 AS sourceId " +
            "FROM image_message WHERE contact_key = :contactKey " +
            "ORDER BY received_time ASC, id ASC",
    )
    fun observeImageMetadata(contactKey: String): Flow<List<ImageMessageMetadata>>

    @Query(
        "SELECT * FROM image_message " +
            "WHERE contact_key = :contactKey " +
            "ORDER BY received_time ASC, id ASC",
    )
    fun observeImages(contactKey: String): Flow<List<ImageMessageEntity>>

    @Query(
        "SELECT * FROM image_message " +
            "WHERE image_id = :imageId AND from_num = :fromNum " +
            "LIMIT 1",
    )
    suspend fun getImage(
        imageId: Int,
        fromNum: Int,
    ): ImageMessageEntity?

    @Query("SELECT * FROM image_message WHERE id = :id LIMIT 1")
    suspend fun getImageById(id: Long): ImageMessageEntity?

    @Query("DELETE FROM image_message WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM image_message WHERE contact_key = :contactKey")
    suspend fun deleteForContact(contactKey: String)
}
