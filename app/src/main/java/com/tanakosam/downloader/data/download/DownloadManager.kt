package com.tanakosam.downloader.data.download

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.room.Room
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.db.AppDatabase
import com.tanakosam.downloader.data.db.DownloadEntity
import com.tanakosam.downloader.data.download.service.DownloadService
import com.tanakosam.downloader.data.engine.DownloadProgress
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.UUID

object DownloadManager {
    private const val TAG = "DownloadManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val semaphore = Semaphore(2)

    private lateinit var db: AppDatabase
    private var dbReady = false

    val completed: Flow<List<DownloadTask>> = _tasks.map { it.filter { it.status == DownloadStatus.COMPLETED } }

    fun init(context: Context) {
        if (!::db.isInitialized) {
            db = AppDatabase.getDatabase(context.applicationContext)
        }
        dbReady = true
        // Recover interrupted tasks: any RUNNING/QUEUED from a previous run -> FAILED (user must retry)
        scope.launch {
            val entities = db.downloadDao().getAll().first()
            val tasks = entities.map { e -> toTask(e) }
            _tasks.value = tasks
            val interrupted = tasks.filter { it.status == DownloadStatus.RUNNING || it.status == DownloadStatus.QUEUED }
            interrupted.forEach { t ->
                updateDb(t.id) { it.copy(status = DownloadStatus.FAILED, error = "Interrupted (app was closed). Tap Retry.") }
            }
        }
    }

    private fun toTask(e: DownloadEntity): DownloadTask =
        DownloadTask(
            id = e.id,
            url = e.url,
            title = e.title,
            thumbnail = e.thumbnail,
            formatId = e.formatId,
            formatLabel = e.formatLabel,
            isAudioOnly = e.isAudioOnly,
            audioFormat = e.audioFormat,
            status = DownloadStatus.valueOf(e.status),
            progress = e.progress,
            speed = e.speed,
            eta = e.eta,
            downloadedText = e.downloadedText.orEmpty(),
            outputPath = e.outputPath,
            error = e.error,
            createdAt = e.createdAt
        )

    private fun toEntity(t: DownloadTask): DownloadEntity =
        DownloadEntity(
            id = t.id,
            url = t.url,
            title = t.title,
            thumbnail = t.thumbnail,
            formatId = t.formatId,
            formatLabel = t.formatLabel,
            isAudioOnly = t.isAudioOnly,
            audioFormat = t.audioFormat,
            status = t.status.name,
            progress = t.progress,
            speed = t.speed,
            eta = t.eta,
            downloadedText = t.downloadedText.takeIf { it.isNotBlank() },
            outputPath = t.outputPath,
            error = t.error,
            createdAt = t.createdAt,
            updatedAt = System.currentTimeMillis()
        )

    fun enqueue(
        context: Context,
        url: String,
        title: String,
        thumbnail: String?,
        formatId: String?,
        formatLabel: String,
        isAudioOnly: Boolean,
        audioFormat: String? = null
    ): DownloadTask {
        if (!dbReady) init(context)
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = url,
            title = title,
            thumbnail = thumbnail,
            formatId = formatId,
            formatLabel = formatLabel,
            isAudioOnly = isAudioOnly,
            audioFormat = audioFormat
        )
        _tasks.update { listOf(task) + it }
        scope.launch { db.downloadDao().insert(toEntity(task)) }
        scope.launch { runTask(context.applicationContext, task.id) }
        // Keep downloads alive in background via foreground service
        try {
            context.applicationContext.startForegroundService(
                Intent(context.applicationContext, DownloadService::class.java)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not start foreground service", e)
        }
        return task
    }

    fun cancel(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.QUEUED) {
            TanaKosamApp.instance.engine.cancel(taskId)
            update(taskId) { it.copy(status = DownloadStatus.CANCELED, error = "Canceled") }
        }
    }

    fun retry(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.FAILED || task.status == DownloadStatus.CANCELED) {
            update(taskId) { it.copy(status = DownloadStatus.QUEUED, progress = 0f, error = null, speed = "", eta = "", outputPath = null) }
            scope.launch { runTask(context.applicationContext, taskId) }
        }
    }

    private suspend fun runTask(context: Context, taskId: String) {
        semaphore.withPermit {
            val current = _tasks.value.find { it.id == taskId } ?: return@withPermit
            if (current.status == DownloadStatus.CANCELED) return@withPermit
            update(taskId) { it.copy(status = DownloadStatus.RUNNING, error = null) }

            val engine = TanaKosamApp.instance.engine
            val safeTitle = sanitizeFileName(current.title).ifBlank { "video_${System.currentTimeMillis()}" }
            val outDir = getOutputDir(context, current.isAudioOnly)
            if (!outDir.exists()) outDir.mkdirs()
            val outTemplate = File(outDir, "${safeTitle}_%(id)s.%(ext)s").absolutePath

            val request = YoutubeDLRequest(current.url)
            buildFormatOptions(request, current)
            request.addOption("-o", outTemplate)
            request.addOption("--no-playlist")
            request.addOption("--continue")
            request.addOption("--no-mtime")
            request.addOption("--embed-thumbnail")
            request.addOption("--embed-metadata")
            request.addOption("--print", "after_move:filepath")

            val result = engine.download(request, taskId) { p -> onProgress(taskId, p) }
            result.fold(
                onSuccess = { output ->
                    val finalPath = extractPath(output) ?: findLatestFile(outDir, safeTitle)
                    val publicPath = finalPath?.let { moveToPublicIfNeeded(context, it, current.isAudioOnly) } ?: finalPath
                    update(taskId) {
                        it.copy(
                            status = DownloadStatus.COMPLETED,
                            progress = 100f,
                            outputPath = publicPath,
                            error = null
                        )
                    }
                },
                onFailure = { e ->
                    val canceled = _tasks.value.find { it.id == taskId }?.status == DownloadStatus.CANCELED
                    if (!canceled) {
                        update(taskId) {
                            it.copy(status = DownloadStatus.FAILED, error = friendlyError(e))
                        }
                    }
                }
            )
        }
    }

    fun delete(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        // Delete the file if it's a local path
        task.outputPath?.let { path ->
            if (path.startsWith("content://")) {
                // content URI: try to delete via resolver
                try {
                    context.contentResolver.delete(Uri.parse(path), null, null)
                } catch (_: Exception) { /* ignore */ }
            } else {
                runCatching { File(path).delete() }
            }
        }
        _tasks.update { list -> list.filter { it.id != taskId } }
        scope.launch { db.downloadDao().delete(toEntity(task)) }
    }

    private fun buildFormatOptions(request: YoutubeDLRequest, task: DownloadTask) {
        if (task.isAudioOnly) {
            val f = task.formatId
            // Audio options carry the exact source stream and the explicit target format:
            //   audiomp3:<id>   -> best audio converted to MP3
            //   audiom4a:<id>   -> original AAC remuxed to .m4a (converted if no AAC source)
            //   audioopus:<id>  -> original Opus stream-copied to .opus (converted if needed)
            //   audio:<id>      -> legacy: convert to the preferred format from Settings
            val fmt = when {
                f?.startsWith("audiomp3:") == true -> "mp3"
                f?.startsWith("audiom4a:") == true -> "m4a"
                f?.startsWith("audioopus:") == true -> "opus"
                else -> when (task.audioFormat?.lowercase()) {
                    "mp3" -> "mp3"
                    "m4a" -> "m4a"
                    "wav" -> "wav"
                    "opus" -> "opus"
                    else -> "mp3"
                }
            }
            val selector = when {
                f?.startsWith("audiomp3:") == true -> f.removePrefix("audiomp3:")
                f?.startsWith("audiom4a:") == true -> f.removePrefix("audiom4a:")
                f?.startsWith("audioopus:") == true -> f.removePrefix("audioopus:")
                f?.startsWith("audio:") == true -> f.removePrefix("audio:")
                else -> "bestaudio/best"
            }
            request.addOption("-f", selector)
            request.addOption("-x")
            request.addOption("--audio-format", fmt)
            request.addOption("--audio-quality", "0")
            return
        }
        val f = task.formatId
        // New options carry an explicit selector prefix:
        //   merge:137+140        -> video-only format + audio format, merged into one MP4
        //   mergewebm:248+251    -> video-only format + audio format, merged into one WebM
        //   mergemp3:401+251     -> 4K video + MP3 audio (audio transcoded to 320k while merging)
        //   mergeopus:401+251    -> 4K video + opus audio copied, merged into one MP4
        //   mergeopust:401+140   -> 4K video + audio transcoded to Opus, merged into one MP4
        //   single:22            -> single format that already contains video + audio
        //   audio*:140           -> handled above (isAudioOnly)
        // Plain ids are legacy tasks saved by older app versions.
        val isWebm = f?.startsWith("mergewebm:") == true
        val isMp3Merge = f?.startsWith("mergemp3:") == true
        val isOpusTranscode = f?.startsWith("mergeopust:") == true
        val selector = when {
            f.isNullOrBlank() || f == "best" -> "bestvideo*+bestaudio/best"
            f.startsWith("mergewebm:") -> f.removePrefix("mergewebm:")
            f.startsWith("mergemp3:") -> f.removePrefix("mergemp3:")
            f.startsWith("mergeopus:") -> f.removePrefix("mergeopus:")
            f.startsWith("mergeopust:") -> f.removePrefix("mergeopust:")
            f.startsWith("merge:") -> f.removePrefix("merge:")
            f.startsWith("single:") -> f.removePrefix("single:")
            f.startsWith("audio") -> "bestvideo*+bestaudio/best"
            f.contains("+") -> f
            else -> "$f+bestaudio/$f/best"
        }
        val withFallback = when {
            selector == "bestvideo*+bestaudio/best" -> selector
            isWebm -> "$selector/bestvideo*[ext=webm]+bestaudio[ext=webm]/best[ext=webm]/best"
            else -> "$selector/bestvideo*+bestaudio/best"
        }
        request.addOption("-f", withFallback)
        request.addOption("--merge-output-format", if (isWebm) "webm" else "mp4")
        if (isMp3Merge) {
            // Merge args are appended after yt-dlp's "-c copy", so audio is re-encoded while
            // the video stream is still copied untouched.
            request.addOption(
                "--postprocessor-args",
                "Merger:-c:a libmp3lame -b:a 320k -ar 44100 -ac 2"
            )
        } else if (isOpusTranscode) {
            request.addOption(
                "--postprocessor-args",
                "Merger:-c:a libopus -b:a 160k -ar 48000 -ac 2"
            )
        }
    }

    private fun onProgress(taskId: String, p: DownloadProgress) {
        update(taskId) {
            it.copy(
                status = if (it.status == DownloadStatus.CANCELED) it.status else DownloadStatus.RUNNING,
                progress = p.percent.coerceIn(0f, 100f),
                speed = p.speed,
                eta = p.eta,
                downloadedText = p.line.take(120)
            )
        }
    }

    private fun update(taskId: String, block: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == taskId) block(it) else it } }
    }

    private suspend fun updateDb(taskId: String, block: (DownloadTask) -> DownloadTask) {
        val current = _tasks.value.find { it.id == taskId } ?: return
        val updated = block(current)
        _tasks.update { list -> list.map { if (it.id == taskId) updated else it } }
        db.downloadDao().insert(toEntity(updated))
    }

    private fun getOutputDir(context: Context, audio: Boolean): File {
        val base = context.getExternalFilesDir(if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES)
            ?: context.filesDir
        return File(base, "TanaKosam")
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").replace(Regex("\\s+"), " ").trim().take(80)
    }

    private fun extractPath(output: String): String? {
        return output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("/") && File(it).exists() }
    }

    private fun findLatestFile(dir: File, prefix: String): String? {
        return dir.listFiles()?.filter { it.isFile && it.name.startsWith(prefix) }
            ?.maxByOrNull { it.lastModified() }?.absolutePath
    }

    private fun moveToPublicIfNeeded(context: Context, sourcePath: String, audioOnly: Boolean): String {
        val src = File(sourcePath)
        if (!src.exists()) return sourcePath
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = if (audioOnly) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val mime = guessMime(src.name, audioOnly)
                val relDir = if (audioOnly) Environment.DIRECTORY_MUSIC + "/TanaKosam" else Environment.DIRECTORY_MOVIES + "/TanaKosam"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: return sourcePath
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { input -> input.copyTo(out) }
                } ?: return sourcePath
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                runCatching { src.delete() }
                uri.toString()
            } else {
                val publicBase = Environment.getExternalStoragePublicDirectory(
                    if (audioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                )
                val destDir = File(publicBase, "TanaKosam")
                if (!destDir.exists()) destDir.mkdirs()
                val dest = uniqueFile(destDir, src.name)
                src.copyTo(dest, overwrite = false)
                runCatching { src.delete() }
                dest.absolutePath
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore move failed, keeping app path", e)
            sourcePath
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}($i).${if (ext.isNotBlank()) ext else "bin"}")
            i++
        }
        return candidate
    }

    private fun guessMime(name: String, audioOnly: Boolean): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".opus") -> "audio/ogg"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mkv") -> "video/x-matroska"
            audioOnly -> "audio/mpeg"
            else -> "video/mp4"
        }
    }

    private fun friendlyError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("No space left", ignoreCase = true) -> "Not enough storage space."
            msg.contains("Permission denied", ignoreCase = true) -> "Storage permission denied."
            msg.contains("Unsupported URL", ignoreCase = true) -> "This website or link is not supported."
            msg.contains("Private video", ignoreCase = true) -> "This video is private."
            msg.contains("Video unavailable", ignoreCase = true) -> "This video is unavailable."
            msg.contains("Sign in", ignoreCase = true) -> "This video requires sign-in."
            msg.contains("HTTP Error 403", ignoreCase = true) -> "Access denied (403)."
            msg.contains("Unable to download webpage", ignoreCase = true) -> "Network error. Check your connection."
            else -> msg.ifBlank { "Download failed." }
        }
    }
}