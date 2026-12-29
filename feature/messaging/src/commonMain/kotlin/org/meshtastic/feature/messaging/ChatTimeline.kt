/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.feature.messaging

import org.meshtastic.core.model.ImageMessageMetadata
import org.meshtastic.core.model.Message

/**
 * A row in the unified chat timeline. [sortTime] is always local receipt time, never mesh/display time.
 */
internal sealed interface ChatTimelineItem {
    val sortTime: Long

    data class Text(val pagingIndex: Int, val message: Message) : ChatTimelineItem {
        override val sortTime: Long get() = message.receivedTime
    }

    data class Image(val metadata: ImageMessageMetadata) : ChatTimelineItem {
        override val sortTime: Long get() = metadata.receivedTime
    }
}

/**
 * Merges the currently loaded text page with image metadata without changing the Paging stream.
 *
 * Older images stay hidden until paging has loaded text down to their time range. If the text history is truly empty,
 * images are shown only after a successful refresh and the append boundary confirms that no text rows remain.
 */
internal fun buildChatTimeline(
    messages: List<Pair<Int, Message>>,
    images: List<ImageMessageMetadata>,
    refreshSucceeded: Boolean,
    appendEndReached: Boolean,
): List<ChatTimelineItem> {
    val visibleImages =
        when {
            refreshSucceeded && appendEndReached -> images
            messages.isEmpty() -> emptyList()
            else -> {
                val oldestLoadedMessageTime = messages.minOf { it.second.receivedTime }
                images.filter { it.receivedTime >= oldestLoadedMessageTime }
            }
        }

    return buildList(messages.size + visibleImages.size) {
        messages.forEach { (pagingIndex, message) -> add(ChatTimelineItem.Text(pagingIndex, message)) }
        visibleImages.forEach { add(ChatTimelineItem.Image(it)) }
    }.sortedWith(
        compareByDescending<ChatTimelineItem> { it.sortTime }
            .thenBy { if (it is ChatTimelineItem.Image) 0 else 1 }
            .thenByDescending {
                when (it) {
                    is ChatTimelineItem.Image -> it.metadata.id
                    is ChatTimelineItem.Text -> it.message.uuid
                }
            },
    )
}
