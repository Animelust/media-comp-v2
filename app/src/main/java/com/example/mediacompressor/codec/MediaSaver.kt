package com.example.mediacompressor.codec

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

object MediaSaver {
    /**
     * Saves into Downloads/Compressed. The Downloads collection is used for everything because
     * MediaStore's Images collection rejects MIME types it doesn't know (e.g. image/jxl).
     */
    fun saveToDownloads(context: Context, file: File, displayName: String, mime: String): Uri {
        val cr = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Compressed")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create output file in Downloads")
        try {
            val output = checkNotNull(cr.openOutputStream(uri, "w")) {
                "Could not open output file in Downloads"
            }
            output.use { stream -> file.inputStream().use { it.copyTo(stream) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            check(cr.update(uri, values, null, null) > 0) {
                "Could not finalize output file in Downloads"
            }
        } catch (t: Throwable) {
            runCatching { cr.delete(uri, null, null) }
            throw t
        }
        return uri
    }

    fun displayName(context: Context, uri: Uri): String = query(context, uri, OpenableColumns.DISPLAY_NAME)
        ?: "media_${System.currentTimeMillis()}"

    fun size(context: Context, uri: Uri): Long =
        query(context, uri, OpenableColumns.SIZE)?.toLongOrNull() ?: 0L

    private fun query(context: Context, uri: Uri, column: String): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()
}

object CodecSupport {
    fun hasEncoder(mime: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
}
