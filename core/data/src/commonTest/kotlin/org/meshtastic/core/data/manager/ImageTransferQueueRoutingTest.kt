package org.meshtastic.core.data.manager

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageTransferQueueRoutingTest {
    @Test
    fun broadcastConversationRetainsItsChannel() {
        assertEquals(3, imageTransferChannel("3^all"))
    }

    @Test
    fun directConversationIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            imageTransferChannel("!a1b2c3d4")
        }
    }

    @Test
    fun retiredConversationIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            imageTransferChannel("~retired-token^all")
        }
    }

    @Test
    fun outOfRangeChannelIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            imageTransferChannel("8^all")
        }
    }
}
