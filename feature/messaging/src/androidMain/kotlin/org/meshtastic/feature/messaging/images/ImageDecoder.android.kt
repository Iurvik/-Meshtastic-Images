package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import org.meshtastic.core.common.util.CommonUri

@Composable
actual fun rememberImageDecoder(): suspend (CommonUri) -> IntArray {
    val context = LocalContext.current

    return remember(context) {
        { uri: CommonUri ->
            AndroidImageDecoder.decode(context, uri)
        }
    }
}
