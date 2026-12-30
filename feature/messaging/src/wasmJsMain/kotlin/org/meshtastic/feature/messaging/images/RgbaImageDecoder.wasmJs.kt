package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import org.meshtastic.core.common.util.CommonUri

/**
 * Image picking/decoding is not implemented by the web file-launcher in this application.
 * Keep the WASM target linkable and fail explicitly if a URI is ever passed here.
 */
@Composable
actual fun rememberRgbaImageDecoder(): suspend (CommonUri) -> DecodedRgbaImage = {
    throw UnsupportedOperationException("Selecting and decoding images is not supported on the web target")
}
