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

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class MessageListImageIdentityTest {

    @Test
    fun imageRowIsRecreatedWhenDatabaseSourceChangesWithSameImageId() = runComposeUiTest {
        var sourceId by mutableStateOf(1L)

        setContent {
            LazyColumn {
                item(key = imageTimelineItemKey(sourceId, imageId = 7L)) {
                    // A row-local value models state retained by a reused LazyColumn slot.
                    val initialSourceId = remember { sourceId }
                    Text("source:$initialSourceId")
                }
            }
        }

        onNodeWithText("source:1").assertIsDisplayed()

        runOnIdle { sourceId = 2L }
        waitForIdle()

        onNodeWithText("source:2").assertIsDisplayed()
        onNodeWithText("source:1").assertDoesNotExist()
    }
    @Test
    fun changingDatabaseSourceCancelsOldLoadAndOnlyPublishesNewResult() = runComposeUiTest {
        val startedOldLoad = CompletableDeferred<Unit>()
        val cancelledOldLoad = CompletableDeferred<Unit>()
        val loader: suspend (Long, Long) -> String = { sourceId, _ ->
            if (sourceId == 1L) {
                startedOldLoad.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelledOldLoad.complete(Unit)
                }
            } else {
                "loaded:$sourceId"
            }
        }
        var sourceId by mutableStateOf(1L)

        setContent {
            LazyColumn {
                item(key = imageTimelineItemKey(sourceId, imageId = 7L)) {
                    var result by remember { mutableStateOf("loading") }
                    LoadTimelineImage(
                        sourceId = sourceId,
                        imageId = 7L,
                        load = loader,
                        onLoaded = { result = it },
                        onFailed = { result = "failed" },
                    )
                    Text(result)
                }
            }
        }

        waitUntil(timeoutMillis = 5_000) { startedOldLoad.isCompleted }
        runOnIdle { sourceId = 2L }
        waitUntil(timeoutMillis = 5_000) {
            cancelledOldLoad.isCompleted && onAllNodesWithText("loaded:2").fetchSemanticsNodes().isNotEmpty()
        }

        onNodeWithText("loaded:2").assertIsDisplayed()
        onNodeWithText("loading").assertDoesNotExist()
        onNodeWithText("failed").assertDoesNotExist()
    }

}
