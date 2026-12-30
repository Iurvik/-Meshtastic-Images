package org.meshtastic.feature.messaging.images

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Small process-wide LRU for decoded timeline images.
 *
 * The cache is byte-bounded rather than entry-bounded because image dimensions may vary.
 */
internal object ImageBitmapMemoryCache {
    private data class Key(val sourceId: Long, val imageId: Long)
    private data class Entry(val bitmap: ImageBitmap, val byteSize: Long)

    private const val MAX_BYTES = 16L * 1024L * 1024L
    private val entries = linkedMapOf<Key, Entry>()
    private var currentBytes = 0L

    fun get(sourceId: Long, id: Long): ImageBitmap? {
        val key = Key(sourceId, id)
        val entry = entries.remove(key) ?: return null
        entries[key] = entry
        return entry.bitmap
    }

    fun put(sourceId: Long, id: Long, bitmap: ImageBitmap) {
        val byteSize = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        if (byteSize <= 0L || byteSize > MAX_BYTES) return
        val key = Key(sourceId, id)
        entries.remove(key)?.let { currentBytes -= it.byteSize }
        entries[key] = Entry(bitmap, byteSize)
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
