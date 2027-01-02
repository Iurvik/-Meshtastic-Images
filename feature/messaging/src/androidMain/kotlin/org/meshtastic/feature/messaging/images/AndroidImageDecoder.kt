package org.meshtastic.feature.messaging.images

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Intent
import android.content.pm.PackageManager
import android.media.ExifInterface
import android.net.Uri
import android.os.Process
import android.util.Log
import com.eygraber.uri.toAndroidUri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.withContext
import org.meshtastic.core.common.util.CommonUri
import org.meshtastic.core.common.util.ioDispatcher

internal object AndroidImageDecoder {
    private const val MAX_DECODED_SIDE = 768
    private const val MAX_IMAGE_FILE_BYTES = 20L * 1024L * 1024L
    private const val TAG = "AndroidImageDecoder"

    suspend fun decodeRgba(
        context: Context,
        uri: CommonUri,
    ): DecodedRgbaImage = withContext(ioDispatcher) {
        val androidUri = uri.toAndroidUri()
        val encoded = readSelectedImage(context, androidUri)
        val encodedOrigin = ByteArrayInputStream(encoded).use(::readEncodedOrigin)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Invalid image")
        }

        val (targetWidth, targetHeight) = decodedImageSize(bounds.outWidth, bounds.outHeight, MAX_DECODED_SIDE)
        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > MAX_DECODED_SIDE * 2) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decodedBitmap = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
            ?: throw IOException("Cannot decode selected image")
        val bitmap = if (decodedBitmap.width != targetWidth || decodedBitmap.height != targetHeight) {
            Bitmap.createScaledBitmap(decodedBitmap, targetWidth, targetHeight, true)
        } else {
            decodedBitmap
        }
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
            val oriented = orientRgbaPixels(rgba, bitmap.width, bitmap.height, encodedOrigin)
            DecodedRgbaImage(oriented.width, oriented.height, oriented.pixels)
        } finally {
            if (bitmap !== decodedBitmap) bitmap.recycle()
            decodedBitmap.recycle()
        }
    }

    private fun readSelectedImage(context: Context, uri: Uri): ByteArray =
        openSelectedImage(context, uri, "read").use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var totalBytes = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                totalBytes += count
                if (totalBytes > MAX_IMAGE_FILE_BYTES) {
                    throw IOException("Selected image exceeds the maximum allowed size of $MAX_IMAGE_FILE_BYTES bytes")
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }

    internal fun readEncodedOrigin(input: InputStream): Int =
        runCatching {
            val orientation = ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            encodedOriginFromExifOrientation(orientation)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun openSelectedImage(context: Context, uri: Uri, stage: String): InputStream {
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
}
