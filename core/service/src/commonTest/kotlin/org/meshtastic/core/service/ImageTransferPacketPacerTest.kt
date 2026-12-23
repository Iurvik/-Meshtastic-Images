package org.meshtastic.core.service

import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.repository.ImageTransferPacedDispatch
import kotlin.test.Test
import kotlin.test.assertEquals

class ImageTransferPacketPacerTest {
    @Test
    fun concurrentWorkersShareOneDispatchInterval() = runTest {
        val pacer = ImageTransferPacketPacerImpl { 10_000L }
        val dispatchTimes = mutableListOf<Long>()
        val first = async {
            pacer.withPacedDispatch {
                dispatchTimes += testScheduler.currentTime
                ImageTransferPacedDispatch("initial", admitted = true, dispatched = true)
            }
        }
        val second = async {
            pacer.withPacedDispatch {
                dispatchTimes += testScheduler.currentTime
                ImageTransferPacedDispatch("recovery", admitted = true, dispatched = true)
            }
        }

        runCurrent()
        assertEquals(listOf(0L), dispatchTimes)
        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals(listOf(0L), dispatchTimes)
        advanceTimeBy(1L)
        runCurrent()

        assertEquals(listOf(0L, 10_000L), dispatchTimes)
        assertEquals("initial", first.await().value)
        assertEquals("recovery", second.await().value)
    }

    @Test
    fun rejectedBeforeDispatchDoesNotStartTheNextPacingWindow() = runTest {
        val pacer = ImageTransferPacketPacerImpl { 10_000L }
        val times = mutableListOf<Long>()

        pacer.withPacedDispatch {
            times += testScheduler.currentTime
            ImageTransferPacedDispatch<Unit>(null, admitted = false, dispatched = false)
        }
        pacer.withPacedDispatch {
            times += testScheduler.currentTime
            ImageTransferPacedDispatch(Unit, admitted = true, dispatched = true)
        }

        assertEquals(listOf(0L, 0L), times)
    }
}
