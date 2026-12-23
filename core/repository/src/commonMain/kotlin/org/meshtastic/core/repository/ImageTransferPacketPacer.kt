package org.meshtastic.core.repository

/** Result of one image-packet dispatch attempt performed under the shared packet pacer. */
data class ImageTransferPacedDispatch<T>(
    val value: T?,
    val admitted: Boolean,
    val dispatched: Boolean,
)

/** Serializes initial fragments, recovery requests and retransmissions through one pacing gate. */
interface ImageTransferPacketPacer {
    suspend fun <T> withPacedDispatch(
        dispatch: suspend () -> ImageTransferPacedDispatch<T>,
    ): ImageTransferPacedDispatch<T>
}
