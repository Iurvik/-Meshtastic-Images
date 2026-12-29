/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package org.meshtastic.core.database.dao

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.database.MeshtasticDatabase
import org.meshtastic.core.database.entity.ImageMessageEntity
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

abstract class CommonImageMessageDaoTest {
    private var database: MeshtasticDatabase? = null

    @AfterTest
    fun closeDb() {
        database?.close()
        database = null
    }

    @Test
    fun metadataObservationOmitsPixelBlobAndHasStableOrdering() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageMessageDao()

        val older = dao.insert(
            ImageMessageEntity(
                imageId = 10,
                contactKey = "chat-a",
                fromNum = 1,
                toNum = 2,
                receivedTime = 100L,
                isOutgoing = false,
                width = 96,
                height = 64,
                imageData = byteArrayOf(1, 2, 3, 4),
            ),
        )
        val newer = dao.insert(
            ImageMessageEntity(
                imageId = 11,
                contactKey = "chat-a",
                fromNum = 1,
                toNum = 2,
                receivedTime = 200L,
                isOutgoing = false,
                width = 32,
                height = 24,
                imageData = byteArrayOf(5, 6, 7, 8),
            ),
        )
        dao.insert(
            ImageMessageEntity(
                imageId = 12,
                contactKey = "chat-b",
                fromNum = 3,
                toNum = 4,
                receivedTime = 150L,
                isOutgoing = false,
                imageData = byteArrayOf(9),
            ),
        )

        val metadata = dao.observeImageMetadata("chat-a").first()

        assertEquals(listOf(older, newer), metadata.map { it.id })
        assertEquals(listOf(10, 11), metadata.map { it.imageId })
        assertEquals(listOf(100L, 200L), metadata.map { it.receivedTime })
        assertEquals(96, metadata.first().width)
        assertEquals(64, metadata.first().height)
        assertEquals(32, metadata.last().width)
        assertEquals(24, metadata.last().height)
    }

    @Test
    fun pixelDataCanBeFetchedByStableRowId() = runTest {
        val db = getInMemoryDatabaseBuilder().build()
        database = db
        val dao = db.imageMessageDao()
        val bytes = byteArrayOf(3, 1, 4, 1, 5)

        val id = dao.insert(
            ImageMessageEntity(
                imageId = 77,
                contactKey = "chat-a",
                fromNum = 9,
                toNum = 10,
                receivedTime = 500L,
                isOutgoing = false,
                imageData = bytes,
            ),
        )

        val loaded = assertNotNull(dao.getImageById(id))
        assertEquals(id, loaded.id)
        assertEquals(bytes.toList(), loaded.imageData.toList())
        assertNull(dao.getImageById(id + 1))
    }
}
