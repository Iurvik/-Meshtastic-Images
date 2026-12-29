package org.meshtastic.feature.messaging.images

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

internal actual fun rgbaToImageBitmap(width: Int, height: Int, pixels: ByteArray): ImageBitmap {
    require(width > 0 && height > 0 && pixels.size == width * height * 4)
    val argb = IntArray(width * height)
    for (index in argb.indices) {
        val offset = index * 4
        val red = pixels[offset].toInt() and 0xFF
        val green = pixels[offset + 1].toInt() and 0xFF
        val blue = pixels[offset + 2].toInt() and 0xFF
        val alpha = pixels[offset + 3].toInt() and 0xFF
        argb[index] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }
    return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
