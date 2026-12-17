package org.meshtastic.core.model

/**
 * An image message stored separately from text messages.
 */
data class ImageMessage(
    val id: Long = 0,
    val imageId: Int,
    val contactKey: String,
    val fromNum: Int,
    val toNum: Int,
    val receivedTime: Long,
    val isOutgoing: Boolean,
    val width: Int = 96,
    val height: Int = 64,
    val imageData: ByteArray,
)
