package org.meshtastic.core.model

/**
 * Lightweight image row metadata. Pixel bytes are intentionally fetched separately by [id].
 */
data class ImageMessageMetadata(
    val id: Long,
    val imageId: Int,
    val contactKey: String,
    val fromNum: Int,
    val toNum: Int,
    val receivedTime: Long,
    val isOutgoing: Boolean,
    val width: Int,
    val height: Int,
    /** Identity of the source database; local Room IDs are unique only within this source. */
    val sourceId: Long = 0L,
)
