/*
 * Copyright (c) 2026 Meshtastic LLC
 * Licensed under the GNU General Public License v3.0 or later.
 */
package org.meshtastic.core.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index

/** Durable recovery-request deduplication for one receiver of an outgoing image transfer. */
@Entity(
    tableName = "image_transfer_recovery_request",
    primaryKeys = ["sender_node", "image_id", "requester_node", "round"],
    foreignKeys = [
        ForeignKey(
            entity = ImageTransferEntity::class,
            parentColumns = ["sender_node", "image_id"],
            childColumns = ["sender_node", "image_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["sender_node", "image_id"])],
)
data class ImageTransferRecoveryRequestEntity(
    @ColumnInfo(name = "sender_node") val senderNode: Long,
    @ColumnInfo(name = "image_id") val imageId: Long,
    @ColumnInfo(name = "requester_node") val requesterNode: Long,
    @ColumnInfo(name = "round") val round: Int,
    @ColumnInfo(name = "requested_mask") val requestedMask: Int,
    @ColumnInfo(name = "dispatched_mask", defaultValue = "0") val dispatchedMask: Int = 0,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
