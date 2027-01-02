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
import org.jetbrains.skia.Image
import org.jetbrains.skia.SamplingMode
import org.meshtastic.core.common.di.graphAccessor
import org.meshtastic.core.common.util.CommonUri
import org.meshtastic.core.ui.di.CoreUiCommonAccessors

private const val MAX_DECODED_SIDE = 768
const val MAX_IMAGE_FILE_BYTES: Long = 20L * 1024L * 1024L

@Composable
actual fun rememberRgbaImageDecoder(): suspend (CommonUri) -> DecodedRgbaImage {
    val fileService = remember { graphAccessor<CoreUiCommonAccessors>().fileService }
    return remember(fileService) {
        { uri ->
            val encoded = withContext(Dispatchers.Default) {
                var bytes: ByteArray? = null
                val read = fileService.read(uri, MAX_IMAGE_FILE_BYTES) { source -> bytes = source.readByteArray() }
                check(read) { "Unable to read the selected image" }
                checkNotNull(bytes) { "The selected image was empty" }
            }
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Default) { decodeRgbaImage(encoded) }
        }
    }
}

suspend fun decodeRgbaImage(encoded: ByteArray): DecodedRgbaImage {
    currentCoroutineContext().ensureActive()
    require(encoded.isNotEmpty()) { "The selected image is empty" }
    require(encoded.size.toLong() <= MAX_IMAGE_FILE_BYTES) {
        "Selected image exceeds the maximum allowed size of $MAX_IMAGE_FILE_BYTES bytes"
    }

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
            val image = Image.makeFromEncoded(encoded)
            try {
                val bitmap = Bitmap()
                try {
                    check(bitmap.allocPixels(info)) { "Unable to allocate decoded image pixels" }
                    val destination = checkNotNull(bitmap.peekPixels()) {
                        "Unable to access decoded image pixels"
                    }
                    try {
                        check(image.scalePixels(destination, SamplingMode.LINEAR, false)) {
                            "Unable to scale decoded image pixels"
                        }
                    } finally {
                        destination.close()
                    }
                    currentCoroutineContext().ensureActive()
                    val pixels = checkNotNull(bitmap.readPixels()) { "Unable to read decoded image pixels" }
                    val oriented = orientRgbaPixels(pixels, width, height, codec.encodedOrigin.ordinal)
                    compositePremultipliedRgbaOnWhite(oriented.pixels)
                    return DecodedRgbaImage(oriented.width, oriented.height, oriented.pixels)
                } finally {
                    bitmap.close()
                }
            } finally {
                image.close()
            }
        } finally {
            codec.close()
        }
    } finally {
        data.close()
    }
}
