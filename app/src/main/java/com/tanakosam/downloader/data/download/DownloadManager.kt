package com.tanakosam.downloader.data.download

import android.content.ContentValues
import android.content.Context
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
import com.tanakosam.downloader.data.drive.DriveManager
import com.tanakosam.downloader.data.engine.DirectLinkSupport
import com.tanakosam.downloader.data.engine.DownloadProgress
import com.tanakosam.downloader.data.engine.InstagramImageExtractor
import com.tanakosam.downloader.domain.model.PlaylistEntry
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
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
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.asCoroutineDispatcher

object DownloadManager {
    private const val TAG = "DownloadManager"
    private const val DIRECT_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0 Mobile Safari/537.36"
    private val ANSI_ESCAPE_REGEX = Regex("\\x1B\\[[0-9;]*[A-Za-z]")
    // aria2c summary: "[#e32f1e 96MiB/614MiB(15%) CN:16 DL:52MiB ETA:9s]"
    private val ARIA2C_SUMMARY_REGEX = Regex(
        """\[#[0-9A-Za-z]+\s+([0-9.]+)\s*([KMGT]?)i?B/([0-9.]+)\s*([KMGT]?)i?B\(([0-9.]+)%\)\s+CN:\d+\s+DL:([0-9.]+)\s*([KMGT]?)i?B"""
    )
    const val THUMBNAIL_FORMAT_ID = "thumbnail"
    private const val IMAGE_FORMAT_PREFIX = "image:"
    private const val IMAGES_FORMAT_PREFIX = "images:"
    private const val DIRECT_FORMAT_PREFIX = "direct:"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Tasks that should be uploaded to Google Drive automatically once the download completes. */
    private val autoDriveUploadIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val semaphore = Semaphore(2)

    // All DB writes go through one thread so a queued progress write can never overwrite a
    // newer terminal state (COMPLETED / FAILED / CANCELED).
    private val dbDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val dbScope = CoroutineScope(SupervisorJob() + dbDispatcher)
    private val lastDbWrite = ConcurrentHashMap<String, Long>()
    private val runTokenCounter = AtomicLong(0)
    private val runTokens = ConcurrentHashMap<String, Long>()

    /** Tracks multi-part (video + audio) downloads so progress is combined into one 0-100% bar. */
    private data class ProgressTracker(
        var parts: Int,
        var phase: Int = 0,
        var lastPercent: Float = -1f,
        var currentFile: String? = null,
        var partTotalBytes: Double? = null,
        var processing: Boolean = false
    )
    private val progressTrackers = ConcurrentHashMap<String, ProgressTracker>()

    private sealed class PreparedOutcome {
        data class Completed(val path: String) : PreparedOutcome()
        object Fallback : PreparedOutcome()
        object Stopped : PreparedOutcome()
    }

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
        audioFormat: String? = null,
        uploadToDrive: Boolean = false,
        mediaUrl: String? = null,
        mediaAudioUrl: String? = null,
        mediaIsHls: Boolean = false,
        mediaUserAgent: String? = null,
        mediaSourceCodec: String? = null,
        mediaExt: String? = null,
        durationSeconds: Long? = null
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
            audioFormat = audioFormat,
            mediaUrl = mediaUrl,
            mediaAudioUrl = mediaAudioUrl,
            mediaIsHls = mediaIsHls,
            mediaUserAgent = mediaUserAgent,
            mediaSourceCodec = mediaSourceCodec,
            mediaExt = mediaExt,
            durationSeconds = durationSeconds
        )
        if (uploadToDrive) autoDriveUploadIds.add(task.id)
        _tasks.update { listOf(task) + it }
        dbScope.launch { runCatching { db.downloadDao().insert(toEntity(task)) } }
        ensureForegroundService(context)
        scope.launch { runTask(context.applicationContext, task.id) }
        return task
    }

    /** Keeps the app process alive while downloads run in the background. */
    private fun ensureForegroundService(context: Context) {
        DownloadService.start(context)
    }

    /**
     * Adds one download task per playlist entry (each entry is downloaded individually so it
     * shows its own progress, can be canceled/retried, and can upload to Google Drive).
     */
    fun enqueuePlaylist(
        context: Context,
        playlistTitle: String,
        entries: List<PlaylistEntry>,
        formatId: String?,
        formatLabel: String,
        isAudioOnly: Boolean,
        audioFormat: String? = null,
        uploadToDrive: Boolean = false
    ): Int {
        if (!dbReady) init(context)
        if (entries.isEmpty()) return 0
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val created = ArrayList<DownloadTask>(entries.size)
        entries.forEachIndexed { index, entry ->
            val task = DownloadTask(
                id = UUID.randomUUID().toString(),
                url = entry.url,
                title = entry.title.ifBlank { "$playlistTitle - ${index + 1}" },
                thumbnail = entry.thumbnail,
                formatId = formatId,
                formatLabel = formatLabel,
                isAudioOnly = isAudioOnly,
                audioFormat = audioFormat,
                createdAt = now - index
            )
            if (uploadToDrive) autoDriveUploadIds.add(task.id)
            created += task
        }
        _tasks.update { list -> created + list }
        dbScope.launch {
            for (task in created) {
                runCatching { db.downloadDao().insert(toEntity(task)) }
            }
        }
        ensureForegroundService(appContext)
        for (task in created) {
            scope.launch { runTask(appContext, task.id) }
        }
        return created.size
    }

    fun cancel(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.RUNNING ||
            task.status == DownloadStatus.QUEUED ||
            task.status == DownloadStatus.PAUSED
        ) {
            if (task.status == DownloadStatus.RUNNING) {
                TanaKosamApp.instance.engine.cancel(taskId)
            }
            // Direct downloads keep a resumable .part file; remove it when canceled.
            if (task.formatId?.startsWith(DIRECT_FORMAT_PREFIX) == true) {
                runCatching {
                    File(File(TanaKosamApp.instance.cacheDir, "direct"), "dl_${taskId}.part").delete()
                }
            }
            runCatching { cleanupPreparedTemp(TanaKosamApp.instance, task, keepParts = false) }
            update(taskId) {
                it.copy(
                    status = DownloadStatus.CANCELED,
                    error = "Canceled",
                    speed = "",
                    eta = "",
                    downloadedText = ""
                )
            }
        }
    }

    /** Pauses an active or queued download, keeping partial data for Resume. */
    fun pause(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.QUEUED) {
            val wasRunning = task.status == DownloadStatus.RUNNING
            update(taskId) {
                it.copy(
                    status = DownloadStatus.PAUSED,
                    speed = "",
                    eta = "",
                    downloadedText = ""
                )
            }
            progressTrackers[taskId]?.let { tracker ->
                // Do not treat the first progress line after Resume as a new video/audio part.
                tracker.lastPercent = -1f
            }
            if (wasRunning) TanaKosamApp.instance.engine.cancel(taskId)
        }
    }

    /** Resumes a paused download from its saved progress/partial file. */
    fun resume(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.PAUSED) {
            update(taskId) {
                it.copy(
                    status = DownloadStatus.QUEUED,
                    error = null,
                    speed = "",
                    eta = "",
                    downloadedText = ""
                )
            }
            ensureForegroundService(context)
            scope.launch { runTask(context.applicationContext, taskId) }
        }
    }

    fun retry(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.FAILED || task.status == DownloadStatus.CANCELED) {
            progressTrackers.remove(taskId)
            update(taskId) { it.copy(status = DownloadStatus.QUEUED, progress = 0f, error = null, speed = "", eta = "", outputPath = null, downloadedText = "") }
            // A previous failure stopped DownloadService; restart it so a retried long
            // download is not killed if the user switches apps.
            ensureForegroundService(context)
            scope.launch { runTask(context.applicationContext, taskId) }
        }
    }

    private suspend fun runTask(context: Context, taskId: String) {
        val token = runTokenCounter.incrementAndGet()
        runTokens[taskId] = token
        semaphore.withPermit {
            // A newer resume/retry superseded this queued invocation; ignore it.
            if (runTokens[taskId] != token) return@withPermit
            val current = _tasks.value.find { it.id == taskId } ?: return@withPermit
            if (current.status == DownloadStatus.CANCELED || current.status == DownloadStatus.PAUSED) {
                return@withPermit
            }
            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                // "Upload to Google Drive" tasks are Wi-Fi-only; wait for Wi-Fi before downloading.
                update(taskId) {
                    it.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
                }
                return@withPermit
            }
            update(taskId) { it.copy(status = DownloadStatus.RUNNING, error = null) }
            ensureForegroundService(context)

            if (current.formatId == THUMBNAIL_FORMAT_ID) {
                update(taskId) { it.copy(downloadedText = "Downloading thumbnail…") }
                runThumbnailDownload(context, taskId, current)
                return@withPermit
            }
            if (isImageFormat(current.formatId)) {
                update(taskId) { it.copy(downloadedText = "Downloading image…") }
                runImageDownload(context, taskId, current)
                return@withPermit
            }
            if (current.formatId?.startsWith(DIRECT_FORMAT_PREFIX) == true) {
                update(taskId) { it.copy(downloadedText = "Downloading file…") }
                runDirectDownload(context, taskId, current)
                return@withPermit
            }
            if (!current.mediaUrl.isNullOrBlank()) {
                update(taskId) {
                    it.copy(downloadedText = if (current.isAudioOnly) "Starting audio download…" else "Starting video download…")
                }
                when (val outcome = runPreparedDownload(context, taskId, current)) {
                    is PreparedOutcome.Completed -> {
                        update(taskId) {
                            it.copy(
                                status = DownloadStatus.COMPLETED,
                                progress = 100f,
                                outputPath = outcome.path,
                                error = null,
                                speed = "",
                                eta = "",
                                downloadedText = ""
                            )
                        }
                        triggerAutoDriveUpload(taskId, outcome.path)
                        return@withPermit
                    }
                    PreparedOutcome.Stopped -> return@withPermit
                    PreparedOutcome.Fallback -> {
                        val statusNow = _tasks.value.find { it.id == taskId }?.status
                        if (statusNow == DownloadStatus.CANCELED || statusNow == DownloadStatus.PAUSED) {
                            return@withPermit
                        }
                        progressTrackers.remove(taskId)
                        update(taskId) {
                            it.copy(progress = 0f, speed = "", eta = "", downloadedText = "")
                        }
                    }
                }
            }

            update(taskId) {
                it.copy(
                    downloadedText = if (current.isAudioOnly) "Preparing audio download…" else "Preparing download…"
                )
            }

            val engine = TanaKosamApp.instance.engine
            val fallbackTitle = if (current.isAudioOnly) "audio_${System.currentTimeMillis()}" else "video_${System.currentTimeMillis()}"
            val safeTitle = DownloadNaming.baseName(current.title, fallbackTitle)
            val labelQuality = DownloadNaming.qualityFromLabel(current.formatLabel)
            val initialStem = DownloadNaming.initialStem(
                title = current.title,
                formatLabel = current.formatLabel,
                isAudioOnly = current.isAudioOnly,
                fallback = fallbackTitle
            )
            val outDir = getOutputDir(context, current.isAudioOnly)
            if (!outDir.exists()) outDir.mkdirs()
            val outTemplate = File(outDir, "$initialStem.%(ext)s").absolutePath

            val request = YoutubeDLRequest(current.url)
            buildFormatOptions(request, current)
            request.addOption("-o", outTemplate)
            request.addOption("--no-playlist")
            request.addOption("--continue")
            request.addOption("--no-mtime")
            request.addOption("--embed-thumbnail")
            request.addOption("--embed-metadata")
            request.addOption("--print", "after_move:filepath")
            // Print the real downloaded height after merging so the final video file can be
            // named "<title> <height>p.<ext>" even for labels like "Best quality".
            request.addOption("--print", "after_move:__HEIGHT__%(height)s")
            // Print the destination file before each stream starts downloading. This marks
            // the exact moment a video+audio download moves from part 1 to part 2 so the
            // combined progress bar advances smoothly instead of guessing from percent drops.
            request.addOption("--print", "before_dl:FILE:%(filename)s")
            // The selected format id is "137+140" when two streams are fetched and "22" for a
            // single combined stream. Reading it avoids guessing the stream count from the
            // selector's fallbacks (which wrongly split single-stream downloads across 0-50%).
            request.addOption("--print", "before_dl:FORMATS:%(format_id)s")
            // "--print" implies quiet mode, which hides all download progress lines unless
            // "--progress" is also passed. Without it the UI stays at 0% until completion.
            request.addOption("--progress")
            // Emit each progress line on its own newline (instead of carriage-return rewrites)
            // and without ANSI color codes so every update is parsed live.
            request.addOption("--newline")
            request.addOption("--no-colors")
            val preferAria2c = TanaKosamApp.instance.settings.downloadEngine == "aria2c" &&
                engine.isAria2cAvailable()
            val aria2cPath = if (preferAria2c) engine.aria2cDownloaderPath() else null
            if (!aria2cPath.isNullOrBlank()) {
                // Use the absolute path of the bundled aria2c. youtubedl-android only injects
                // its own args for the literal "libaria2c.so", and its repeated
                // --external-downloader-args overwrote our summary-interval arg (and vice
                // versa, dropping the CA certificate). Passing the path plus our combined args
                // avoids that conflict.
                request.addOption("--downloader", aria2cPath)
                // aria2c's default console readout is block-buffered when stdout is a pipe, so
                // all progress lines only arrive when the file finishes (bar stuck at 0% until
                // the end). A 1-second progress summary is flushed every second instead, giving
                // live percent/speed/ETA updates.
                engine.aria2cDownloaderArgs()?.let { request.addOption("--downloader-args", it) }
            } else {
                request.addOption("--concurrent-fragments", "8")
            }

            val result = engine.download(request, taskId) { p -> onProgress(taskId, p) }
            result.fold(
                onSuccess = { output ->
                    val rawPath = extractPath(output) ?: findLatestFile(outDir, safeTitle)
                    val actualHeight = parsePrintedHeight(output)
                    val finalPath = if (rawPath != null && !current.isAudioOnly) {
                        renameVideoWithQuality(rawPath, safeTitle, labelQuality, actualHeight)
                    } else {
                        rawPath
                    }
                    val publicPath = finalPath?.let { moveToPublicIfNeeded(context, it, current.isAudioOnly) } ?: finalPath
                    update(taskId) {
                        it.copy(
                            status = DownloadStatus.COMPLETED,
                            progress = 100f,
                            outputPath = publicPath,
                            error = null,
                            speed = "",
                            eta = ""
                        )
                    }
                    triggerAutoDriveUpload(taskId, publicPath)
                },
                onFailure = { e ->
                    autoDriveUploadIds.remove(taskId)
                    val stopped = _tasks.value.find { it.id == taskId }?.status.let {
                        it == DownloadStatus.CANCELED || it == DownloadStatus.PAUSED
                    }
                    if (!stopped) {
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
        if (task.status == DownloadStatus.RUNNING) {
            TanaKosamApp.instance.engine.cancel(taskId)
        }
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
        if (!task.isCloud) {
            cleanupPartialFiles(context, task)
            runCatching { cleanupPreparedTemp(context, task, keepParts = false) }
        }
        autoDriveUploadIds.remove(taskId)
        _tasks.update { list -> list.filter { it.id != taskId } }
        progressTrackers.remove(taskId)
        lastDbWrite.remove(taskId)
        runTokens.remove(taskId)
        val entity = toEntity(task)
        dbScope.launch { runCatching { db.downloadDao().delete(entity) } }
    }

    /** Removes leftover .part/.aria2 files for a canceled local download. */
    private fun cleanupPartialFiles(context: Context, task: DownloadTask) {
        if (task.title.isBlank()) return
        val outDir = getOutputDir(context, task.isAudioOnly)
        if (!outDir.exists()) return
        val fallback = if (task.isAudioOnly) "audio" else "video"
        val prefix = DownloadNaming.initialStem(
            title = task.title,
            formatLabel = task.formatLabel,
            isAudioOnly = task.isAudioOnly,
            fallback = fallback
        ) + "."
        // Never touch partials that another active download with the same title/quality
        // may be using.
        val inUse = _tasks.value.any { other ->
            other.id != task.id && !other.isCloud &&
                (other.status == DownloadStatus.RUNNING ||
                    other.status == DownloadStatus.QUEUED ||
                    other.status == DownloadStatus.PAUSED) &&
                other.title.isNotBlank() &&
                DownloadNaming.initialStem(
                    title = other.title,
                    formatLabel = other.formatLabel,
                    isAudioOnly = other.isAudioOnly,
                    fallback = if (other.isAudioOnly) "audio" else "video"
                ) + "." == prefix
        }
        if (inUse) return
        outDir.listFiles()?.forEach { file ->
            if (!file.isFile || !file.name.startsWith(prefix)) return@forEach
            val name = file.name
            if (name.endsWith(".part") || name.endsWith(".aria2") || name.contains(".part-")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun buildFormatOptions(request: YoutubeDLRequest, task: DownloadTask) {
        val args = buildYtDlpFormatArgs(task.isAudioOnly, task.formatId, task.audioFormat)
        var i = 0
        while (i < args.size) {
            val a = args[i]
            val next = args.getOrNull(i + 1)
            if (a.startsWith("-") && a != "-x" && next != null && !next.startsWith("-")) {
                request.addOption(a, next)
                i += 2
            } else {
                request.addOption(a)
                i += 1
            }
        }
    }

    /**
     * yt-dlp format/merge arguments shared by local downloads and cloud (GitHub/Oracle) jobs.
     * Returns flat tokens, e.g. ["-f", "137+140/...", "--merge-output-format", "mp4"].
     */
    fun buildYtDlpFormatArgs(isAudioOnly: Boolean, formatId: String?, audioFormat: String?): List<String> {
        if (isImageFormat(formatId)) return emptyList()
        // Playlist tasks: the chosen quality/format is applied to every entry with a generic
        // yt-dlp selector (the exact format ids differ from video to video).
        if (formatId?.startsWith("plaudio:") == true) {
            val fmt = formatId.removePrefix("plaudio:").lowercase(Locale.US)
                .takeIf { it == "mp3" || it == "m4a" || it == "opus" } ?: "mp3"
            return listOf("-f", "bestaudio/best", "-x", "--audio-format", fmt, "--audio-quality", "0")
        }
        if (formatId?.startsWith("plvideo:") == true) {
            val cap = formatId.removePrefix("plvideo:")
            val height = cap.toIntOrNull()
            val selector = if (height == null || height <= 0) {
                "bestvideo+bestaudio/best"
            } else {
                "bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/bestvideo+bestaudio/best"
            }
            return listOf("-f", selector, "--merge-output-format", "mp4")
        }
        if (isAudioOnly) {
            // Audio options carry the exact source stream and the explicit target format:
            //   audiomp3:<id>   -> best audio converted to MP3
            //   audiom4a:<id>   -> original AAC remuxed to .m4a (converted if no AAC source)
            //   audioopus:<id>  -> original Opus stream-copied to .opus (converted if needed)
            //   audio:<id>      -> legacy: convert to the preferred format from Settings
            val fmt = when {
                formatId?.startsWith("audiomp3:") == true -> "mp3"
                formatId?.startsWith("audiom4a:") == true -> "m4a"
                formatId?.startsWith("audioopus:") == true -> "opus"
                else -> when (audioFormat?.lowercase()) {
                    "mp3" -> "mp3"
                    "m4a" -> "m4a"
                    "wav" -> "wav"
                    "opus" -> "opus"
                    else -> "mp3"
                }
            }
            val selector = when {
                formatId?.startsWith("audiomp3:") == true -> formatId.removePrefix("audiomp3:")
                formatId?.startsWith("audiom4a:") == true -> formatId.removePrefix("audiom4a:")
                formatId?.startsWith("audioopus:") == true -> formatId.removePrefix("audioopus:")
                formatId?.startsWith("audio:") == true -> formatId.removePrefix("audio:")
                else -> "bestaudio/best"
            }
            return listOf("-f", selector, "-x", "--audio-format", fmt, "--audio-quality", "0")
        }
        // New options carry an explicit selector prefix:
        //   merge:137+140        -> video-only format + audio format, merged into one MP4
        //   mergewebm:248+251    -> video-only format + audio format, merged into one WebM
        //   mergemp3:401+251     -> 4K video + MP3 audio (audio transcoded to 320k while merging)
        //   mergeopus:401+251    -> 4K video + opus audio copied, merged into one MP4
        //   mergeopust:401+140   -> 4K video + audio transcoded to Opus, merged into one MP4
        //   single:22            -> single format that already contains video + audio
        //   audio*:140           -> handled above (isAudioOnly)
        // Plain ids are legacy tasks saved by older app versions.
        val f = formatId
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
        val args = mutableListOf("-f", withFallback, "--merge-output-format", if (isWebm) "webm" else "mp4")
        if (isMp3Merge) {
            // Merge args are appended after yt-dlp's "-c copy", so audio is re-encoded while
            // the video stream is still copied untouched.
            args += listOf(
                "--postprocessor-args",
                "Merger:-c:a libmp3lame -b:a 320k -ar 44100 -ac 2"
            )
        } else if (isOpusTranscode) {
            args += listOf(
                "--postprocessor-args",
                "Merger:-c:a libopus -b:a 160k -ar 48000 -ac 2"
            )
        }
        return args
    }

    /** Number of separate yt-dlp downloads (video + audio) a task needs. */
    private fun expectedParts(task: DownloadTask): Int {
        if (task.isAudioOnly) return 1
        val f = task.formatId?.trim().orEmpty()
        if (f.isEmpty() || f == "best") return 2
        if (f.startsWith("single:") || f.startsWith("plaudio:")) return 1
        if (f.startsWith("plvideo:")) return 2
        for (prefix in listOf("merge:", "mergewebm:", "mergemp3:", "mergeopus:", "mergeopust:")) {
            if (f.startsWith(prefix)) {
                return if (f.removePrefix(prefix).contains("+")) 2 else 1
            }
        }
        if (f.startsWith("audio") || f.startsWith("thumbnail") || f.startsWith("image:") ||
            f.startsWith("images:") || f.startsWith("direct:")
        ) return 1
        // Legacy plain format ids are combined with "+bestaudio" by buildYtDlpFormatArgs.
        return 2
    }

    private fun fileKey(name: String): String =
        name.trim().substringAfterLast('/').substringAfterLast('\\')

    private fun parseProgressFile(line: String): String? {
        val trimmed = line.trim()
        // Our yt-dlp marker is "FILE:<basename>" (no space). aria2c's progress summary
        // also prints "FILE: /path/to/file.part" with a space; that is the active part
        // path, not a new stream marker, and treating it as one advances the phase to
        // 50% right after the first progress line.
        if (trimmed.startsWith("FILE:") && !trimmed.startsWith("FILE: ")) {
            val value = trimmed.removePrefix("FILE:").trim()
            return value.takeIf { it.isNotEmpty() && !it.equals("NA", ignoreCase = true) }?.let(::fileKey)
        }
        // Destination lines are full paths while FILE markers are basenames; compare only
        // the file name so the same stream never looks like a second part.
        val destMarker = "[download] Destination:"
        val idx = trimmed.indexOf(destMarker)
        if (idx >= 0) {
            val value = trimmed.substring(idx + destMarker.length).trim()
            return value.takeIf { it.isNotEmpty() && !it.equals("NA", ignoreCase = true) }?.let(::fileKey)
        }
        return null
    }

    /** Number of streams in yt-dlp's "FORMATS:137+140" marker (1 for a combined stream). */
    private fun parseRequestedFormats(line: String): Int? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("FORMATS:")) return null
        val raw = trimmed.removePrefix("FORMATS:").trim()
        if (raw.isEmpty() || raw.equals("NA", ignoreCase = true)) return null
        return raw.split('+').count { it.isNotBlank() }.coerceIn(1, 4)
    }

    /** Parses the total size shown on a yt-dlp/aria2c progress line (used to spot a new stream). */
    private fun parseProgressTotal(line: String): Double? {
        fun toBytes(number: String, unit: String): Double? {
            val value = number.toDoubleOrNull() ?: return null
            val multiplier = when (unit.uppercase()) {
                "GB", "GIB" -> 1024.0 * 1024.0 * 1024.0
                "MB", "MIB" -> 1024.0 * 1024.0
                "KB", "KIB" -> 1024.0
                else -> 1.0
            }
            return value * multiplier
        }
        // Built-in downloader: "[download]  10.3% of 614.43KiB at ..."
        Regex("""\bof\s+~?\s*([0-9.]+)\s*([KMGT]?i?B)\b""").find(line)?.let { m ->
            return toBytes(m.groupValues[1], m.groupValues[2])
        }
        // aria2c summary: "[#e32f1e 96KiB/614KiB(15%) CN:1 DL:52KiB ETA:9s]"
        Regex("""[0-9.]+[KMGT]?i?B/([0-9.]+)\s*([KMGT]?i?B)\(""").find(line)?.let { m ->
            return toBytes(m.groupValues[1], m.groupValues[2])
        }
        return null
    }

    private fun isPostProcessLine(line: String): Boolean {
        val l = line.trim()
        if (l.isEmpty()) return false
        return l.contains("[Merger]") || l.contains("Merging formats into") ||
            l.contains("[ExtractAudio]") || l.contains("[VideoRemuxer]") ||
            l.contains("[VideoConvertor]") || l.contains("[FixupM3u8]") ||
            l.contains("[FixupM4a]") || l.contains("[Metadata]") ||
            l.contains("[EmbedThumbnail]") || l.contains("[ThumbnailsConvertor]") ||
            l.contains("[MoveFiles]") || l.contains("Deleting original file")
    }

    private fun isMergeLine(line: String): Boolean {
        val l = line.trim()
        return l.contains("[Merger]") || l.contains("Merging formats into")
    }

    private fun isAudioConvertLine(line: String): Boolean {
        val l = line.trim()
        return l.contains("[ExtractAudio]") || l.contains("[VideoConvertor]") ||
            l.contains("Destination:") && Regex(""".\.(mp3|m4a|opus|wav|ogg)$""", RegexOption.IGNORE_CASE)
                .containsMatchIn(l)
    }

    private fun isFinalizeLine(line: String): Boolean {
        val l = line.trim()
        return l.contains("[Metadata]") || l.contains("[EmbedThumbnail]") ||
            l.contains("[ThumbnailsConvertor]") || l.contains("[MoveFiles]") ||
            l.contains("Deleting original file")
    }

    private fun mergeStageLabel(task: DownloadTask): String = when {
        task.formatId?.startsWith("mergemp3:") == true -> "Merging video + MP3 audio…"
        task.formatId?.startsWith("mergeopus:") == true ||
            task.formatId?.startsWith("mergeopust:") == true -> "Merging video + audio…"
        else -> "Merging video + audio…"
    }

    private fun stageLabel(
        task: DownloadTask,
        tracker: ProgressTracker,
        line: String,
        rawPercent: Float
    ): String {
        if (tracker.processing) {
            return when {
                isMergeLine(line) -> mergeStageLabel(task)
                isAudioConvertLine(line) -> "Converting audio…"
                isFinalizeLine(line) -> if (task.isAudioOnly) "Finalizing audio…" else "Finalizing video…"
                task.isAudioOnly -> "Finalizing audio…"
                else -> "Finalizing video…"
            }
        }
        if (task.isAudioOnly) return "Downloading audio…"
        if (tracker.parts > 1) {
            if (tracker.phase <= 0) return "Downloading video…"
            if (tracker.phase >= tracker.parts - 1 && rawPercent >= 99.5f) return mergeStageLabel(task)
            return "Downloading audio…"
        }
        return "Downloading video…"
    }

    private fun onProgress(taskId: String, p: DownloadProgress) {
        val task = _tasks.value.find { it.id == taskId }
        if (task?.status == DownloadStatus.CANCELED || task?.status == DownloadStatus.PAUSED) return
        if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
            // Wi-Fi dropped during a Drive-destined download: pause instead of using mobile data.
            progressTrackers[taskId]?.lastPercent = -1f
            update(taskId) {
                it.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
            }
            TanaKosamApp.instance.engine.cancel(taskId)
            return
        }
        val rawPct = p.percent.coerceIn(0f, 100f)
        val hasProgress = Regex("""\d+(?:\.\d+)?%""").containsMatchIn(p.line)
        val initialParts = if (task != null) expectedParts(task) else 1
        val tracker = progressTrackers.computeIfAbsent(taskId) { ProgressTracker(initialParts) }
        // yt-dlp tells us the real stream count ("137+140" -> 2, "22" -> 1) before the first
        // progress line. Only apply it before progress starts so the scale cannot jump midway.
        val requestedFormats = parseRequestedFormats(p.line)
        if (requestedFormats != null && !tracker.processing &&
            tracker.phase == 0 && tracker.lastPercent < 0f
        ) {
            tracker.parts = requestedFormats
        }
        val parts = tracker.parts
        val newFile = parseProgressFile(p.line)
        val postProcess = isPostProcessLine(p.line)

        var effectiveRaw = rawPct
        if (postProcess) {
            // yt-dlp is merging video + audio, converting audio, or embedding metadata.
            tracker.processing = true
            if (tracker.phase < parts - 1) tracker.phase = parts - 1
        } else if (!tracker.processing) {
            if (newFile != null) {
                val changedFile = tracker.currentFile != null && tracker.currentFile != newFile
                if (changedFile && tracker.phase < parts - 1 && tracker.lastPercent >= 0f) {
                    // A different file started after real progress: second stream.
                    tracker.phase += 1
                    tracker.lastPercent = -1f
                    tracker.partTotalBytes = null
                }
                tracker.currentFile = newFile
            }
            if (hasProgress) {
                val total = parseProgressTotal(p.line)
                if (tracker.lastPercent >= 0f && rawPct + 3f < tracker.lastPercent) {
                    val totalChanged = total != null && tracker.partTotalBytes != null &&
                        kotlin.math.abs(total - tracker.partTotalBytes!!) >
                        maxOf(1.0, tracker.partTotalBytes!! * 0.02)
                    val finishedStream = tracker.lastPercent >= 99f && rawPct < 60f
                    if ((totalChanged || finishedStream) && tracker.phase < parts - 1) {
                        // Second stream started at a lower percent with a new total size. A
                        // retry of the same stream keeps the total, so it must not advance here.
                        tracker.phase += 1
                        tracker.lastPercent = -1f
                        tracker.partTotalBytes = null
                    }
                }
                if (total != null && tracker.partTotalBytes == null) {
                    tracker.partTotalBytes = total
                }
                if (tracker.lastPercent >= 0f) {
                    // Never let retries or tiny progress-line glitches pull the bar backwards.
                    effectiveRaw = maxOf(rawPct, tracker.lastPercent)
                }
                tracker.lastPercent = effectiveRaw
            }
        }

        val currentProgress = task?.progress ?: 0f
        val overall = when {
            tracker.processing -> maxOf(currentProgress, 99.9f)
            parts > 1 && hasProgress ->
                ((tracker.phase + effectiveRaw / 100f) / parts * 100f).coerceIn(0f, 99.9f)
            hasProgress -> effectiveRaw.coerceIn(0f, 100f)
            else -> currentProgress
        }
        val effectivePct = if (hasProgress) effectiveRaw else 0f
        val label = if (task != null) stageLabel(task, tracker, p.line, effectivePct) else ""
        update(taskId) {
            it.copy(
                status = if (it.status == DownloadStatus.CANCELED || it.status == DownloadStatus.PAUSED) {
                    it.status
                } else DownloadStatus.RUNNING,
                progress = overall,
                // Progress summary headers carry no speed/ETA; keep the last value instead of
                // flickering back to "Downloading" between progress lines.
                speed = p.speed.ifBlank { it.speed },
                eta = p.eta.ifBlank { it.eta },
                // A short, human-readable stage ("Downloading video…", "Downloading audio…",
                // "Merging video + audio…") instead of raw yt-dlp/aria2c progress output.
                downloadedText = label.ifBlank { it.downloadedText }
            )
        }
    }

    private fun update(taskId: String, block: (DownloadTask) -> DownloadTask) {
        var before: DownloadTask? = null
        var after: DownloadTask? = null
        _tasks.update { list ->
            list.map {
                if (it.id == taskId) {
                    val updated = block(it)
                    before = it
                    after = updated
                    updated
                } else it
            }
        }
        val old = before ?: return
        val new = after ?: return
        if (new.status == DownloadStatus.COMPLETED || new.status == DownloadStatus.FAILED ||
            new.status == DownloadStatus.CANCELED
        ) {
            progressTrackers.remove(taskId)
        }
        if (!::db.isInitialized) return
        val now = System.currentTimeMillis()
        val terminal = new.status == DownloadStatus.COMPLETED ||
            new.status == DownloadStatus.FAILED || new.status == DownloadStatus.CANCELED
        val statusChanged = old.status != new.status
        val last = lastDbWrite[taskId] ?: 0L
        if (terminal || statusChanged || now - last >= 1000L) {
            lastDbWrite[taskId] = now
            val entity = toEntity(new)
            dbScope.launch { runCatching { db.downloadDao().insert(entity) } }
        }
    }

    private suspend fun updateDb(taskId: String, block: (DownloadTask) -> DownloadTask) {
        val current = _tasks.value.find { it.id == taskId } ?: return
        val updated = block(current)
        _tasks.update { list -> list.map { if (it.id == taskId) updated else it } }
        db.downloadDao().insert(toEntity(updated))
    }

    // ---- Thumbnail-only downloads ------------------------------------------

    private suspend fun runThumbnailDownload(context: Context, taskId: String, task: DownloadTask) {
        val thumbUrl = task.thumbnail
        if (thumbUrl.isNullOrBlank()) {
            update(taskId) {
                it.copy(status = DownloadStatus.FAILED, error = "No thumbnail available for this video.")
            }
            return
        }
        val result = withContext(Dispatchers.IO) {
            runCatching { fetchThumbnail(context, taskId, task.title, thumbUrl) }
        }
        result.fold(
            onSuccess = { path ->
                update(taskId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100f,
                        outputPath = path,
                        error = null,
                        speed = "",
                        eta = "",
                        downloadedText = ""
                    )
                }
                triggerAutoDriveUpload(taskId, path)
            },
            onFailure = { e ->
                autoDriveUploadIds.remove(taskId)
                val stopped = _tasks.value.find { it.id == taskId }?.status.let {
                    it == DownloadStatus.CANCELED || it == DownloadStatus.PAUSED
                }
                if (!stopped) {
                    update(taskId) {
                        it.copy(status = DownloadStatus.FAILED, error = friendlyError(e))
                    }
                }
            }
        )
    }

    // ---- Image-post downloads (Instagram photos) ----------------------------

    private fun isImageFormat(formatId: String?): Boolean =
        formatId != null && (formatId.startsWith(IMAGE_FORMAT_PREFIX) || formatId.startsWith(IMAGES_FORMAT_PREFIX))

    private fun parseImageUrls(formatId: String?): List<String> {
        if (formatId == null) return emptyList()
        return when {
            formatId.startsWith(IMAGE_FORMAT_PREFIX) ->
                listOf(formatId.removePrefix(IMAGE_FORMAT_PREFIX)).filter { it.isNotBlank() }
            formatId.startsWith(IMAGES_FORMAT_PREFIX) -> runCatching {
                val arr = JSONArray(formatId.removePrefix(IMAGES_FORMAT_PREFIX))
                (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            }.getOrDefault(emptyList())
            else -> emptyList()
        }
    }

    private suspend fun runImageDownload(context: Context, taskId: String, task: DownloadTask) {
        val urls = parseImageUrls(task.formatId)
        if (urls.isEmpty()) {
            autoDriveUploadIds.remove(taskId)
            update(taskId) {
                it.copy(status = DownloadStatus.FAILED, error = "No image link found for this post.")
            }
            return
        }
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val baseTitle = DownloadNaming.baseName(task.title, "instagram_${System.currentTimeMillis()}")
                val saved = mutableListOf<String>()
                for ((index, url) in urls.withIndex()) {
                    val stateNow = _tasks.value.find { it.id == taskId }?.status
                    if (stateNow == DownloadStatus.CANCELED) throw RuntimeException("Canceled")
                    if (stateNow == DownloadStatus.PAUSED) throw RuntimeException("Paused")
                    val nameBase = if (urls.size > 1) "${baseTitle}_${index + 1}" else baseTitle
                    val progressBase = index * (100f / urls.size)
                    val progressSpan = 100f / urls.size
                    saved += fetchImageFile(
                        context = context,
                        taskId = taskId,
                        nameBase = nameBase,
                        urlStr = url,
                        referer = if (InstagramImageExtractor.isInstagramUrl(url)) {
                            "https://www.instagram.com/"
                        } else null,
                        progressBase = progressBase,
                        progressSpan = progressSpan
                    )
                }
                saved
            }
        }
        result.fold(
            onSuccess = { paths ->
                update(taskId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100f,
                        outputPath = paths.lastOrNull(),
                        error = null,
                        speed = "",
                        eta = "",
                        downloadedText = ""
                    )
                }
                paths.lastOrNull()?.let { triggerAutoDriveUpload(taskId, it) }
            },
            onFailure = { e ->
                autoDriveUploadIds.remove(taskId)
                val stopped = _tasks.value.find { it.id == taskId }?.status.let {
                    it == DownloadStatus.CANCELED || it == DownloadStatus.PAUSED
                }
                if (!stopped) {
                    update(taskId) {
                        it.copy(status = DownloadStatus.FAILED, error = friendlyError(e))
                    }
                }
            }
        )
    }

    // ---- Fast native downloads using direct URLs captured during analysis ----------

    private fun taskStatus(taskId: String): DownloadStatus? =
        _tasks.value.find { it.id == taskId }?.status

    private fun ensurePreparedActive(taskId: String) {
        when (taskStatus(taskId)) {
            DownloadStatus.CANCELED -> throw RuntimeException("Canceled")
            DownloadStatus.PAUSED -> throw RuntimeException("Paused")
            else -> Unit
        }
    }

    private fun preparedTempDir(context: Context, audio: Boolean): File =
        File(getOutputDir(context, audio), ".prepared").apply { mkdirs() }

    private fun cleanupPreparedTemp(context: Context, task: DownloadTask, keepParts: Boolean) {
        val dir = File(getOutputDir(context, task.isAudioOnly), ".prepared")
        if (!dir.exists()) return
        val id = task.id
        val vName = "v_${id}.part"
        val aName = "a_${id}.part"
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val isPart = file.name.startsWith(vName) || file.name.startsWith(aName)
            val belongs = isPart || file.name.startsWith("out_${id}.")
            if (!belongs) return@forEach
            if (keepParts && isPart) return@forEach
            runCatching { file.delete() }
        }
    }

    private suspend fun runPreparedDownload(
        context: Context,
        taskId: String,
        task: DownloadTask
    ): PreparedOutcome = withContext(Dispatchers.IO) {
        try {
            val path = if (task.mediaIsHls) {
                downloadPreparedHls(context, taskId, task)
            } else {
                downloadPreparedHttp(context, taskId, task)
            }
            val st = taskStatus(taskId)
            if (st != DownloadStatus.RUNNING) {
                cleanupPreparedTemp(context, task, keepParts = st == DownloadStatus.PAUSED)
                return@withContext PreparedOutcome.Stopped
            }
            cleanupPreparedTemp(context, task, keepParts = false)
            PreparedOutcome.Completed(path)
        } catch (t: Throwable) {
            val st = taskStatus(taskId)
            if (st == DownloadStatus.PAUSED || st == DownloadStatus.CANCELED) {
                cleanupPreparedTemp(context, task, keepParts = st == DownloadStatus.PAUSED)
                PreparedOutcome.Stopped
            } else {
                Log.w(TAG, "Fast download failed, falling back to yt-dlp: ${t.message}")
                cleanupPreparedTemp(context, task, keepParts = false)
                PreparedOutcome.Fallback
            }
        }
    }

    private suspend fun downloadPreparedHttp(
        context: Context,
        taskId: String,
        task: DownloadTask
    ): String {
        val outDir = getOutputDir(context, task.isAudioOnly).apply { mkdirs() }
        val prepDir = preparedTempDir(context, task.isAudioOnly)
        val mediaUrl = task.mediaUrl?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: throw RuntimeException("Invalid media link")
        val fid = task.formatId.orEmpty()
        val ua = task.mediaUserAgent?.takeIf { it.isNotBlank() } ?: DIRECT_UA
        val isAudio = task.isAudioOnly || fid.startsWith("audiomp3:") ||
            fid.startsWith("audiom4a:") || fid.startsWith("audioopus:") || fid.startsWith("audio:")

        if (isAudio) {
            val src = File(prepDir, "a_${taskId}.part")
            fetchPreparedPart(taskId, task, mediaUrl, src, 0f, 55f, "Downloading audio…", ua)
            ensurePreparedActive(taskId)
            val ext = resolvePreparedAudioExt(task, fid)
            val out = File(prepDir, "out_${taskId}.$ext")
            val args = buildAudioConvertArgs(src, out, ext, task.mediaSourceCodec)
            runFfmpegWithProgress(taskId, task, args, out, 55f, 44f, "Converting audio…")
            ensurePreparedActive(taskId)
            return finalizePreparedAudio(context, outDir, out, task)
        }

        val audioUrl = task.mediaAudioUrl?.takeIf { it.isNotBlank() }
        if (audioUrl != null) {
            val videoPart = File(prepDir, "v_${taskId}.part")
            val audioPart = File(prepDir, "a_${taskId}.part")
            update(taskId) { it.copy(downloadedText = "Downloading video…", speed = "", eta = "") }
            fetchPreparedPart(taskId, task, mediaUrl, videoPart, 0f, 49.5f, "Downloading video…", ua)
            ensurePreparedActive(taskId)
            fetchPreparedPart(taskId, task, audioUrl, audioPart, 49.5f, 49.5f, "Downloading audio…", ua)
            ensurePreparedActive(taskId)
            val ext = resolvePreparedVideoExt(task, fid)
            val out = File(prepDir, "out_${taskId}.$ext")
            val args = buildMergeArgs(videoPart, audioPart, out, fid, ext)
            runFfmpegWithProgress(taskId, task, args, out, 99f, 1f, mergeStageLabel(task))
            ensurePreparedActive(taskId)
            return finalizePreparedVideo(context, outDir, out, task)
        }

        // Single combined HTTP stream (for example YouTube's 360p MP4 format 18).
        val videoPart = File(prepDir, "v_${taskId}.part")
        update(taskId) { it.copy(downloadedText = "Downloading video…", speed = "", eta = "") }
        fetchPreparedPart(taskId, task, mediaUrl, videoPart, 0f, 99f, "Downloading video…", ua)
        ensurePreparedActive(taskId)
        val ext = resolvePreparedVideoExt(task, fid)
        val out = File(prepDir, "out_${taskId}.$ext")
        if (!videoPart.renameTo(out)) {
            videoPart.copyTo(out, overwrite = true)
            videoPart.delete()
        }
        return finalizePreparedVideo(context, outDir, out, task)
    }

    private suspend fun downloadPreparedHls(
        context: Context,
        taskId: String,
        task: DownloadTask
    ): String {
        val outDir = getOutputDir(context, task.isAudioOnly).apply { mkdirs() }
        val prepDir = preparedTempDir(context, task.isAudioOnly)
        val mediaUrl = task.mediaUrl?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: throw RuntimeException("Invalid media link")
        val fid = task.formatId.orEmpty()
        val isAudio = task.isAudioOnly || fid.startsWith("audiomp3:") ||
            fid.startsWith("audiom4a:") || fid.startsWith("audioopus:") || fid.startsWith("audio:")
        val ext = if (isAudio) resolvePreparedAudioExt(task, fid) else resolvePreparedVideoExt(task, fid)
        val out = File(prepDir, "out_${taskId}.$ext")
        val toast = if (isAudio) "Downloading audio…" else "Downloading video…"
        val args = buildHlsArgs(task, mediaUrl, out, ext, isAudio)
        runFfmpegWithProgress(taskId, task, args, out, 0f, 99f, toast)
        ensurePreparedActive(taskId)
        return if (isAudio) finalizePreparedAudio(context, outDir, out, task)
        else finalizePreparedVideo(context, outDir, out, task)
    }

    private fun resolvePreparedVideoExt(task: DownloadTask, fid: String): String {
        val allowed = setOf("mp4", "webm", "mkv", "mov", "m4v", "3gp")
        val raw = task.mediaExt?.trim()?.lowercase(Locale.US)
        if (raw != null && raw in allowed) return raw
        return if (fid.startsWith("mergewebm:")) "webm" else "mp4"
    }

    private fun resolvePreparedAudioExt(task: DownloadTask, fid: String): String {
        val allowed = setOf("mp3", "m4a", "opus", "wav", "ogg", "aac")
        val raw = task.mediaExt?.trim()?.lowercase(Locale.US)
        if (raw != null && raw in allowed) return raw
        return when {
            fid.startsWith("audiomp3:") -> "mp3"
            fid.startsWith("audiom4a:") -> "m4a"
            fid.startsWith("audioopus:") -> "opus"
            else -> when (task.audioFormat?.lowercase(Locale.US)) {
                "m4a" -> "m4a"
                "opus" -> "opus"
                "wav" -> "wav"
                "ogg" -> "ogg"
                "aac" -> "aac"
                else -> "mp3"
            }
        }
    }

    private fun isAacCodec(codec: String?): Boolean {
        val c = codec?.lowercase(Locale.US) ?: return false
        return c.contains("mp4a") || c.contains("aac")
    }

    private fun isOpusCodec(codec: String?): Boolean {
        val c = codec?.lowercase(Locale.US) ?: return false
        return c.contains("opus")
    }

    private fun audioCodecArgs(ext: String, sourceCodec: String?): List<String> {
        return when (ext.lowercase(Locale.US)) {
            "mp3" -> listOf("-c:a", "libmp3lame", "-q:a", "0")
            "m4a", "mp4", "aac", "m4b" -> if (isAacCodec(sourceCodec)) {
                listOf("-c:a", "copy")
            } else {
                listOf("-c:a", "aac", "-b:a", "192k")
            }
            "opus", "ogg" -> if (isOpusCodec(sourceCodec)) {
                listOf("-c:a", "copy")
            } else {
                listOf("-c:a", "libopus", "-b:a", "160k", "-ar", "48000", "-ac", "2")
            }
            "wav" -> listOf("-c:a", "pcm_s16le")
            else -> listOf("-c:a", "copy")
        }
    }

    private fun buildAudioConvertArgs(
        src: File,
        out: File,
        ext: String,
        sourceCodec: String?
    ): List<String> {
        val args = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "error", "-nostats", "-progress", "pipe:1",
            "-i", src.absolutePath, "-vn", "-map", "0:a:0"
        )
        args += audioCodecArgs(ext, sourceCodec)
        if (ext == "m4a" || ext == "mp4" || ext == "aac" || ext == "m4b") {
            args += listOf("-movflags", "+faststart")
        }
        args += out.absolutePath
        return args
    }

    private fun buildMergeArgs(
        video: File,
        audio: File,
        out: File,
        fid: String,
        ext: String
    ): List<String> {
        val args = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "error", "-nostats", "-progress", "pipe:1",
            "-i", video.absolutePath, "-i", audio.absolutePath,
            "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy"
        )
        args += when {
            fid.startsWith("mergemp3:") ->
                listOf("-c:a", "libmp3lame", "-b:a", "320k", "-ar", "44100", "-ac", "2")
            fid.startsWith("mergeopust:") ->
                listOf("-c:a", "libopus", "-b:a", "160k", "-ar", "48000", "-ac", "2")
            else -> listOf("-c:a", "copy")
        }
        if (ext == "mp4" || ext == "mov" || ext == "m4v") {
            args += listOf("-movflags", "+faststart")
        }
        args += out.absolutePath
        return args
    }

    private fun buildHlsArgs(
        task: DownloadTask,
        mediaUrl: String,
        out: File,
        ext: String,
        isAudio: Boolean
    ): List<String> {
        val ua = task.mediaUserAgent?.takeIf { it.isNotBlank() } ?: DIRECT_UA
        val args = mutableListOf(
            "-y", "-hide_banner", "-loglevel", "error", "-nostats", "-progress", "pipe:1",
            // Fetch HLS segments over multiple connections when possible; single-connection
            // sequential segment downloads are much slower on throttled CDNs.
            "-http_multiple", "1", "-http_persistent", "1",
            "-user_agent", ua
        )
        if (task.url.startsWith("http://", ignoreCase = true) || task.url.startsWith("https://", ignoreCase = true)) {
            args += listOf("-referer", task.url)
        }
        val cert = File(
            File(TanaKosamApp.instance.noBackupFilesDir, "youtubedl-android/packages/python"),
            "usr/etc/tls/cert.pem"
        )
        if (cert.exists()) args += listOf("-ca_file", cert.absolutePath)
        args += listOf("-i", mediaUrl)
        if (isAudio) {
            args += listOf("-vn", "-map", "0:a:0")
            args += audioCodecArgs(ext, task.mediaSourceCodec)
            if (ext == "m4a" || ext == "mp4" || ext == "aac" || ext == "m4b") {
                args += listOf("-movflags", "+faststart")
            }
        } else {
            args += listOf("-map", "0:v:0?", "-map", "0:a:0?", "-c", "copy")
            if (ext == "mp4" || ext == "mov" || ext == "m4v") {
                args += listOf("-movflags", "+faststart")
            }
        }
        args += out.absolutePath
        return args
    }

    private suspend fun runFfmpegWithProgress(
        taskId: String,
        task: DownloadTask,
        args: List<String>,
        out: File,
        progressBase: Float,
        progressSpan: Float,
        stageLabel: String
    ) {
        val durationSec = task.durationSeconds?.takeIf { it > 0 }
        val endUs = durationSec?.let { it * 1_000_000L }
        update(taskId) { t ->
            if (t.status == DownloadStatus.CANCELED || t.status == DownloadStatus.PAUSED) t
            else t.copy(
                progress = progressBase.coerceIn(0f, 99f),
                speed = "",
                eta = "",
                downloadedText = stageLabel
            )
        }
        var lastUpdate = 0L
        val result = TanaKosamApp.instance.engine.runFfmpeg(args, taskId) { line ->
            val current = _tasks.value.find { it.id == taskId }
            when (current?.status) {
                DownloadStatus.CANCELED -> throw RuntimeException("Canceled")
                DownloadStatus.PAUSED -> throw RuntimeException("Paused")
                else -> Unit
            }
            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                update(taskId) { t ->
                    if (t.status == DownloadStatus.RUNNING) t.copy(
                        status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = ""
                    ) else t
                }
                throw RuntimeException("Paused")
            }
            val timeUs = when {
                line.startsWith("out_time_us=") -> line.removePrefix("out_time_us=").trim().toLongOrNull()
                line.startsWith("out_time_ms=") -> line.removePrefix("out_time_ms=").trim().toLongOrNull()
                else -> null
            } ?: return@runFfmpeg
            if (timeUs < 0L) return@runFfmpeg
            val now = System.currentTimeMillis()
            if (now - lastUpdate < 200L && (endUs == null || timeUs < endUs)) return@runFfmpeg
            lastUpdate = now
            val frac = if (durationSec != null) {
                ((timeUs / 1_000_000.0) / durationSec).coerceIn(0.0, 1.0)
            } else 0.5
            val pct = (progressBase + (frac * progressSpan).toFloat()).coerceIn(progressBase, 99.5f)
            update(taskId) { t ->
                if (t.status == DownloadStatus.CANCELED || t.status == DownloadStatus.PAUSED) t
                else t.copy(
                    status = DownloadStatus.RUNNING,
                    progress = maxOf(t.progress, pct),
                    speed = "",
                    eta = "",
                    downloadedText = stageLabel
                )
            }
        }
        result.getOrThrow()
        if (!out.exists() || out.length() <= 0L) throw RuntimeException("Output file is missing")
    }

    private fun updatePreparedPart(
        taskId: String,
        base: Float,
        span: Float,
        done: Long,
        total: Long,
        speedBps: Double,
        stageLabel: String
    ) {
        val fraction = if (total > 0L) (done.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
        val overall = if (total > 0L) {
            (base + fraction * span).toFloat()
        } else {
            if (base <= 0f) 0.1f else base + minOf(0.1f, span)
        }
        val etaSec = if (total > 0L && speedBps > 0.0) {
            ((total - done).coerceAtLeast(0L) / speedBps).toLong()
        } else -1L
        update(taskId) { t ->
            if (t.status == DownloadStatus.CANCELED || t.status == DownloadStatus.PAUSED) t
            else t.copy(
                status = DownloadStatus.RUNNING,
                progress = maxOf(t.progress, overall.coerceIn(0f, 99.5f)),
                speed = if (speedBps > 0.0) formatSpeed(speedBps) else t.speed,
                eta = when {
                    etaSec >= 0L -> formatEta(etaSec)
                    total <= 0L -> ""
                    else -> t.eta
                },
                downloadedText = if (total > 0L) {
                    "$stageLabel ${formatBytesShort(done)} / ${formatBytesShort(total)}"
                } else {
                    "$stageLabel ${formatBytesShort(done)}"
                }
            )
        }
    }

    private suspend fun fetchPreparedPart(
        taskId: String,
        task: DownloadTask,
        urlStr: String,
        dest: File,
        progressBase: Float,
        progressSpan: Float,
        stageLabel: String,
        userAgent: String
    ) {
        dest.parentFile?.mkdirs()
        val ariaResult = runCatching {
            fetchPreparedPartAria2c(
                taskId, task, urlStr, dest, progressBase, progressSpan, stageLabel, userAgent
            )
        }
        if (ariaResult.isSuccess) {
            markPreparedPartDone(taskId, progressBase, progressSpan, stageLabel)
            return
        }
        val ariaError = ariaResult.exceptionOrNull()
        when (taskStatus(taskId)) {
            DownloadStatus.CANCELED -> throw RuntimeException("Canceled")
            DownloadStatus.PAUSED -> throw RuntimeException("Paused")
            else -> Unit
        }
        Log.w(TAG, "aria2c part download failed, retrying with HTTP: ${ariaError?.message}")
        runCatching { dest.delete() }
        runCatching { File(dest.absolutePath + ".aria2").delete() }
        fetchPreparedPartHttp(
            taskId, task, urlStr, dest, progressBase, progressSpan, stageLabel, userAgent
        )
        markPreparedPartDone(taskId, progressBase, progressSpan, stageLabel)
    }

    private fun markPreparedPartDone(
        taskId: String,
        progressBase: Float,
        progressSpan: Float,
        stageLabel: String
    ) {
        val end = (progressBase + progressSpan).coerceIn(0f, 99f)
        update(taskId) { t ->
            if (t.status == DownloadStatus.RUNNING && t.progress < end) {
                t.copy(progress = end, speed = "", eta = "", downloadedText = stageLabel)
            } else {
                t
            }
        }
    }

    /**
     * Downloads one prepared stream with the bundled aria2c using many parallel range
     * connections. googlevideo-style CDNs throttle a single connection to well under 1 MB/s,
     * while 16 connections saturate the link (this is what the yt-dlp path used before).
     * Partial progress and aria2c's .aria2 control file are kept on pause so Range resume is
     * safe; a partial file without its control file is discarded and restarted.
     */
    private suspend fun fetchPreparedPartAria2c(
        taskId: String,
        task: DownloadTask,
        urlStr: String,
        dest: File,
        progressBase: Float,
        progressSpan: Float,
        stageLabel: String,
        userAgent: String
    ) {
        val ctrl = File(dest.absolutePath + ".aria2")
        if (dest.exists() && !ctrl.exists()) {
            runCatching { dest.delete() }
        }
        val args = ArrayList<String>()
        args += "--no-conf=true"
        args += "--summary-interval=1"
        args += "--show-console-readout=false"
        args += "--console-log-level=warn"
        args += "--max-connection-per-server=16"
        args += "--split=16"
        args += "--min-split-size=1M"
        args += "--file-allocation=none"
        args += "--allow-overwrite=true"
        args += "--auto-file-renaming=false"
        args += "--continue=true"
        args += "--retry-wait=2"
        args += "--max-tries=5"
        args += "--timeout=30"
        args += "--connect-timeout=20"
        args += "--user-agent=$userAgent"
        if (task.url.startsWith("http://", ignoreCase = true) ||
            task.url.startsWith("https://", ignoreCase = true)
        ) {
            args += "--referer=${task.url}"
        }
        val cert = File(
            File(TanaKosamApp.instance.noBackupFilesDir, "youtubedl-android/packages/python"),
            "usr/etc/tls/cert.pem"
        )
        if (cert.exists()) args += "--ca-certificate=${cert.absolutePath}"
        args += "-d"
        args += dest.parentFile?.absolutePath ?: "."
        args += "-o"
        args += dest.name
        args += urlStr

        val result = TanaKosamApp.instance.engine.runAria2c(args, taskId) { rawLine ->
            val line = rawLine.replace(ANSI_ESCAPE_REGEX, "")
            when (taskStatus(taskId)) {
                DownloadStatus.CANCELED -> throw RuntimeException("Canceled")
                DownloadStatus.PAUSED -> throw RuntimeException("Paused")
                else -> Unit
            }
            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                update(taskId) { t ->
                    if (t.status == DownloadStatus.RUNNING) {
                        t.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
                    } else t
                }
                throw RuntimeException("Paused")
            }
            val m = ARIA2C_SUMMARY_REGEX.find(line) ?: return@runAria2c
            val done = parseAria2cBytes(m.groupValues[1], m.groupValues[2])
            val total = parseAria2cBytes(m.groupValues[3], m.groupValues[4])
            val speedBps = parseAria2cBytes(m.groupValues[6], m.groupValues[7]).toDouble()
            updatePreparedPart(
                taskId, progressBase, progressSpan, done, total, speedBps, stageLabel
            )
        }
        result.getOrThrow()
        if (!dest.exists() || dest.length() <= 0L) throw RuntimeException("Downloaded file is empty")
        runCatching { ctrl.delete() }
    }

    private fun parseAria2cBytes(num: String, unit: String): Long {
        val n = num.toDoubleOrNull() ?: return 0L
        val mult = when (unit.uppercase(Locale.US)) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024
            "G" -> 1024.0 * 1024 * 1024
            "T" -> 1024.0 * 1024 * 1024 * 1024
            else -> 1.0
        }
        return (n * mult).toLong().coerceAtLeast(0L)
    }

    private fun fetchPreparedPartHttp(
        taskId: String,
        task: DownloadTask,
        urlStr: String,
        dest: File,
        progressBase: Float,
        progressSpan: Float,
        stageLabel: String,
        userAgent: String
    ) {
        dest.parentFile?.mkdirs()
        var existing = if (dest.exists()) dest.length() else 0L
        var current = urlStr
        var redirects = 0
        var noRangeRetried = false
        while (true) {
            ensurePreparedActive(taskId)
            if (redirects > 6) throw RuntimeException("Too many redirects")
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20000
                readTimeout = 30000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                if (task.url.startsWith("http://", ignoreCase = true) ||
                    task.url.startsWith("https://", ignoreCase = true)
                ) {
                    setRequestProperty("Referer", task.url)
                }
                if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
            }
            val code = try {
                c.responseCode
            } catch (e: Exception) {
                c.disconnect()
                throw e
            }
            if (code in 300..399) {
                val location = c.getHeaderField("Location")
                c.disconnect()
                if (location.isNullOrBlank()) throw RuntimeException("HTTP Error $code")
                current = URL(URL(current), location).toString()
                redirects++
                continue
            }
            if (code == 416) {
                val total = c.getHeaderField("Content-Range")
                    ?.substringAfterLast('/')?.trim()?.toLongOrNull()
                c.disconnect()
                if (existing > 0L && total != null && total > 0L && existing >= total) {
                    // The part was already complete when the task was paused.
                    updatePreparedPart(
                        taskId, progressBase, progressSpan, existing, total, 0.0, stageLabel
                    )
                    return
                }
                if (existing > 0L && !noRangeRetried) {
                    noRangeRetried = true
                    runCatching { dest.delete() }
                    existing = 0L
                    continue
                }
                throw RuntimeException("Download range not satisfiable")
            }
            if (code !in 200..299) {
                c.disconnect()
                throw RuntimeException("HTTP Error $code")
            }
            try {
                val servedPartial = code == 206 && existing > 0L
                val offset = if (servedPartial) existing else 0L
                if (!servedPartial && existing > 0L) existing = 0L
                val total = when {
                    servedPartial -> parseContentRangeTotal(c.getHeaderField("Content-Range"))
                        ?: c.contentLengthLong.takeIf { it > 0L }?.let { it + offset }
                        ?: -1L
                    else -> c.contentLengthLong.takeIf { it > 0L } ?: -1L
                }
                val sessionStarted = System.currentTimeMillis()
                c.inputStream.use { input ->
                    FileOutputStream(dest, offset > 0L).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = offset
                        var lastBytes = offset
                        var lastTime = 0L
                        while (true) {
                            val st = taskStatus(taskId)
                            if (st == DownloadStatus.CANCELED) throw RuntimeException("Canceled")
                            if (st == DownloadStatus.PAUSED) throw RuntimeException("Paused")
                            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                                update(taskId) { t ->
                                    if (t.status == DownloadStatus.RUNNING) {
                                        t.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
                                    } else t
                                }
                                throw RuntimeException("Paused")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            val isFinalChunk = total > 0L && done >= total
                            if (lastTime == 0L || now - lastTime >= 150L || isFinalChunk) {
                                val elapsed = (now - sessionStarted).coerceAtLeast(1L)
                                val avgBps = (done - offset) * 1000.0 / elapsed
                                val instBps = if (lastTime > 0L && now > lastTime) {
                                    (done - lastBytes) * 1000.0 / (now - lastTime)
                                } else avgBps
                                val speedBps = if (instBps > 0) instBps else avgBps
                                lastBytes = done
                                lastTime = now
                                updatePreparedPart(
                                    taskId, progressBase, progressSpan, done, total, speedBps, stageLabel
                                )
                            }
                        }
                    }
                }
                if (total > 0L && dest.length() < total) {
                    throw RuntimeException("Download incomplete")
                }
                if (total > 0L) {
                    updatePreparedPart(
                        taskId, progressBase, progressSpan, dest.length(), total, 0.0, stageLabel
                    )
                }
                return
            } finally {
                c.disconnect()
            }
        }
    }

    private fun finalizePreparedVideo(
        context: Context,
        outDir: File,
        staged: File,
        task: DownloadTask
    ): String {
        if (!staged.exists() || staged.length() <= 0L) throw RuntimeException("Empty output file")
        val safeTitle = DownloadNaming.baseName(task.title, "video_${System.currentTimeMillis()}")
        val labelQuality = DownloadNaming.qualityFromLabel(task.formatLabel)
        val stem = DownloadNaming.finalVideoStem(safeTitle, labelQuality, null)
        val ext = staged.extension.ifBlank { "mp4" }
        val finalFile = uniqueFile(outDir, "$stem.$ext")
        if (!staged.renameTo(finalFile)) {
            staged.copyTo(finalFile, overwrite = true)
            staged.delete()
        }
        return moveToPublicIfNeeded(context, finalFile.absolutePath, false)
    }

    private fun finalizePreparedAudio(
        context: Context,
        outDir: File,
        staged: File,
        task: DownloadTask
    ): String {
        if (!staged.exists() || staged.length() <= 0L) throw RuntimeException("Empty output file")
        val safeTitle = DownloadNaming.baseName(task.title, "audio_${System.currentTimeMillis()}")
        val ext = staged.extension.ifBlank { "mp3" }
        val finalFile = uniqueFile(outDir, "$safeTitle.$ext")
        if (!staged.renameTo(finalFile)) {
            staged.copyTo(finalFile, overwrite = true)
            staged.delete()
        }
        return moveToPublicIfNeeded(context, finalFile.absolutePath, true)
    }

    // ---- Direct media-link downloads (native HTTP, byte-accurate progress) ----

    /**
     * Downloads a link that points straight at a video/audio file (see [DirectLinkSupport]).
     * A native streaming GET gives smooth byte-based progress, speed and ETA instead of
     * yt-dlp's generic extractor, which hides progress on small files and cannot
     * post-process extension-less direct downloads.
     */
    private suspend fun runDirectDownload(context: Context, taskId: String, task: DownloadTask) {
        val urlStr = task.formatId.orEmpty().removePrefix(DIRECT_FORMAT_PREFIX)
        if (!urlStr.startsWith("http://", ignoreCase = true) &&
            !urlStr.startsWith("https://", ignoreCase = true)
        ) {
            update(taskId) {
                it.copy(status = DownloadStatus.FAILED, error = "Invalid direct download link.")
            }
            return
        }
        val result = withContext(Dispatchers.IO) {
            runCatching { fetchDirectFile(context, taskId, task, urlStr) }
        }
        result.fold(
            onSuccess = { path ->
                update(taskId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100f,
                        outputPath = path,
                        error = null,
                        speed = "",
                        eta = "",
                        downloadedText = ""
                    )
                }
                triggerAutoDriveUpload(taskId, path)
            },
            onFailure = { e ->
                autoDriveUploadIds.remove(taskId)
                val stopped = _tasks.value.find { it.id == taskId }?.status.let {
                    it == DownloadStatus.CANCELED || it == DownloadStatus.PAUSED
                }
                if (!stopped) {
                    update(taskId) {
                        it.copy(status = DownloadStatus.FAILED, error = friendlyError(e))
                    }
                }
            }
        )
    }

    private fun fetchDirectFile(
        context: Context,
        taskId: String,
        task: DownloadTask,
        urlStr: String
    ): String {
        val tmpDir = File(context.cacheDir, "direct").apply { mkdirs() }
        val tmp = File(tmpDir, "dl_${taskId}.part")
        val existing = if (tmp.exists()) tmp.length() else 0L
        var current = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        while (redirects <= 6) {
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20000
                readTimeout = 30000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", DIRECT_UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "identity")
                if (task.url.startsWith("http://", true) || task.url.startsWith("https://", true)) {
                    setRequestProperty("Referer", task.url)
                }
                if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val location = c.getHeaderField("Location")
                c.disconnect()
                if (location.isNullOrBlank()) throw RuntimeException("HTTP Error $code")
                current = URL(URL(current), location).toString()
                redirects++
                continue
            }
            if (code == 416) {
                c.disconnect()
                runCatching { tmp.delete() }
                throw RuntimeException("Download part expired. Tap Retry to restart.")
            }
            if (code !in 200..299) {
                c.disconnect()
                throw RuntimeException("HTTP Error $code")
            }
            conn = c
            break
        }
        val c = conn ?: throw RuntimeException("Too many redirects")
        try {
            val servedPartial = c.responseCode == 206 && existing > 0L
            val offset = if (servedPartial) existing else 0L
            val total = when {
                servedPartial -> parseContentRangeTotal(c.getHeaderField("Content-Range"))
                    ?: c.contentLengthLong.takeIf { it > 0L }?.let { it + offset }
                    ?: -1L
                else -> c.contentLengthLong.takeIf { it > 0L } ?: -1L
            }
            val outDir = getOutputDir(context, task.isAudioOnly)
            if (!outDir.exists()) outDir.mkdirs()
            val ext = DirectLinkSupport.resolveExtension(
                c.contentType,
                c.getHeaderField("Content-Disposition"),
                current,
                if (task.isAudioOnly) "mp3" else "mp4"
            )
            val nameBase = DownloadNaming.baseName(task.title, "download_${System.currentTimeMillis()}")
            val sessionStarted = System.currentTimeMillis()
            try {
                c.inputStream.use { input ->
                    FileOutputStream(tmp, offset > 0L).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = offset
                        var lastBytes = offset
                        var lastTime = sessionStarted
                        while (true) {
                            val stateNow = _tasks.value.find { it.id == taskId }?.status
                            if (stateNow == DownloadStatus.CANCELED) throw RuntimeException("Canceled")
                            if (stateNow == DownloadStatus.PAUSED) throw RuntimeException("Paused")
                            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                                update(taskId) { t ->
                                    if (t.status == DownloadStatus.RUNNING) {
                                        t.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
                                    } else t
                                }
                                throw RuntimeException("Paused")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            val isFinalChunk = total > 0L && done >= total
                            if (now - lastTime >= 150L || isFinalChunk) {
                                val elapsed = (now - sessionStarted).coerceAtLeast(1L)
                                val avgBps = (done - offset) * 1000.0 / elapsed
                                val instBps = if (now > lastTime) {
                                    (done - lastBytes) * 1000.0 / (now - lastTime)
                                } else avgBps
                                val speedBps = if (instBps > 0) instBps else avgBps
                                val pct = if (total > 0L) {
                                    (done * 100.0 / total).toFloat().coerceIn(0f, 100f)
                                } else 0f
                                val etaSec = if (total > 0L && speedBps > 0) {
                                    ((total - done) / speedBps).toLong().coerceAtLeast(0L)
                                } else -1L
                                lastBytes = done
                                lastTime = now
                                update(taskId) { t ->
                                    if (t.status == DownloadStatus.CANCELED || t.status == DownloadStatus.PAUSED) t
                                    else t.copy(
                                        status = DownloadStatus.RUNNING,
                                        progress = if (total > 0L) pct else t.progress,
                                        speed = formatSpeed(speedBps),
                                        eta = if (etaSec >= 0L) formatEta(etaSec) else "",
                                        downloadedText = if (total > 0L) {
                                            "${formatBytesShort(done)} / ${formatBytesShort(total)}"
                                        } else formatBytesShort(done)
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                val stateNow = _tasks.value.find { it.id == taskId }?.status
                // Keep the partial file when paused so Resume can continue with a Range request.
                if (stateNow != DownloadStatus.PAUSED) runCatching { tmp.delete() }
                throw e
            }
            val stateNow = _tasks.value.find { it.id == taskId }?.status
            if (stateNow == DownloadStatus.PAUSED) throw RuntimeException("Paused")
            if (total > 0L && tmp.length() < total) {
                throw RuntimeException("Download incomplete. Tap Resume to continue.")
            }
            val staged = uniqueFile(outDir, "$nameBase.$ext")
            if (!tmp.renameTo(staged)) {
                tmp.copyTo(staged, overwrite = true)
                tmp.delete()
            }
            return moveToPublicIfNeeded(context, staged.absolutePath, task.isAudioOnly)
        } finally {
            c.disconnect()
        }
    }

    private fun parseContentRangeTotal(header: String?): Long? =
        header?.substringAfterLast('/')?.trim()?.toLongOrNull()?.takeIf { it > 0L }

    private fun formatBytesShort(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun triggerAutoDriveUpload(taskId: String, path: String?) {
        if (path.isNullOrBlank()) return
        if (autoDriveUploadIds.remove(taskId)) {
            DriveManager.upload(taskId, path)
        }
    }

    private fun fetchThumbnail(context: Context, taskId: String, title: String, urlStr: String): String {
        val safeTitle = DownloadNaming.baseName(title, "thumbnail")
        return fetchImageFile(
            context = context,
            taskId = taskId,
            nameBase = "${safeTitle}_thumbnail",
            urlStr = urlStr,
            referer = null,
            progressBase = 0f,
            progressSpan = 100f
        )
    }

    /** Downloads a single image (thumbnail cover or Instagram photo) into Pictures/TanaKosam. */
    private fun fetchImageFile(
        context: Context,
        taskId: String,
        nameBase: String,
        urlStr: String,
        referer: String?,
        progressBase: Float,
        progressSpan: Float
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
            )
            setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP Error $code")
            val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
            val total = conn.contentLengthLong
            val tmpDir = File(context.cacheDir, "thumbnails").apply { mkdirs() }
            val tmp = File(tmpDir, "img_${taskId}_${System.nanoTime()}.part")
            try {
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(32 * 1024)
                        var done = 0L
                        var lastPct = -1
                        var lastTime = 0L
                        var lastBytes = 0L
                        while (true) {
                            val stateNow = _tasks.value.find { it.id == taskId }?.status
                            if (stateNow == DownloadStatus.CANCELED) throw RuntimeException("Canceled")
                            if (stateNow == DownloadStatus.PAUSED) throw RuntimeException("Paused")
                            if (autoDriveUploadIds.contains(taskId) && !DriveManager.isOnUnmeteredNetwork()) {
                                update(taskId) { t ->
                                    if (t.status == DownloadStatus.RUNNING) {
                                        t.copy(status = DownloadStatus.PAUSED, speed = "", eta = "", downloadedText = "")
                                    } else t
                                }
                                throw RuntimeException("Paused")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            val nowMs = System.currentTimeMillis()
                            val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else -1
                            if (nowMs - lastTime > 150L || pct != lastPct) {
                                val speedBps = if (lastTime > 0L && nowMs > lastTime) {
                                    (done - lastBytes).toDouble() * 1000.0 / (nowMs - lastTime)
                                } else 0.0
                                lastPct = pct
                                lastTime = nowMs
                                lastBytes = done
                                val overall = if (total > 0L) {
                                    (progressBase + (pct / 100f) * progressSpan).coerceIn(0f, 100f)
                                } else progressBase
                                update(taskId) { t ->
                                    if (t.status == DownloadStatus.CANCELED || t.status == DownloadStatus.PAUSED) t
                                    else t.copy(
                                        status = DownloadStatus.RUNNING,
                                        progress = overall,
                                        speed = if (speedBps > 0) formatSpeed(speedBps) else t.speed,
                                        eta = if (speedBps > 0 && total > 0L) {
                                            formatEta(((total - done) / speedBps).toLong().coerceAtLeast(0))
                                        } else t.eta,
                                        downloadedText = if (total > 0L) {
                                            "${formatBytesShort(done)} / ${formatBytesShort(total)}"
                                        } else formatBytesShort(done)
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
            val path = urlStr.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            val ext = when {
                contentType.contains("png") || path.endsWith(".png") -> "png"
                contentType.contains("webp") || path.endsWith(".webp") -> "webp"
                contentType.contains("gif") || path.endsWith(".gif") -> "gif"
                else -> "jpg"
            }
            val appDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir,
                "TanaKosam"
            ).apply { mkdirs() }
            val staged = uniqueFile(appDir, "$nameBase.$ext")
            if (!tmp.renameTo(staged)) {
                tmp.copyTo(staged, overwrite = true)
                tmp.delete()
            }
            return moveImageToPublicIfNeeded(context, staged.absolutePath)
        } finally {
            conn.disconnect()
        }
    }

    private fun formatSpeed(bytesPerSec: Double): String {
        return when {
            bytesPerSec >= 1024 * 1024 -> String.format(Locale.US, "%.2f MiB/s", bytesPerSec / (1024 * 1024))
            bytesPerSec >= 1024 -> String.format(Locale.US, "%.1f KiB/s", bytesPerSec / 1024)
            else -> String.format(Locale.US, "%.0f B/s", bytesPerSec)
        }
    }

    private fun formatEta(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun moveImageToPublicIfNeeded(context: Context, sourcePath: String): String {
        val src = File(sourcePath)
        if (!src.exists()) return sourcePath
        val lower = src.name.lowercase(Locale.US)
        val mime = when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            else -> "image/jpeg"
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/TanaKosam")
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
                val publicBase = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                val destDir = File(publicBase, "TanaKosam")
                if (!destDir.exists()) destDir.mkdirs()
                val dest = uniqueFile(destDir, src.name)
                src.copyTo(dest, overwrite = false)
                runCatching { src.delete() }
                dest.absolutePath
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore image move failed, keeping app path", e)
            sourcePath
        }
    }

    private fun getOutputDir(context: Context, audio: Boolean): File {
        val base = context.getExternalFilesDir(if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES)
            ?: context.filesDir
        return File(base, "TanaKosam")
    }

    private fun sanitizeFileName(name: String): String = DownloadNaming.sanitize(name)

    private fun parsePrintedHeight(output: String): Int? =
        output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("__HEIGHT__") }
            ?.removePrefix("__HEIGHT__")
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it in 144..8640 }

    /** Renames a downloaded video to "<title> <height>p.<ext>" (no video id or codec text). */
    private fun renameVideoWithQuality(
        path: String,
        base: String,
        labelQuality: String?,
        actualHeight: Int?
    ): String {
        val src = File(path)
        if (!src.exists()) return path
        val ext = src.extension
        val stem = DownloadNaming.finalVideoStem(base, labelQuality, actualHeight)
        val desired = if (ext.isBlank()) stem else "$stem.$ext"
        if (src.name == desired) return path
        val dir = src.parentFile ?: return path
        val target = uniqueFile(dir, desired)
        return if (src.renameTo(target)) target.absolutePath else path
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
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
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
            msg.contains("members-only", ignoreCase = true) ||
                msg.contains("members only", ignoreCase = true) ->
                "This video is members-only on YouTube and needs the member's cookies."
            msg.contains("not a bot", ignoreCase = true) ->
                "YouTube blocked this download with a sign-in check. Please try again in a moment."
            msg.contains("confirm your age", ignoreCase = true) ||
                msg.contains("age-restricted", ignoreCase = true) ->
                "This video is age-restricted on YouTube. Please try again or save your own cookies in Settings."
            msg.contains("Sign in", ignoreCase = true) ||
                msg.contains("Please sign in", ignoreCase = true) ->
                "YouTube requires sign-in for this download. Please try again or save your own cookies in Settings."
            msg.contains("HTTP Error 403", ignoreCase = true) -> "Access denied (403)."
            msg.contains("Unable to download webpage", ignoreCase = true) -> "Network error. Check your connection."
            else -> msg.ifBlank { "Download failed." }
        }
    }
}