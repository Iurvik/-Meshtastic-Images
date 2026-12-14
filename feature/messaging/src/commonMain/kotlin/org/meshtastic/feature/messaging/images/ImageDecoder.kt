
package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import org.meshtastic.core.common.util.CommonUri

@Composable
expect fun rememberImageDecoder(): suspend (CommonUri) -> IntArray
