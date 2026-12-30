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
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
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
}
