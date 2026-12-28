package com.tanakosam.downloader.ui.common

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/** Human-readable byte size, e.g. 45.3 MB. Returns "Size unknown" for non-positive values. */
fun formatBytes(bytes: Long?): String {
    if (bytes == null || bytes <= 0) return "Size unknown"
    val kb = 1024.0
    val mb = kb * 1024
    val gb = mb * 1024
    return when {
        bytes >= gb -> "%.2f GB".format(bytes / gb)
        bytes >= mb -> "%.1f MB".format(bytes / mb)
        bytes >= kb -> "%.0f KB".format(bytes / kb)
        else -> "$bytes B"
    }
}

/**
 * Returns the on-disk size of a finished download. Handles both MediaStore content:// URIs
 * and plain file paths. Returns null if the file is missing/unreadable.
 */
fun outputFileSizeBytes(context: Context, path: String?): Long? {
    if (path.isNullOrBlank()) return null
    return try {
        if (path.startsWith("content://")) {
            context.contentResolver
                .query(Uri.parse(path), arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
                    } else {
                        null
                    }
                }
        } else {
            File(path).takeIf { it.exists() }?.length()
        }
    } catch (_: Exception) {
        null
    }
}
