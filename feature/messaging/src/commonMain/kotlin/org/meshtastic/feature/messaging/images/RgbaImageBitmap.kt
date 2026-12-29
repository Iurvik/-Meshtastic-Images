package org.meshtastic.feature.messaging.images

import androidx.compose.ui.graphics.ImageBitmap

/** Converts validated row-major opaque RGBA pixels to a platform-backed Compose bitmap. */
internal expect fun rgbaToImageBitmap(width: Int, height: Int, pixels: ByteArray): ImageBitmap
