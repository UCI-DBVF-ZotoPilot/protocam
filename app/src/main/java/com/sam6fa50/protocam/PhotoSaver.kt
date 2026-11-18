package com.sam6fa50.protocam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

/**
 * Persists a preview/output-frame snapshot through scoped MediaStore storage.
 * Pixels are rotated upright before encoding, so the JPEG needs no EXIF
 * orientation and its stored width/height are the displayed dimensions.
 */
internal class PhotoSaver(private val context: Context) {
    data class Saved(val uri: Uri, val width: Int, val height: Int, val name: String)

    /** Consumes (recycles) [bitmap]. [fileTag] names the source and output modes. */
    fun save(bitmap: Bitmap, rotationDegrees: Int, fileTag: String): Saved {
        val upright = if (rotationDegrees % 360 != 0) {
            Bitmap.createBitmap(
                bitmap,
                0,
                0,
                bitmap.width,
                bitmap.height,
                Matrix().apply { postRotate(rotationDegrees.toFloat()) },
                true
            ).also { rotated -> if (rotated !== bitmap) bitmap.recycle() }
        } else {
            bitmap
        }
        val name = MediaNames.fileName(fileTag, "jpg")
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/ProtoCam"
            )
            put(MediaStore.Images.Media.WIDTH, upright.width)
            put(MediaStore.Images.Media.HEIGHT, upright.height)
            put(MediaStore.Images.Media.ORIENTATION, 0)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = requireNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ) { "MediaStore rejected the photo entry" }

        try {
            resolver.openOutputStream(uri, "w").use { output ->
                requireNotNull(output) { "Unable to open the MediaStore photo" }
                check(upright.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                    "JPEG compression failed"
                }
            }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null
            )
            return Saved(uri, upright.width, upright.height, name)
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        } finally {
            upright.recycle()
        }
    }
}
