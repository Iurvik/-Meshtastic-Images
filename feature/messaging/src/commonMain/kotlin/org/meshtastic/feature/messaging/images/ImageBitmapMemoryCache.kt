package org.meshtastic.feature.messaging.images

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Small process-wide LRU for decoded timeline images.
 *
 * The cache is byte-bounded rather than entry-bounded because image dimensions may vary.
 */
internal object ImageBitmapMemoryCache {
    private data class Entry(val bitmap: ImageBitmap, val byteSize: Long)

    private const val MAX_BYTES = 16L * 1024L * 1024L
    private val entries = linkedMapOf<Long, Entry>()
    private var currentBytes = 0L

    fun get(id: Long): ImageBitmap? {
        val entry = entries.remove(id) ?: return null
        entries[id] = entry
        return entry.bitmap
    }

    fun put(id: Long, bitmap: ImageBitmap) {
        val byteSize = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        if (byteSize <= 0L || byteSize > MAX_BYTES) return
        entries.remove(id)?.let { currentBytes -= it.byteSize }
        entries[id] = Entry(bitmap, byteSize)
        currentBytes += byteSize
        while (currentBytes > MAX_BYTES && entries.isNotEmpty()) {
            val eldestKey = entries.keys.first()
            currentBytes -= entries.remove(eldestKey)!!.byteSize
        }
    }

    internal fun clear() {
        entries.clear()
        currentBytes = 0L
    }

    internal fun sizeBytes(): Long = currentBytes
}
