package com.sam6fa50.protocam.take

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Publishes a take's sidecar files to `Documents/ProtoCam/`, named after the
 * video (`<take>.json`, `<take>_frames.csv`, …). Movies/ only accepts video
 * types, so the sidecars cannot sit beside the MP4; Documents/ is reachable
 * over USB (MTP) and `adb pull /sdcard/Documents/ProtoCam`.
 */
internal object TakeFiles {
    val RELATIVE_PATH = "${Environment.DIRECTORY_DOCUMENTS}/ProtoCam"

    /** Copies [source] (or writes [text]) to a new Documents entry; returns its URI. */
    fun publish(context: Context, displayName: String, mime: String, source: File? = null, text: String? = null): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, values)) { "MediaStore rejected $displayName" }
        try {
            requireNotNull(resolver.openOutputStream(uri)) { "Unable to open $displayName" }.use { out ->
                when {
                    source != null -> source.inputStream().use { it.copyTo(out, 1 shl 16) }
                    text != null -> out.write(text.toByteArray(Charsets.UTF_8))
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
        return uri
    }
}
