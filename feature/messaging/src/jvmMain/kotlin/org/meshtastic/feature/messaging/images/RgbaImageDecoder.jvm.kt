package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import org.meshtastic.core.common.util.CommonUri

@Composable
actual fun rememberRgbaImageDecoder(): suspend (CommonUri) -> DecodedRgbaImage = {
    throw UnsupportedOperationException("Image decoding is only available on Android")
}
