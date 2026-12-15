
package org.meshtastic.core.database.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey

/**
 * A received or sent image stored separately from text messages.
 */
@Entity(
    tableName = "image_message",
    indices = [
        Index(value = ["contact_key", "received_time"]),
        Index(value = ["image_id", "from_num"]),
    ],
)
data class ImageMessageEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "image_id")
    val imageId: Int,

    @ColumnInfo(name = "contact_key")
    val contactKey: String,

    @ColumnInfo(name = "from_num")
    val fromNum: Int,

    @ColumnInfo(name = "to_num")
    val toNum: Int,

    @ColumnInfo(name = "received_time")
    val receivedTime: Long,

    @ColumnInfo(name = "is_outgoing")
    val isOutgoing: Boolean,

    @ColumnInfo(name = "width")
    val width: Int = 96,

    @ColumnInfo(name = "height")
    val height: Int = 64,

    @ColumnInfo(name = "image_data")
    val imageData: ByteArray,
)
