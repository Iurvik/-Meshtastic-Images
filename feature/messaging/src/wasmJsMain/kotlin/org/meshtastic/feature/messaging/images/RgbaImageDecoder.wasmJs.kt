package org.meshtastic.feature.messaging.images

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorInfo
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.ImageInfo
import org.meshtastic.core.common.di.graphAccessor
import org.meshtastic.core.common.util.CommonUri
import org.meshtastic.core.ui.di.CoreUiCommonAccessors

private const val MAX_DECODED_SIDE = 768

@Composable
actual fun rememberRgbaImageDecoder(): suspend (CommonUri) -> DecodedRgbaImage {
    val fileService = remember { graphAccessor<CoreUiCommonAccessors>().fileService }
    return remember(fileService) {
        { uri ->
            val encoded = withContext(Dispatchers.Default) {
                var bytes: ByteArray? = null
                val read = fileService.read(uri) { source -> bytes = source.readByteArray() }
                check(read) { "Unable to read the selected image" }
                checkNotNull(bytes) { "The selected image was empty" }
            }
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Default) { decodeRgba(encoded) }
        }
    }
}

internal suspend fun decodeRgba(encoded: ByteArray): DecodedRgbaImage {
    currentCoroutineContext().ensureActive()
    require(encoded.isNotEmpty()) { "The selected image is empty" }

    val data = Data.makeFromBytes(encoded)
    try {
        val codec = Codec.makeFromData(data)
        try {
            val sourceWidth = codec.width
            val sourceHeight = codec.height
            require(sourceWidth > 0 && sourceHeight > 0) { "Invalid image dimensions" }

            val (width, height) = decodedImageSize(sourceWidth, sourceHeight, MAX_DECODED_SIDE)
            val info = ImageInfo(
                ColorInfo(ColorType.RGBA_8888, ColorAlphaType.PREMUL, null),
                width,
                height,
            )
            val bitmap = Bitmap()
            try {
                check(bitmap.allocPixels(info)) { "Unable to allocate decoded image pixels" }
                codec.readPixels(bitmap)
                currentCoroutineContext().ensureActive()
                val pixels = checkNotNull(bitmap.readPixels()) { "Unable to read decoded image pixels" }
                compositePremultipliedRgbaOnWhite(pixels)
                return DecodedRgbaImage(width, height, pixels)
            } finally {
                bitmap.close()
            }
        } finally {
            codec.close()
        }
    } finally {
        data.close()
    }
}
