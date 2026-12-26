/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.meshtastic.core.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index

/**
 * Durable state for one v1 image transfer. The sender node plus image ID is the protocol identity.
 *
 * For incoming transfers [senderNode] is the remote node; for outgoing transfers it is this device's node number.
 */
@Entity(
    tableName = "image_transfer",
    primaryKeys = ["sender_node", "image_id"],
    indices = [
        Index(value = ["updated_at"]),
        Index(value = ["is_outgoing", "state"]),
    ],
)
data class ImageTransferEntity(
    @ColumnInfo(name = "sender_node")
    val senderNode: Long,

    @ColumnInfo(name = "image_id")
    val imageId: Long,

    @ColumnInfo(name = "fragment_count")
    val fragmentCount: Int,

    @ColumnInfo(name = "encoded_size")
    val encodedSize: Int,

    @ColumnInfo(name = "image_crc32")
    val imageCrc32: Long,

    @ColumnInfo(name = "is_outgoing")
    val isOutgoing: Boolean,

    @ColumnInfo(name = "contact_key")
    val contactKey: String,

    @ColumnInfo(name = "created_at")
    val createdAt: Long,

    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,

    @ColumnInfo(name = "last_fragment_at")
    val lastFragmentAt: Long,

    @ColumnInfo(name = "last_initial_dispatch_at")
    val lastInitialDispatchAt: Long? = null,

    @ColumnInfo(name = "recovery_round")
    val recoveryRound: Int = 0,

    @ColumnInfo(name = "requested_mask")
    val requestedMask: Int = 0,

    @ColumnInfo(name = "state")
    val state: String = STATE_IN_PROGRESS,
) {
    companion object {
        const val STATE_IN_PROGRESS = "IN_PROGRESS"
        const val STATE_COMPLETE = "COMPLETE"
        const val STATE_EXPIRED = "EXPIRED"
        const val STATE_CONFLICT = "CONFLICT"
    }
}

/** One immutable original/received protocol fragment belonging to an [ImageTransferEntity]. */
@Entity(
    tableName = "image_transfer_fragment",
    primaryKeys = ["sender_node", "image_id", "fragment_index"],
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
data class ImageTransferFragmentEntity(
    @ColumnInfo(name = "sender_node")
    val senderNode: Long,

    @ColumnInfo(name = "image_id")
    val imageId: Long,

    @ColumnInfo(name = "fragment_index")
    val fragmentIndex: Int,

    @ColumnInfo(name = "fragment_data")
    val fragmentData: ByteArray,

    /** PENDING, DISPATCHING, DISPATCHED, RECEIVED, or REJECTED. */
    @ColumnInfo(name = "status")
    val status: String,

    @ColumnInfo(name = "dispatched_at")
    val dispatchedAt: Long? = null,

    @ColumnInfo(name = "queue_receipt")
    val queueReceipt: String? = null,

    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int = 0,

    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_DISPATCHING = "DISPATCHING"
        const val STATUS_DISPATCHED = "DISPATCHED"
        const val STATUS_RECEIVED = "RECEIVED"
        const val STATUS_REJECTED = "REJECTED"
    }
}
