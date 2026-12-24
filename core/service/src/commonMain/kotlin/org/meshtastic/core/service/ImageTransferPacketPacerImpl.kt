package org.meshtastic.core.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.meshtastic.core.repository.ImageTransferPacketPacer
import org.meshtastic.core.repository.ImageTransferPacedDispatch
import kotlin.random.Random

/** One app-wide gate: no two image-transfer workers can dispatch packets inside the same pacing window. */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ImageTransferPacketPacerImpl(
    private val intervalMillis: () -> Long = {
        Random.nextLong(MIN_PACKET_INTERVAL_MILLIS, MAX_PACKET_INTERVAL_MILLIS + 1)
    },
) : ImageTransferPacketPacer {
    private val mutex = Mutex()
    private var hasDispatched = false

    override suspend fun <T> withPacedDispatch(
        dispatch: suspend () -> ImageTransferPacedDispatch<T>,
    ): ImageTransferPacedDispatch<T> = mutex.withLock {
        if (hasDispatched) delay(intervalMillis())
        try {
            val result = dispatch()
            if (result.dispatched) hasDispatched = true
            result
        } catch (failure: Throwable) {
            // Cancellation or failure after a dispatch attempt is ambiguous: the packet may already
            // have left the host queue. Keep the global pacing window rather than risking a burst.
            hasDispatched = true
            throw failure
        }
    }

    private companion object {
        const val MIN_PACKET_INTERVAL_MILLIS = 5_000L
        const val MAX_PACKET_INTERVAL_MILLIS = 15_000L
    }
}
