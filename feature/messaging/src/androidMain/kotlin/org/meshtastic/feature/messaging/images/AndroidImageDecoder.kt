package org.meshtastic.feature.messaging.images

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import com.eygraber.uri.toAndroidUri
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext
import org.meshtastic.core.common.util.CommonUri
import org.meshtastic.core.common.util.ioDispatcher

internal object AndroidImageDecoder {
    const val IMAGE_WIDTH = 96
    const val IMAGE_HEIGHT = 64
    private const val MAX_DECODED_SIDE = 768
    private const val TAG = "AndroidImageDecoder"

    suspend fun decodeRgba(
        context: Context,
        uri: CommonUri,
    ): DecodedRgbaImage = withContext(ioDispatcher) {
        val androidUri = uri.toAndroidUri()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openSelectedImage(context, androidUri, "bounds").use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Invalid image")
        }

        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_DECODED_SIDE) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = openSelectedImage(context, androidUri, "pixels").use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: throw IOException("Cannot decode selected image")
        try {
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val rgba = ByteArray(argb.size * 4)
            for (index in argb.indices) {
                val pixel = argb[index]
                val alpha = (pixel ushr 24) and 0xFF
                val inverseAlpha = 255 - alpha
                val offset = index * 4
                rgba[offset] = ((((pixel ushr 16) and 0xFF) * alpha + 255 * inverseAlpha + 127) / 255).toByte()
                rgba[offset + 1] = ((((pixel ushr 8) and 0xFF) * alpha + 255 * inverseAlpha + 127) / 255).toByte()
                rgba[offset + 2] = (((pixel and 0xFF) * alpha + 255 * inverseAlpha + 127) / 255).toByte()
                rgba[offset + 3] = 0xFF.toByte()
            }
            DecodedRgbaImage(bitmap.width, bitmap.height, rgba)
        } finally {
            bitmap.recycle()
        }
    }

    private fun openSelectedImage(context: Context, uri: android.net.Uri, stage: String): InputStream {
        val resolver = context.contentResolver
        val hasReadGrant = context.checkUriPermission(uri, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
        val diagnostic = "stage=$stage scheme=${uri.scheme} authority=${uri.authority} readGrant=$hasReadGrant mimeType=$mimeType"
        return try {
            resolver.openInputStream(uri)?.also { Log.i(TAG, "Opened selected image: $diagnostic") }
                ?: throw IOException("ContentResolver returned null ($diagnostic)")
        } catch (exception: Exception) {
            Log.e(TAG, "Failed to open selected image: $diagnostic", exception)
            if (exception is IOException && exception.message?.contains(diagnostic) == true) throw exception
            throw IOException("Cannot open selected image ($diagnostic): ${exception.message}", exception)
        }
    }

    suspend fun decode(
        context: Context,
        uri: CommonUri,
    ): IntArray = withContext(ioDispatcher) {
        val androidUri = uri.toAndroidUri()

        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }

        val boundsStream = context.contentResolver.openInputStream(androidUri)
            ?: throw IOException("Cannot open selected image")

        boundsStream.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Invalid image")
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateSampleSize(
                bounds.outWidth,
                bounds.outHeight,
            )
        }

        val imageStream = context.contentResolver.openInputStream(androidUri)
            ?: throw IOException("Cannot open selected image")

        val source = imageStream.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: throw IOException("Cannot decode selected image")

        try {
            val targetRatio = IMAGE_WIDTH.toFloat() / IMAGE_HEIGHT
            val sourceRatio = source.width.toFloat() / source.height

            val cropWidth: Int
            val cropHeight: Int
            val cropX: Int
            val cropY: Int

            if (sourceRatio > targetRatio) {
                cropHeight = source.height
                cropWidth = (source.height * targetRatio).roundToInt()
                cropX = (source.width - cropWidth) / 2
                cropY = 0
            } else {
                cropWidth = source.width
                cropHeight = (source.width / targetRatio).roundToInt()
                cropX = 0
                cropY = (source.height - cropHeight) / 2
            }

            val cropped = Bitmap.createBitmap(
                source,
                cropX,
                cropY,
                cropWidth,
                cropHeight,
            )

            try {
                val scaled = Bitmap.createScaledBitmap(
                    cropped,
                    IMAGE_WIDTH,
                    IMAGE_HEIGHT,
                    true,
                )

                try {
                    val argb = IntArray(IMAGE_WIDTH * IMAGE_HEIGHT)

                    scaled.getPixels(
                        argb,
                        0,
                        IMAGE_WIDTH,
                        0,
                        0,
                        IMAGE_WIDTH,
                        IMAGE_HEIGHT,
                    )

                    IntArray(argb.size) { index ->
                        val pixel = argb[index]
                        val alpha = (pixel ushr 24) and 0xFF

                        val red = (
                            ((pixel ushr 16) and 0xFF) * alpha +
                                255 * (255 - alpha) + 127
                            ) / 255

                        val green = (
                            ((pixel ushr 8) and 0xFF) * alpha +
                                255 * (255 - alpha) + 127
                            ) / 255

                        val blue = (
                            (pixel and 0xFF) * alpha +
                                255 * (255 - alpha) + 127
                            ) / 255

                        (299 * red + 587 * green + 114 * blue + 500) / 1000
                    }
                } finally {
                    if (scaled !== cropped && scaled !== source) {
                        scaled.recycle()
                    }
                }
            } finally {
                if (cropped !== source) {
                    cropped.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }

    private fun calculateSampleSize(
        width: Int,
        height: Int,
    ): Int {
        var sampleSize = 1

        while (
            width / (sampleSize * 2) >= IMAGE_WIDTH &&
            height / (sampleSize * 2) >= IMAGE_HEIGHT
        ) {
            sampleSize *= 2
        }

        return sampleSize
    }
}
