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
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.ui.component.preview.NodePreviewParameterProvider
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatTimelineTest {
    private val node = NodePreviewParameterProvider().minnieMouse

    private fun message(time: Long, uuid: Long = time) = Message(
        text = "test",
        time = "10:00",
        fromLocal = false,
        status = MessageStatus.RECEIVED,
        snr = null,
        rssi = null,
        hopsAway = 0,
        uuid = uuid,
        receivedTime = time,
        node = node,
        read = true,
        routingError = 0,
        packetId = uuid.toInt(),
        emojis = emptyList(),
        replyId = null,
    )

    private fun image(id: Long, time: Long) = ImageMessageMetadata(
        id = id,
        imageId = id.toInt(),
        contactKey = "0!12345678",
        fromNum = 1,
        toNum = 2,
        receivedTime = time,
        isOutgoing = false,
        width = 64,
        height = 64,
    )

    @Test
    fun sortsByReceiptTimeAndUsesStableTieBreakers() {
        val timeline = buildChatTimeline(
            messages = listOf(0 to message(100, 4), 1 to message(100, 2), 2 to message(200, 1)),
            images = listOf(image(3, 100), image(8, 100), image(1, 150)),
            refreshSucceeded = true,
            appendEndReached = true,
        )

        assertEquals(
            listOf("t:1", "i:1", "i:8", "i:3", "t:4", "t:2"),
            timeline.map {
                when (it) {
                    is ChatTimelineItem.Image -> "i:${it.metadata.id}"
                    is ChatTimelineItem.Text -> "t:${it.message.uuid}"
                }
            },
        )
    }


    @Test
    fun preservesSparsePagingIndicesAfterTimelineSortingAndImageInsertion() {
        val timeline = buildChatTimeline(
            messages = listOf(
                7 to message(100, 4),
                2 to message(100, 2),
                11 to message(200, 1),
            ),
            images = listOf(image(9, 150)),
            refreshSucceeded = true,
            appendEndReached = true,
        )

        assertEquals(
            listOf("t:1@11", "i:9", "t:4@7", "t:2@2"),
            timeline.map {
                when (it) {
                    is ChatTimelineItem.Image -> "i:${it.metadata.id}"
                    is ChatTimelineItem.Text -> "t:${it.message.uuid}@${it.pagingIndex}"
                }
            },
        )
    }

    @Test
    fun hidesImagesOlderThanOldestLoadedTextUntilAppendCompletes() {
        val timeline = buildChatTimeline(
            messages = listOf(0 to message(300), 1 to message(200)),
            images = listOf(image(1, 301), image(2, 200), image(3, 199), image(4, 100)),
            refreshSucceeded = true,
            appendEndReached = false,
        )

        assertEquals(listOf(1L, 2L), timeline.filterIsInstance<ChatTimelineItem.Image>().map { it.metadata.id })
    }

    @Test
    fun showsAllImagesWhenAppendBoundaryIsReached() {
        val timeline = buildChatTimeline(
            messages = listOf(0 to message(300)),
            images = listOf(image(1, 299), image(2, 100)),
            refreshSucceeded = true,
            appendEndReached = true,
        )

        assertEquals(listOf(1L, 2L), timeline.filterIsInstance<ChatTimelineItem.Image>().map { it.metadata.id })
    }

    @Test
    fun doesNotTreatEmptyLoadingOrFailedRefreshAsEmptyHistory() {
        val timeline = buildChatTimeline(
            messages = emptyList(),
            images = listOf(image(1, 100)),
            refreshSucceeded = false,
            appendEndReached = false,
        )
        assertEquals(emptyList(), timeline)
    }

    @Test
    fun failedRefreshDoesNotExposeImagesPastTheLoadedTextBoundary() {
        val timeline = buildChatTimeline(
            messages = listOf(0 to message(300), 1 to message(200)),
            images = listOf(image(1, 250), image(2, 100)),
            refreshSucceeded = false,
            appendEndReached = true,
        )
        assertEquals(listOf(1L), timeline.filterIsInstance<ChatTimelineItem.Image>().map { it.metadata.id })
    }

    @Test
    fun showsImagesForConfirmedEmptyTextHistoryOnlyAfterSuccessfulRefreshAndAppend() {
        val images = listOf(image(1, 100), image(2, 200))

        val incomplete = buildChatTimeline(
            messages = emptyList(),
            images = images,
            refreshSucceeded = true,
            appendEndReached = false,
        )
        assertEquals(emptyList(), incomplete)

        val complete = buildChatTimeline(
            messages = emptyList(),
            images = images,
            refreshSucceeded = true,
            appendEndReached = true,
        )
        assertEquals(listOf(2L, 1L), complete.filterIsInstance<ChatTimelineItem.Image>().map { it.metadata.id })
    }
}
