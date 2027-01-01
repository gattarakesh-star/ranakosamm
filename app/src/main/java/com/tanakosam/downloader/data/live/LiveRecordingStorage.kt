package com.tanakosam.downloader.data.live

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.tanakosam.downloader.data.download.DownloadNaming
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Temp workspace and public Downloads publishing for live recordings. */
object LiveRecordingStorage {
    private const val TAG = "LiveRecordingStorage"
    const val PUBLIC_FOLDER = "TanaKosam"

    fun tempRoot(context: Context): File =
        File(context.filesDir, "live_recordings").apply { mkdirs() }

    fun tempDir(context: Context, id: String): File =
        File(tempRoot(context), id).apply { mkdirs() }

    fun cleanupTemp(context: Context, id: String) {
        runCatching { File(tempRoot(context), id).deleteRecursively() }
    }

    /**
     * Copies a finished recording into the public Downloads/TanaKosam folder (MediaStore on
     * Android 10+, direct file path on older versions with an app-specific fallback if the
     * public write is blocked). Returns a content:// URI or absolute path.
     */
    fun publishToDownloads(
        context: Context,
        source: File,
        stem: String,
        ext: String
    ): String {
        if (!source.exists() || source.length() <= 0L) {
            throw RuntimeException("Recording file is empty")
        }
        val safeStem = DownloadNaming.sanitize(stem).ifBlank { "Live recording" }
        val normalizedExt = ext.trim().lowercase(Locale.US).ifBlank { "mp4" }
        val mime = mimeFor(normalizedExt)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return publishViaMediaStore(context, source, safeStem, normalizedExt, mime)
            } catch (t: Throwable) {
                Log.w(TAG, "MediaStore Downloads publish failed, trying app storage", t)
            }
        }
        return try {
            val publicBase = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val destDir = File(publicBase, PUBLIC_FOLDER).apply { mkdirs() }
            val dest = uniqueFile(destDir, "$safeStem.$normalizedExt")
            source.copyTo(dest, overwrite = false)
            runCatching { source.delete() }
            dest.absolutePath
        } catch (t: Throwable) {
            Log.w(TAG, "Public Downloads write failed, using app downloads folder", t)
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val destDir = File(base, PUBLIC_FOLDER).apply { mkdirs() }
            val dest = uniqueFile(destDir, "$safeStem.$normalizedExt")
            source.copyTo(dest, overwrite = false)
            runCatching { source.delete() }
            dest.absolutePath
        }
    }

    private fun publishViaMediaStore(
        context: Context,
        source: File,
        stem: String,
        ext: String,
        mime: String
    ): String {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + PUBLIC_FOLDER
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date())
        val names = listOf("$stem.$ext", "$stem ($stamp).$ext")
        var lastError: Throwable? = null
        for (name in names) {
            var uri: Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                uri = resolver.insert(collection, values)
                    ?: throw RuntimeException("Could not create Downloads file")
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw RuntimeException("Could not open Downloads file")
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                runCatching { source.delete() }
                return uri.toString()
            } catch (t: Throwable) {
                lastError = t
                if (uri != null) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        throw lastError ?: RuntimeException("Could not save recording")
    }

    fun delete(context: Context, path: String?) {
        if (path.isNullOrBlank()) return
        try {
            if (path.startsWith("content://")) {
                context.contentResolver.delete(Uri.parse(path), null, null)
            } else {
                File(path).delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not delete recording $path: ${t.message}")
        }
    }

    private fun mimeFor(ext: String): String = when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        else -> "video/mp4"
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}($i).${if (ext.isNotBlank()) ext else "mp4"}")
            i++
        }
        return candidate
    }
}
