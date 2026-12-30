package org.meshtastic.feature.messaging.images

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorInfo
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

internal actual fun rgbaToImageBitmap(width: Int, height: Int, pixels: ByteArray): ImageBitmap {
    require(width > 0 && height > 0 && pixels.size == width * height * 4)
    val info = ImageInfo(ColorInfo(ColorType.RGBA_8888, ColorAlphaType.OPAQUE, null), width, height)
    val bitmap = Bitmap()
    check(bitmap.installPixels(info, pixels, width * 4)) { "Unable to install RGBA image pixels" }
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}
