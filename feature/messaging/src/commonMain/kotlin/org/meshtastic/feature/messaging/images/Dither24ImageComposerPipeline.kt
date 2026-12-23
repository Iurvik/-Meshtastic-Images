package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Decoder
import org.meshtastic.core.repository.images.Dither24RasterPipeline
import org.meshtastic.core.repository.images.Dither24Renderer
import org.meshtastic.core.repository.images.Dither24VectorPipeline

/** Selects the more compact representation and renders exactly what the receiver will reconstruct. */
object Dither24ImageComposerPipeline {
    enum class Mode { RASTER, VECTOR }

    data class Result(
        val mode: Mode,
        val packets: List<ByteArray>,
        val preview: Dither24Renderer.RgbaImage,
        val encodedBytes: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
    )

    fun encode(
        rgba: ByteArray,
        sourceWidth: Int,
        sourceHeight: Int,
        packetCount: Int = DEFAULT_PACKET_COUNT,
    ): Result {
        val raster = Dither24RasterPipeline.encode(
            rgba = rgba,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            packetCount = packetCount,
        )
        val vector = runCatching {
            Dither24VectorPipeline.encode(
                rgba = rgba,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                packetCount = packetCount,
            )
        }.getOrNull()

        // Prefer vector only when its packet set is materially smaller; raster retains photo detail.
        val useVector = vector != null &&
            vector.packets.sumOf { it.size } * VECTOR_SIZE_ADVANTAGE < raster.packets.sumOf { it.size }
        val packets: List<ByteArray>
        val preview: Dither24Renderer.RgbaImage
        val mode: Mode
        if (useVector) {
            val selectedVector = requireNotNull(vector)
            packets = selectedVector.packets
            preview = Dither24Renderer.render(Dither24Decoder.DecodedImage.Vector(selectedVector.image))
            mode = Mode.VECTOR
        } else {
            packets = raster.packets
            preview = Dither24Renderer.render(Dither24Decoder.DecodedImage.Raster(raster.image))
            mode = Mode.RASTER
        }
        return Result(
            mode = mode,
            packets = packets,
            preview = preview,
            encodedBytes = packets.sumOf { it.size },
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
        )
    }

    const val DEFAULT_PACKET_COUNT = 8
    private const val VECTOR_SIZE_ADVANTAGE = 1.15
}
