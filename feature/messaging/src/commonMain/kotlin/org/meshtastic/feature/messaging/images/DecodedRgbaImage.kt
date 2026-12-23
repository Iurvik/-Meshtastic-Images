package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import org.meshtastic.core.common.util.CommonUri

/** Full-colour, row-major RGBA image decoded from a user-selected local image. */
data class DecodedRgbaImage(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
) {
    init {
        require(width > 0 && height > 0)
        require(pixels.size == width * height * 4)
    }
}

@Composable
expect fun rememberRgbaImageDecoder(): suspend (CommonUri) -> DecodedRgbaImage
