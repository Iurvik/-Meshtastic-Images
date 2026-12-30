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

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import org.meshtastic.core.common.util.isSameLocalDay
import org.meshtastic.core.model.ContactKey
import org.meshtastic.core.model.ImageMessage
import org.meshtastic.core.model.ImageMessageMetadata
import org.meshtastic.core.model.Message
import org.meshtastic.core.model.Node
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.core.model.Reaction
import org.meshtastic.core.model.hasDisplayName
import org.meshtastic.core.ui.component.ListScrollbar
import org.meshtastic.feature.messaging.component.DateSeparator
import org.meshtastic.feature.messaging.component.MessageItem
import org.meshtastic.feature.messaging.component.MessageStatusDialog
import org.meshtastic.feature.messaging.component.ReactionDialog
import org.meshtastic.feature.messaging.component.UnreadMessagesDivider
import org.meshtastic.feature.messaging.images.ImageBitmapMemoryCache
import org.meshtastic.feature.messaging.images.rgbaToImageBitmap
import kotlin.math.abs

private const val HEX_RADIX = 16

/**
 * Messages merge into one visual group only when they are from the same sender AND close in time. The group header
 * carries the run's only timestamp, so a run must never span messages minutes apart from what the header shows.
 */
internal const val GROUPING_WINDOW_MILLIS = 10 * 60 * 1000L

/** Stable LazyColumn identity for an image row across database switches. */
internal fun imageTimelineItemKey(sourceId: Long, imageId: Long): String = "image:$sourceId:$imageId"

// Gap measured on displayTime (mesh time), not receivedTime: a backlog sync after being offline delivers hours of
// conversation with near-identical receipt times, which would otherwise collapse into one block under a single header.
internal fun isSameGroup(older: Message, newer: Message): Boolean = older.fromLocal == newer.fromLocal &&
    (newer.fromLocal || older.node.num == newer.node.num) &&
    abs(newer.displayTime - older.displayTime) <= GROUPING_WINDOW_MILLIS

internal data class MessageListHandlers(
    val onUnreadChanged: (Long, Long) -> Unit,
    val onSendReaction: (String, Int) -> Unit,
    val onClickChip: (Node) -> Unit,
    val onDeleteMessages: (List<Long>) -> Unit,
    /** Replaces a failed message with a fresh send of its text; the action decides whether sending is allowed. */
    val onResendMessage: (Message) -> Unit,
    val onReply: (Message?) -> Unit,
    val onTranslate: (Message) -> Unit = {},
    val onToggleTranslation: (Message) -> Unit = {},
)

internal data class MessageListPagedState(
    val nodes: List<Node>,
    val ourNode: Node?,
    val messages: LazyPagingItems<Message>,
    /** Metadata only; image bytes are fetched lazily by the visible image row. */
    val imageMetadata: List<ImageMessageMetadata> = emptyList(),
    val loadImageById: suspend (Long, Long) -> ImageMessage? = { _, _ -> null },
    val selectedIds: MutableState<Set<Long>>,
    val contactKey: String,
    val firstUnreadMessageUuid: Long? = null,
    val hasUnreadMessages: Boolean = false,
    val filteredCount: Int = 0,
    val showFiltered: Boolean = false,
    val filteringDisabled: Boolean = false,
    val searchQuery: String = "",
    val translationAvailable: Boolean = false,
    val showFullMessageTimestamps: Boolean = false,
    /** False for an archived conversation: existing reactions still render, but none can be added. */
    val canReact: Boolean = true,
    /** False for an archived conversation: its channel is gone, so nothing can be sent or resent into it. */
    val canSend: Boolean = true,
)

private fun MutableState<Set<Long>>.toggle(uuid: Long) {
    value =
        if (value.contains(uuid)) {
            value - uuid
        } else {
            value + uuid
        }
}

@Composable
internal fun MessageListPaged(
    state: MessageListPagedState,
    handlers: MessageListHandlers,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    quickEmojis: List<String> = emptyList(),
) {
    val haptics = LocalHapticFeedback.current
    val inSelectionMode by remember { derivedStateOf { state.selectedIds.value.isNotEmpty() } }

    // Optimization: Pre-calculate map for O(1) lookup in list items to avoid O(N) linear search during scrolling.
    val nodeMap = remember(state.nodes) { state.nodes.associateBy { it.num } }
    val isDirectMessageConversation =
        remember(state.contactKey) { ContactKey(state.contactKey).addressString != NodeAddress.ID_BROADCAST }

    var showStatusDialog by remember { mutableStateOf<Message?>(null) }
    showStatusDialog?.let { clicked ->
        // Read the live row so an ack landing while the dialog is open updates its status and relay.
        val message = state.messages.itemSnapshotList.items.firstOrNull { it.uuid == clicked.uuid } ?: clicked
        MessageStatusDialog(
            message = message,
            isDirectMessage = isDirectMessageConversation,
            relayNodeLabel = relayNodeLabel(message.relayNode, state.nodes, state.ourNode?.num),
            resendOption = message.isStatusRetryable(isDirectMessageConversation) && state.canSend,
            onResend = {
                handlers.onResendMessage(message)
                showStatusDialog = null
            },
            onDismiss = { showStatusDialog = null },
        )
    }

    val reactorNames =
        remember(state.nodes) { state.nodes.filter { it.hasDisplayName }.associate { it.user.id to it.displayName } }

    var showReactionDialog by remember { mutableStateOf<List<Reaction>?>(null) }
    showReactionDialog?.let { reactions ->
        ReactionDialog(
            reactions = reactions,
            myId = state.ourNode?.user?.id,
            reactorNames = reactorNames,
            resolveRelay = { relay -> relayNodeLabel(relay, state.nodes, state.ourNode?.num) },
            canReact = state.canReact,
            onDismiss = { showReactionDialog = null },
            onResend = { reaction ->
                handlers.onSendReaction(reaction.emoji, reaction.replyId)
                showReactionDialog = null
            },
        )
    }

    val coroutineScope = rememberCoroutineScope()

    // Build from the loaded snapshot only: indexing LazyPagingItems here would trigger page prefetch for every row.
    val snapshot = state.messages.itemSnapshotList
    val refreshState = state.messages.loadState.refresh
    val appendState = state.messages.loadState.append
    val timeline = remember(snapshot, state.imageMetadata, refreshState, appendState) {
        buildChatTimeline(
            messages = snapshot.indices.mapNotNull { index -> snapshot[index]?.let { index to it } },
            images = state.imageMetadata,
            refreshSucceeded = refreshState is LoadState.NotLoading,
            appendEndReached = appendState.endOfPaginationReached,
        )
    }

    // Disable auto-scroll when any dialog is open to prevent list jumping
    val hasDialogOpen = showStatusDialog != null || showReactionDialog != null

    // Unread tracking uses timeline indices; image rows occupy visual positions but are never marked as read.
    UpdateUnreadCountPaged(listState = listState, timeline = timeline, onUnreadChange = handlers.onUnreadChanged)

    // Auto-scroll to bottom when new text or image rows arrive.
    AutoScrollToBottomPaged(
        listState = listState,
        messageCount = state.messages.itemCount,
        timelineSize = timeline.size,
        hasUnreadMessages = state.hasUnreadMessages,
        hasDialogOpen = hasDialogOpen,
    )

    MessageListPagedContent(
        listState = listState,
        state = state,
        timeline = timeline,
        nodeMap = nodeMap,
        handlers = handlers,
        inSelectionMode = inSelectionMode,
        coroutineScope = coroutineScope,
        haptics = haptics,
        isDirectMessageConversation = isDirectMessageConversation,
        onShowStatusDialog = { showStatusDialog = it },
        onShowReactions = { showReactionDialog = it },
        modifier = modifier,
        quickEmojis = quickEmojis,
    )
}

@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
private fun MessageListPagedContent(
    listState: LazyListState,
    state: MessageListPagedState,
    timeline: List<ChatTimelineItem>,
    nodeMap: Map<Int, Node>,
    handlers: MessageListHandlers,
    inSelectionMode: Boolean,
    coroutineScope: CoroutineScope,
    haptics: HapticFeedback,
    isDirectMessageConversation: Boolean,
    onShowStatusDialog: (Message) -> Unit,
    onShowReactions: (List<Reaction>) -> Unit,
    modifier: Modifier = Modifier,
    quickEmojis: List<String>,
) {
    // The divider is anchored to the text row's position in the merged visual timeline.
    val unreadDividerIndex by remember(timeline, state.firstUnreadMessageUuid) {
        derivedStateOf {
            val uuid = state.firstUnreadMessageUuid ?: return@derivedStateOf null
            timeline.indexOfFirst { it is ChatTimelineItem.Text && it.message.uuid == uuid }
                .takeIf { it != -1 }
        }
    }

    // Disable animations during scroll to prevent jank/stutter
    val enableAnimations by remember { derivedStateOf { !listState.isScrollInProgress } }

    // One bar at a time, owned above the rows: a row cannot see a tap that lands on another row or on the space
    // between them, and two rows owning their own state could both be open at once.
    var openReactionBarFor by remember { mutableStateOf<Long?>(null) }

    // Back closes it too: it is transient UI, and leaving it open would make Back look unresponsive.
    val reactionBarBackState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = reactionBarBackState,
        isBackEnabled = openReactionBarFor != null,
        onBackCompleted = { openReactionBarFor = null },
    )

    Box(
        modifier =
        modifier.fillMaxSize().pointerInput(Unit) {
            // Only taps no row consumed reach here, so this closes on the background without stealing a tap meant
            // for a bubble or an emoji.
            detectTapGestures { openReactionBarFor = null }
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            reverseLayout = true,
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(
                count = timeline.size,
                key = { index ->
                    when (val item = timeline[index]) {
                        is ChatTimelineItem.Text -> "message:${item.message.uuid}"
                        is ChatTimelineItem.Image -> imageTimelineItemKey(item.metadata.sourceId, item.metadata.id)
                    }
                },
                contentType = { index ->
                    when (timeline[index]) {
                        is ChatTimelineItem.Text -> "message"
                        is ChatTimelineItem.Image -> "image"
                    }
                },
            ) { index ->
                val item = timeline[index]
                val previousItem = timeline.getOrNull(index + 1)
                val nextItem = timeline.getOrNull(index - 1)
                val itemModifier = if (enableAnimations) Modifier.animateItem() else Modifier
                val itemTime = timelineItemDisplayTime(item)
                val previousTime = previousItem?.let(::timelineItemDisplayTime)
                val startsNewDay = if (previousTime != null) {
                    !isSameLocalDay(previousTime, itemTime)
                } else {
                    state.messages.loadState.append.endOfPaginationReached
                }

                when (item) {
                    is ChatTimelineItem.Text -> {
                        // Access Paging only for the row being composed, preserving its normal prefetch behavior.
                        val message = state.messages[item.pagingIndex] ?: item.message
                        val previousMessage = (previousItem as? ChatTimelineItem.Text)?.message
                        val nextMessage = (nextItem as? ChatTimelineItem.Text)?.message
                        val hasSamePrev = previousMessage != null && isSameGroup(previousMessage, message)
                        val hasSameNext = nextMessage != null && isSameGroup(message, nextMessage)
                        val isFirstUnread = state.hasUnreadMessages && unreadDividerIndex == index

                        if (isFirstUnread || startsNewDay) {
                            Column(modifier = itemModifier) {
                                if (startsNewDay) DateSeparator(timestampMillis = message.displayTime)
                                if (isFirstUnread) UnreadMessagesDivider()
                                RenderPagedChatMessageRow(
                                    message = message,
                                    state = state,
                                    timeline = timeline,
                                    nodeMap = nodeMap,
                                    handlers = handlers,
                                    inSelectionMode = inSelectionMode,
                                    coroutineScope = coroutineScope,
                                    haptics = haptics,
                                    isDirectMessageConversation = isDirectMessageConversation,
                                    listState = listState,
                                    onShowStatusDialog = onShowStatusDialog,
                                    onShowReactions = onShowReactions,
                                    showUserName = !hasSamePrev,
                                    hasSamePrev = hasSamePrev,
                                    hasSameNext = hasSameNext,
                                    quickEmojis = quickEmojis,
                                    openReactionBarFor = openReactionBarFor,
                                    onOpenReactionBarChange = { openReactionBarFor = it },
                                )
                            }
                        } else {
                            RenderPagedChatMessageRow(
                                message = message,
                                state = state,
                                timeline = timeline,
                                nodeMap = nodeMap,
                                handlers = handlers,
                                inSelectionMode = inSelectionMode,
                                coroutineScope = coroutineScope,
                                haptics = haptics,
                                isDirectMessageConversation = isDirectMessageConversation,
                                listState = listState,
                                onShowStatusDialog = onShowStatusDialog,
                                onShowReactions = onShowReactions,
                                modifier = itemModifier,
                                showUserName = !hasSamePrev,
                                hasSamePrev = hasSamePrev,
                                hasSameNext = hasSameNext,
                                quickEmojis = quickEmojis,
                                openReactionBarFor = openReactionBarFor,
                                onOpenReactionBarChange = { openReactionBarFor = it },
                            )
                        }
                    }
                    is ChatTimelineItem.Image -> {
                        Column(modifier = itemModifier) {
                            if (startsNewDay) DateSeparator(timestampMillis = itemTime)
                            RenderTimelineImageMetadata(item.metadata, state.loadImageById)
                        }
                    }
                }
            }

            // Loading indicator at the end (top when reversed) when loading more items
            state.messages.apply {
                when {
                    loadState.append is LoadState.Loading -> {
                        item(key = "append_loading", contentType = "loading") {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                    }
                }
            }
        }
        ListScrollbar(listState)
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun RenderPagedChatMessageRow(
    message: Message,
    state: MessageListPagedState,
    timeline: List<ChatTimelineItem>,
    nodeMap: Map<Int, Node>,
    handlers: MessageListHandlers,
    inSelectionMode: Boolean,
    coroutineScope: CoroutineScope,
    haptics: HapticFeedback,
    isDirectMessageConversation: Boolean,
    listState: LazyListState,
    onShowStatusDialog: (Message) -> Unit,
    onShowReactions: (List<Reaction>) -> Unit,
    modifier: Modifier = Modifier,
    showUserName: Boolean,
    hasSamePrev: Boolean,
    hasSameNext: Boolean,
    openReactionBarFor: Long?,
    onOpenReactionBarChange: (Long?) -> Unit,
    quickEmojis: List<String>,
) {
    val ourNode = state.ourNode ?: return
    val selected by
        remember(message.uuid, state.selectedIds.value) {
            derivedStateOf { state.selectedIds.value.contains(message.uuid) }
        }
    val node = nodeMap[message.node.num] ?: message.node

    // Resolve an @mention token ("!<hex>" = numeric node id) back to its node for live name + tap-to-open.
    val resolveMention: (String) -> Node? =
        remember(nodeMap) { { id -> id.removePrefix("!").toLongOrNull(HEX_RADIX)?.toInt()?.let { nodeMap[it] } } }
    val resolveRelay: (Int?) -> String? =
        remember(state.nodes, ourNode.num) { { relay -> relayNodeLabel(relay, state.nodes, ourNode.num) } }

    MessageItem(
        modifier = modifier,
        node = node,
        ourNode = ourNode,
        message = message,
        selected = selected,
        inSelectionMode = inSelectionMode,
        quickReactionsOpen = openReactionBarFor == message.uuid,
        onQuickReactionsOpenChange = { open -> onOpenReactionBarChange(if (open) message.uuid else null) },
        // A tap that closes another row's bar is spent doing just that, the same way the owning row swallows it.
        onClick = {
            when {
                openReactionBarFor != null -> onOpenReactionBarChange(null)
                inSelectionMode -> state.selectedIds.toggle(message.uuid)
            }
        },
        onLongClick = {
            if (inSelectionMode) {
                state.selectedIds.toggle(message.uuid)
            }
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        },
        onSelect = { state.selectedIds.toggle(message.uuid) },
        onDelete = { handlers.onDeleteMessages(listOf(message.uuid)) },
        onClickChip = handlers.onClickChip,
        resolveMention = resolveMention,
        onStatusClick = { onShowStatusDialog(message) },
        onReply = { handlers.onReply(message) },
        emojis = message.emojis,
        showUserName = showUserName,
        showFullMessageTimestamp = state.showFullMessageTimestamps,
        sendReaction = { emoji ->
            val hasReacted =
                message.emojis.any { reaction ->
                    (
                        reaction.user.id == ourNode.user.id ||
                            reaction.user.id == org.meshtastic.core.model.NodeAddress.ID_LOCAL
                        ) && reaction.emoji == emoji
                }
            if (!hasReacted) {
                handlers.onSendReaction(emoji, message.packetId)
            }
        },
        onShowReactions = { onShowReactions(message.emojis) },
        onNavigateToOriginalMessage = {
            coroutineScope.launch {
                // Reply targets are visual positions now; map only loaded text rows into the merged timeline.
                val targetIndex = timeline.indexOfFirst { item ->
                    item is ChatTimelineItem.Text && item.message.packetId == message.replyId
                }.takeIf { it != -1 }

                if (targetIndex != null) {
                    listState.animateScrollToItem(index = targetIndex)
                }
            }
        },
        hasSamePrev = hasSamePrev,
        hasSameNext = hasSameNext,
        quickEmojis = quickEmojis,
        canReact = state.canReact,
        canReply = state.canSend,
        searchQuery = state.searchQuery,
        translationAvailable = state.translationAvailable,
        isDirectMessage = isDirectMessageConversation,
        resolveRelay = resolveRelay,
        onTranslate = { handlers.onTranslate(message) },
        onToggleTranslation = { handlers.onToggleTranslation(message) },
    )
}

@Suppress("CyclomaticComplexMethod")
@Composable
private fun AutoScrollToBottomPaged(
    listState: LazyListState,
    messageCount: Int,
    timelineSize: Int,
    hasUnreadMessages: Boolean,
    hasDialogOpen: Boolean = false,
    itemThreshold: Int = 3,
) = with(listState) {
    // Cache whether we were at the bottom - only update when not actively scrolling
    // This prevents stuttering while still tracking position for auto-scroll
    var cachedAtBottom by remember { mutableStateOf(true) }

    val isCurrentlyAtBottom by
        remember(hasUnreadMessages, hasDialogOpen) {
            derivedStateOf {
                if (hasDialogOpen) {
                    false
                } else {
                    val isAtBottom =
                        firstVisibleItemIndex == 0 &&
                            firstVisibleItemScrollOffset <= UnreadUiDefaults.AUTO_SCROLL_BOTTOM_OFFSET_TOLERANCE
                    val isNearBottom = firstVisibleItemIndex <= itemThreshold
                    isAtBottom || (!hasUnreadMessages && isNearBottom)
                }
            }
        }

    // Update cached position only when scroll is idle to prevent stuttering
    LaunchedEffect(isScrollInProgress) {
        if (!isScrollInProgress) {
            cachedAtBottom = isCurrentlyAtBottom
        }
    }

    // Consolidated scroll logic to prevent race conditions
    // Fixes issue where multiple scroll operations could trigger simultaneously
    // by unifying all scroll triggers into a single LaunchedEffect
    LaunchedEffect(messageCount, timelineSize) {
        // Use cached position (captured when scroll was idle) to decide if we should auto-scroll
        // This prevents race conditions where new rows render before we check position
        if (cachedAtBottom && timelineSize > 0) {
            scrollToItem(0)
            // Update cache immediately after scrolling
            cachedAtBottom = true
        }
    }
}

private fun findFirstVisibleUnreadMessage(timeline: List<ChatTimelineItem>, visibleIndex: Int): Message? =
    (visibleIndex.coerceAtLeast(0) until timeline.size).firstNotNullOfOrNull { index ->
        (timeline[index] as? ChatTimelineItem.Text)?.message?.takeIf { !it.read && !it.fromLocal }
    }

private fun findLastUnreadMessageIndex(timeline: List<ChatTimelineItem>): Int? =
    timeline.indexOfLast { item ->
        item is ChatTimelineItem.Text && !item.message.read && !item.message.fromLocal
    }.takeIf { it >= 0 }

private fun timelineItemDisplayTime(item: ChatTimelineItem): Long = when (item) {
    is ChatTimelineItem.Text -> item.message.displayTime
    is ChatTimelineItem.Image -> item.metadata.receivedTime
}

/**
 * Loads an image for one timeline identity. The effect is cancelled when the database source or image changes.
 * Updated callbacks prevent callback identity changes from restarting an otherwise valid load.
 */
@Composable
internal fun <T> LoadTimelineImage(
    sourceId: Long,
    imageId: Long,
    load: suspend (Long, Long) -> T?,
    onLoaded: (T) -> Unit,
    onFailed: () -> Unit,
) {
    val currentOnLoaded by rememberUpdatedState(onLoaded)
    val currentOnFailed by rememberUpdatedState(onFailed)

    LaunchedEffect(sourceId, imageId, load) {
        try {
            val result = load(sourceId, imageId)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (result == null) currentOnFailed() else currentOnLoaded(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            currentOnFailed()
        }
    }
}

@Composable
private fun RenderTimelineImageMetadata(
    metadata: ImageMessageMetadata,
    loadImageById: suspend (Long, Long) -> ImageMessage?,
) {
    var bitmap by remember(metadata.sourceId, metadata.id) {
        mutableStateOf<ImageBitmap?>(ImageBitmapMemoryCache.get(metadata.sourceId, metadata.id))
    }
    var loadFailed by remember(metadata.sourceId, metadata.id) { mutableStateOf(false) }

    if (bitmap == null && !loadFailed) {
        LoadTimelineImage(
            sourceId = metadata.sourceId,
            imageId = metadata.id,
            load = loadImageById,
            onLoaded = { image ->
                if (image.width > 0 && image.height > 0 &&
                    image.imageData.size == image.width * image.height * 4
                ) {
                    val decoded = try {
                        rgbaToImageBitmap(image.width, image.height, image.imageData)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (decoded != null) {
                        ImageBitmapMemoryCache.put(metadata.sourceId, metadata.id, decoded)
                        bitmap = decoded
                    } else {
                        loadFailed = true
                    }
                } else {
                    loadFailed = true
                }
            },
            onFailed = { loadFailed = true },
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            when {
                bitmap != null -> Image(
                    bitmap = requireNotNull(bitmap),
                    contentDescription = if (metadata.isOutgoing) "Sent image" else "Received image",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().aspectRatio(
                        metadata.width.toFloat() / metadata.height.toFloat(),
                    ).heightIn(max = 480.dp),
                )
                loadFailed -> Text(
                    text = "Image unavailable",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(12.dp),
                )
                else -> Box(
                    modifier = Modifier.fillMaxWidth().aspectRatio(
                        metadata.width.toFloat() / metadata.height.toFloat(),
                    ).heightIn(max = 480.dp),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            }
            Text(
                text = if (metadata.isOutgoing) "Sent image" else "Received image",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun UpdateUnreadCountPaged(
    listState: LazyListState,
    timeline: List<ChatTimelineItem>,
    onUnreadChange: (Long, Long) -> Unit,
) {
    val currentOnUnreadChange by rememberUpdatedState(onUnreadChange)
    var isResumed by remember { mutableStateOf(false) }

    // Track lifecycle state changes
    LifecycleResumeEffect(Unit) {
        isResumed = true
        onPauseOrDispose { isResumed = false }
    }

    // Restart when the merged timeline's remote text rows change; image rows do not count as unread messages.
    val remoteMessageCount by remember(timeline) {
        derivedStateOf {
            timeline.count { item -> item is ChatTimelineItem.Text && !item.message.fromLocal }
        }
    }

    // Mark messages as read after debounce period
    // Handles both scrolling cases and when all unread messages are visible without scrolling
    // Effect restarts when isResumed changes, so returning from background will restart the debounce
    LaunchedEffect(remoteMessageCount, listState, isResumed) {
        snapshotFlow {
            // Emit when scroll stops OR when at initial position (covers no-scroll case)
            // Include isResumed in the snapshot so lifecycle changes trigger new emissions
            if (listState.isScrollInProgress || !isResumed) {
                null // Scrolling in progress or not resumed, don't emit
            } else {
                listState.firstVisibleItemIndex // Emit current position when not scrolling and resumed
            }
        }
            .debounce(timeoutMillis = UnreadUiDefaults.SCROLL_DEBOUNCE_MILLIS)
            .collectLatest { index ->
                // Only mark messages as read if we have a valid index (screen is visible and not scrolling)
                if (index != null) {
                    val lastUnreadIndex = findLastUnreadMessageIndex(timeline)
                    // If we're at/past the oldest unread, mark the first visible unread message
                    // Since newer messages have HIGHER timestamps, marking a newer message's timestamp
                    // will batch-mark all older messages via SQL: WHERE received_time <= timestamp
                    if (lastUnreadIndex != null && index <= lastUnreadIndex) {
                        val firstVisibleUnread = findFirstVisibleUnreadMessage(timeline, index)
                        firstVisibleUnread?.let { currentOnUnreadChange(it.uuid, it.receivedTime) }
                    }
                }
            }
    }
}
