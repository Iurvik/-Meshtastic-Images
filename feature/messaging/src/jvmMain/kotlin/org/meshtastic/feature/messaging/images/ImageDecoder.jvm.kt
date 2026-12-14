package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import org.meshtastic.core.common.util.CommonUri

@Composable
actual fun rememberImageDecoder(): suspend (CommonUri) -> IntArray {
    return {
        throw UnsupportedOperationException(
            "Image decoding is only available on Android",
        )
    }
}
