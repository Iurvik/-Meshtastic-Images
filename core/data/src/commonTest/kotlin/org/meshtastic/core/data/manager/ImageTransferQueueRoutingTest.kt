package org.meshtastic.core.data.manager

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.meshtastic.core.repository.RadioSessionContext

class ImageTransferQueueRoutingTest {

    @Test
    fun queueSessionGuardRejectsDeviceSwitchAndRevocation() {
        val captured = RadioSessionContext(generation = 4L, address = "radio-a")
        val replacement = RadioSessionContext(generation = 5L, address = "radio-b")

        assertTrue(isImageTransferQueueSessionCurrent(captured, captured, sessionActive = true))
        assertFalse(isImageTransferQueueSessionCurrent(captured, replacement, sessionActive = true))
        assertFalse(isImageTransferQueueSessionCurrent(captured, captured, sessionActive = false))
        assertFalse(isImageTransferQueueSessionCurrent(captured, null, sessionActive = false))
    }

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
