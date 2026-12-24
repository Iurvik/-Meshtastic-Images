package org.meshtastic.core.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.repository.ImageTransferPacedDispatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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

    @Test
    fun cancellationDuringDispatchAttemptStillStartsThePacingWindow() = runTest {
        val pacer = ImageTransferPacketPacerImpl { 10_000L }
        assertFailsWith<CancellationException> {
            pacer.withPacedDispatch<String> {
                // Models cancellation while awaiting a dispatch result after the SDK accepted the packet.
                throw CancellationException("radio session stopped")
            }
        }

        val dispatchTimes = mutableListOf<Long>()
        val next = async {
            pacer.withPacedDispatch {
                dispatchTimes += testScheduler.currentTime
                ImageTransferPacedDispatch("next", admitted = true, dispatched = true)
            }
        }
        runCurrent()
        assertEquals(emptyList<Long>(), dispatchTimes)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf(10_000L), dispatchTimes)
        assertEquals("next", next.await().value)
    }
}
