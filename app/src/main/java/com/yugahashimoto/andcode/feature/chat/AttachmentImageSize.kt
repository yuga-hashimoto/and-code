package com.yugahashimoto.andcode.feature.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Size limits for an image the user attaches from the gallery, the clipboard or the camera (#693).
 *
 * The image is decoded and sent as JPEG, so these bound what the model receives. A cap on the long
 * edge alone made long screenshots unreadable (a 1080x10000 capture came out at 135x1250), so the
 * main limit is the pixel count, which keeps text legible while the bitmap stays near 16 MB in
 * memory and the encoded image well under the providers' per-image limits. The long edge is also
 * kept under 8000 px, which some providers reject.
 */
internal object AttachmentImageSize {
    const val MAX_PIXELS = 4_000_000L
    const val MAX_DIMENSION = 7_680

    /** The power-of-two `inSampleSize` that brings a [width] x [height] image within both limits. */
    fun sampleSize(
        width: Int,
        height: Int,
    ): Int {
        require(width > 0 && height > 0) { "no image size: ${width}x$height" }
        var sample = 1
        while (width.toLong() / sample * (height.toLong() / sample) > MAX_PIXELS ||
            width / sample > MAX_DIMENSION ||
            height / sample > MAX_DIMENSION
        ) {
            sample *= 2
        }
        return sample
    }
}

private const val CAMERA_DIR = "camera-captures"

/**
 * A new empty file for the camera app to write a full-size photo into, and the content URI that
 * lets it do so. The caller deletes the file once the photo is attached.
 */
internal fun newCameraCapture(context: Context): Pair<File, Uri> {
    val directory = File(context.cacheDir, CAMERA_DIR).apply { check(mkdirs() || isDirectory) { "Cannot create camera directory" } }
    val file = File(directory, "photo-${System.currentTimeMillis()}.jpg")
    check(file.createNewFile() || file.isFile) { "Cannot create camera file" }
    return file to FileProvider.getUriForFile(context, "${context.packageName}.files", file)
}

/**
 * A copy of [bitmap] no larger than [COMPOSER_PREVIEW_MAX_DIMENSION] on either side, for the
 * composer thumbnail, so an attached image is not kept in memory at its full attachment size.
 */
internal fun composerPreviewOf(bitmap: Bitmap): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= COMPOSER_PREVIEW_MAX_DIMENSION) return bitmap
    val scale = COMPOSER_PREVIEW_MAX_DIMENSION.toFloat() / longest
    val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
    val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(bitmap, width, height, true)
}
