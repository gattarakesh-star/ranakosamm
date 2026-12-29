package com.tanakosam.downloader.data.drive

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import com.tanakosam.downloader.BuildConfig
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.download.service.DownloadService
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class UploadStatus { UPLOADING, NEEDS_MOBILE_CONFIRMATION, UPLOADED, FAILED }

data class DriveUploadState(
    val taskId: String,
    val status: UploadStatus,
    val progress: Float = 0f,
    val error: String? = null,
    val remotePath: String? = null
)

data class DriveStatus(
    val connected: Boolean = false,
    val quotaText: String? = null,
    val error: String? = null
)

sealed class DriveAuthState {
    object Idle : DriveAuthState()
    object Starting : DriveAuthState()
    data class WaitingForBrowser(val url: String) : DriveAuthState()
    object Finishing : DriveAuthState()
    object Success : DriveAuthState()
    data class Error(val message: String) : DriveAuthState()
}

/**
 * Google Drive uploads via the bundled rclone binary (jniLibs/arm64-v8a/librclone.so, an
 * Android/arm64 build of rclone 1.76.1).
 *
 * - Sign in: runs `rclone authorize "drive"` inside the app; rclone serves the OAuth callback
 *   on 127.0.0.1:53682, we open the printed URL in the browser and capture the token rclone
 *   prints when Google redirects back. Works on the phone alone.
 * - Or paste a token JSON produced by `rclone authorize "drive"` on another machine.
 * - Uploads: `rclone copyto <file> gdrive:TanaKosam/<name>` with JSON stats logs for progress.
 */
object DriveManager {
    private const val TAG = "DriveManager"
    private const val REMOTE = "gdrive"
    private const val REMOTE_FOLDER = "TanaKosam"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var appContext: Context? = null
    @Volatile private var authProcess: Process? = null
    @Volatile private var authGeneration = 0

    private val _status = MutableStateFlow(DriveStatus())
    val status: StateFlow<DriveStatus> = _status.asStateFlow()

    private val _auth = MutableStateFlow<DriveAuthState>(DriveAuthState.Idle)
    val auth: StateFlow<DriveAuthState> = _auth.asStateFlow()

    private val _uploads = MutableStateFlow<Map<String, DriveUploadState>>(emptyMap())
    val uploads: StateFlow<Map<String, DriveUploadState>> = _uploads.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun ctx(): Context = appContext
        ?: throw IllegalStateException("DriveManager not initialized")

    private fun rcloneFile(): File =
        File(ctx().applicationInfo.nativeLibraryDir, "librclone.so")

    private fun configDir(): File = File(ctx().filesDir, "rclone")
    private fun configFile(): File = File(configDir(), "rclone.conf")
    private fun homeDir(): File = File(configDir(), "home")

    // Tana Kosam's own Google OAuth "Desktop app" client. Without this, rclone uses its
    // shared client id, which Google rate-limits (HTTP 403 rate_limit_exceeded) and is being
    // retired during 2026.
    private fun ownClientId(): String = BuildConfig.DRIVE_CLIENT_ID.trim()
    private fun ownClientSecret(): String = BuildConfig.DRIVE_CLIENT_SECRET.trim()
    private fun hasOwnClient(): Boolean = ownClientId().isNotEmpty() && ownClientSecret().isNotEmpty()

    fun isAvailable(): Boolean = runCatching {
        val f = rcloneFile()
        f.exists() && f.length() > 1_000_000L
    }.getOrDefault(false)

    fun hasConfig(): Boolean = runCatching {
        val f = configFile()
        f.exists() && f.length() > 0 && f.readText().contains("[$REMOTE]")
    }.getOrDefault(false)

    fun refreshStatus() {
        if (appContext == null) return
        scope.launch {
            if (!isAvailable()) {
                _status.value = DriveStatus(connected = false, error = "rclone component missing")
                return@launch
            }
            if (!hasConfig()) {
                _status.value = DriveStatus(connected = false)
                return@launch
            }
            val res = runRclone(listOf("about", "$REMOTE:", "--json"), timeoutSec = 30)
            if (res.exit == 0) {
                _status.value = DriveStatus(connected = true, quotaText = parseQuota(res.output))
            } else {
                _status.value = DriveStatus(
                    connected = false,
                    error = summarizeError(res.output).ifBlank { "Google Drive is not connected" }
                )
            }
        }
    }

    /** Runs `rclone authorize "drive"` and opens the Google sign-in page in the browser. */
    fun startBrowserAuth() {
        if (appContext == null) return
        val current = _auth.value
        if (current == DriveAuthState.Starting || current == DriveAuthState.Finishing ||
            current is DriveAuthState.WaitingForBrowser
        ) return
        val generation = ++authGeneration
        _auth.value = DriveAuthState.Starting
        // Keep the process alive while the browser is in front; otherwise Android's app
        // freezer can freeze rclone's localhost callback server, making the browser's redirect
        // fail with "site can't be reached".
        startAuthService()
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { runBrowserAuthBlocking(generation) }
            }
            if (generation == authGeneration) {
                result.fold(
                    onSuccess = { state -> _auth.value = state },
                    onFailure = { e ->
                        _auth.value = DriveAuthState.Error(e.message ?: "Google sign-in failed")
                    }
                )
                stopAuthService()
            }
        }
    }

    private fun startAuthService() {
        runCatching {
            ContextCompat.startForegroundService(ctx(), Intent(ctx(), DriveAuthService::class.java))
        }.onFailure { Log.w(TAG, "Could not start Drive auth service", it) }
    }

    private fun stopAuthService() {
        runCatching { ctx().stopService(Intent(ctx(), DriveAuthService::class.java)) }
    }

    private fun runBrowserAuthBlocking(generation: Int): DriveAuthState {
        if (!isAvailable()) throw RuntimeException("rclone component is missing")
        configDir().mkdirs()
        homeDir().mkdirs()
        val authArgs = mutableListOf("authorize", "drive")
        if (hasOwnClient()) {
            authArgs += ownClientId()
            authArgs += ownClientSecret()
        }
        authArgs += "--auth-no-open-browser"
        val pb = ProcessBuilder(
            listOf(rcloneFile().absolutePath, "--config", configFile().absolutePath) + authArgs
        )
        pb.redirectErrorStream(true)
        applyEnv(pb)
        val proc = pb.start()
        authProcess = proc

        var opened = false
        val output = StringBuilder()
        var watch: Thread? = null
        try {
            val timeout = Thread {
                try {
                    if (!proc.waitFor(10, TimeUnit.MINUTES)) {
                        Log.w(TAG, "rclone authorize timed out")
                        proc.destroy()
                    }
                } catch (_: InterruptedException) {
                }
            }
            timeout.isDaemon = true
            timeout.start()
            watch = timeout

            proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (generation != authGeneration) {
                        proc.destroy()
                        throw RuntimeException("Google sign-in was cancelled")
                    }
                    if (output.length < 16_000) output.appendLine(line)
                    if (!opened) {
                        val url = AUTH_URL_REGEX.find(line)?.value
                        if (url != null) {
                            opened = true
                            _auth.value = DriveAuthState.WaitingForBrowser(url)
                            if (!openBrowser(url)) {
                                proc.destroy()
                                throw RuntimeException("No browser found to sign in to Google")
                            }
                        }
                    }
                }
            }
            val exit = if (proc.waitFor(10, TimeUnit.SECONDS)) proc.exitValue() else -1
            if (exit != 0) {
                val detail = summarizeError(output.toString())
                throw RuntimeException(detail.ifBlank { "Google sign-in was cancelled" })
            }
            val token = extractToken(output.toString())
                ?: throw RuntimeException("Google sign-in did not return a token")
            saveConfig(token)
            verifyOrThrow(token)
            _status.value = DriveStatus(connected = true, quotaText = fetchQuota())
            return DriveAuthState.Success
        } finally {
            if (authProcess === proc) authProcess = null
            watch?.interrupt()
            if (proc.isAlive) proc.destroy()
        }
    }

    fun cancelBrowserAuth() {
        authGeneration++
        authProcess?.let { if (it.isAlive) it.destroy() }
        authProcess = null
        stopAuthService()
        if (_auth.value is DriveAuthState.Starting ||
            _auth.value is DriveAuthState.WaitingForBrowser ||
            _auth.value is DriveAuthState.Finishing
        ) {
            _auth.value = DriveAuthState.Idle
        }
    }

    /** Connects with a token JSON copied from `rclone authorize "drive"` on another device. */
    fun connectWithToken(raw: String) {
        if (appContext == null) return
        _auth.value = DriveAuthState.Starting
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val token = extractTokenFromPasted(raw)
                        ?: throw RuntimeException("That is not an rclone token JSON")
                    configDir().mkdirs()
                    homeDir().mkdirs()
                    // Pasted tokens usually come from `rclone authorize "drive"` with rclone's
                    // default client, so only the in-app browser flow uses our own client.
                    saveConfig(token, useOwnClient = false)
                    try {
                        verifyOrThrow(token)
                    } catch (e: Throwable) {
                        configFile().delete()
                        throw e
                    }
                    _status.value = DriveStatus(connected = true, quotaText = fetchQuota())
                }
            }
            _auth.value = result.fold(
                onSuccess = { DriveAuthState.Success },
                onFailure = { DriveAuthState.Error(it.message ?: "Could not connect Google Drive") }
            )
        }
    }

    fun disconnect() {
        runCatching { configFile().delete() }
        _status.value = DriveStatus(connected = false)
        _auth.value = DriveAuthState.Idle
        _uploads.value = emptyMap()
    }

    /** Forgets the browser-auth result once the settings screen has shown it. */
    fun resetAuthState() {
        if (_auth.value is DriveAuthState.Success || _auth.value is DriveAuthState.Error) {
            _auth.value = DriveAuthState.Idle
        }
    }

    // ---- Upload ---------------------------------------------------------

    /**
     * True when the active connection is metered (mobile data, metered hotspot, etc.).
     * Google Drive uploads on such a connection can use a lot of the user's data plan, so
     * we ask before starting unless the user disabled the warning or confirmed this upload.
     */
    private fun isOnMeteredNetwork(): Boolean = runCatching {
        val cm = ctx().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    /**
     * True when the active connection is Wi-Fi (or another unmetered network).
     * Details uses this to keep "Upload to Google Drive" from downloading/uploading
     * over the user's mobile data plan.
     */
    fun isOnUnmeteredNetwork(): Boolean = runCatching {
        val cm = ctx().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    private fun shouldAskBeforeMobileUpload(): Boolean = runCatching {
        TanaKosamApp.instance.settings.askMobileDataForDriveUpload
    }.getOrDefault(true)

    fun upload(taskId: String, outputPath: String, allowMetered: Boolean = false) {
        if (appContext == null) return
        if (_uploads.value[taskId]?.status == UploadStatus.UPLOADING) return
        if (!allowMetered && shouldAskBeforeMobileUpload() && isOnMeteredNetwork()) {
            _uploads.update {
                it + (taskId to DriveUploadState(
                    taskId = taskId,
                    status = UploadStatus.NEEDS_MOBILE_CONFIRMATION,
                    progress = 0f,
                    error = "You're on mobile data. Uploading to Google Drive will use your internet data."
                ))
            }
            return
        }
        _uploads.update {
            it + (taskId to DriveUploadState(taskId, UploadStatus.UPLOADING, 0f))
        }
        DownloadService.start(ctx())
        scope.launch {
            // rclone reports real byte stats, but they can pause for several seconds while
            // Google Drive buffers a resumable chunk. Gently creep forward between stats so
            // the upload bar never sits frozen at one number; real stats always win.
            val startedAt = System.currentTimeMillis()
            val ticker = scope.launch {
                while (true) {
                    delay(1200)
                    val cur = _uploads.value[taskId]
                    if (cur == null || cur.status != UploadStatus.UPLOADING) break
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                    val estimate = (2.0 + 96.0 * (1.0 - kotlin.math.exp(-elapsed / 45000.0)))
                        .toFloat().coerceAtMost(98.5f)
                    if (estimate > cur.progress + 0.2f) {
                        _uploads.update { map ->
                            val now = map[taskId]
                            if (now != null && now.status == UploadStatus.UPLOADING) {
                                map + (taskId to now.copy(progress = maxOf(now.progress, estimate)))
                            } else map
                        }
                    }
                }
            }
            val result = try {
                runCatching {
                    if (!isAvailable()) throw RuntimeException("rclone component is missing")
                    if (!hasConfig()) throw RuntimeException("Connect Google Drive in Settings first")
                    doUpload(taskId, outputPath)
                }
            } finally {
                ticker.cancel()
            }
            _uploads.update { map ->
                val state = result.fold(
                    onSuccess = { remote ->
                        DriveUploadState(
                            taskId = taskId,
                            status = UploadStatus.UPLOADED,
                            progress = 100f,
                            remotePath = remote
                        )
                    },
                    onFailure = { e ->
                        DriveUploadState(
                            taskId = taskId,
                            status = UploadStatus.FAILED,
                            progress = 0f,
                            error = e.message ?: "Upload failed"
                        )
                    }
                )
                map + (taskId to state)
            }
        }
    }

    /** Dismisses the mobile-data confirmation prompt and returns the card to "Upload to Drive". */
    fun clearUploadPrompt(taskId: String) {
        _uploads.update { map ->
            if (map[taskId]?.status == UploadStatus.NEEDS_MOBILE_CONFIRMATION) map - taskId else map
        }
    }

    private fun doUpload(taskId: String, outputPath: String): String {
        val (localFile, displayName, isTemp) = resolveLocalFile(outputPath)
        try {
            if (!localFile.exists() || localFile.length() <= 0L) {
                throw RuntimeException("Downloaded file was not found")
            }
            val safeName = sanitizeName(displayName).ifBlank { "TanaKosam_${System.currentTimeMillis()}" }
            val dest = "$REMOTE:$REMOTE_FOLDER/$safeName"
            val pb = ProcessBuilder(
                listOf(
                    rcloneFile().absolutePath,
                    "--config", configFile().absolutePath,
                    "copyto",
                    "--use-json-log",
                    "-v",
                    "--stats=1s",
                    "--stats-log-level=NOTICE",
                    localFile.absolutePath,
                    dest
                )
            )
            pb.redirectErrorStream(true)
            applyEnv(pb)
            val proc = pb.start()
            val timeout = Thread {
                try {
                    if (!proc.waitFor(30, TimeUnit.MINUTES)) proc.destroy()
                } catch (_: InterruptedException) {
                }
            }
            timeout.isDaemon = true
            timeout.start()
            val raw = StringBuilder()
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (raw.length < 12_000) raw.appendLine(line)
                        parseStatsProgress(line)?.let { pct ->
                            _uploads.update { map ->
                                val cur = map[taskId]
                                if (cur != null && cur.status == UploadStatus.UPLOADING) {
                                    map + (taskId to cur.copy(progress = maxOf(cur.progress, pct)))
                                } else map
                            }
                        }
                    }
                }
                val exit = proc.waitFor()
                if (exit != 0) {
                    throw RuntimeException(summarizeError(raw.toString()).ifBlank { "Upload failed" })
                }
            } finally {
                timeout.interrupt()
                if (proc.isAlive) proc.destroy()
            }
            return dest
        } finally {
            if (isTemp) runCatching { localFile.delete() }
        }
    }

    private data class LocalFile(val file: File, val displayName: String, val temp: Boolean)

    private fun resolveLocalFile(outputPath: String): LocalFile {
        if (!outputPath.startsWith("content://")) {
            val f = File(outputPath)
            return LocalFile(f, f.name, false)
        }
        val context = ctx()
        val uri = Uri.parse(outputPath)
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) name = c.getString(idx)
                    }
                }
        }
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val ext = extForMime(mime)
        if (name.isNullOrBlank()) {
            name = "TanaKosam_${System.currentTimeMillis()}.$ext"
        }
        val tmpDir = File(context.cacheDir, "drive-upload").apply { mkdirs() }
        tmpDir.listFiles()?.filter { it.isFile && it.lastModified() < System.currentTimeMillis() - 6 * 3600_000L }
            ?.forEach { runCatching { it.delete() } }
        val tmp = File(tmpDir, "${System.nanoTime()}_${sanitizeName(name!!)}")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { out -> input.copyTo(out, 128 * 1024) }
        } ?: throw RuntimeException("Could not read the downloaded file")
        return LocalFile(tmp, name!!, true)
    }

    private fun extForMime(mime: String?): String = when (mime?.lowercase(Locale.US)) {
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "video/x-matroska" -> "mkv"
        "audio/mpeg" -> "mp3"
        "audio/mp4" -> "m4a"
        "audio/ogg", "audio/opus" -> "opus"
        "audio/wav", "audio/x-wav" -> "wav"
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> "bin"
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(150)

    /** Reads rclone's JSON stats line: {"stats":{"bytes":..,"totalBytes":..}} -> percent. */
    private fun parseStatsProgress(line: String): Float? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            val stats = obj.optJSONObject("stats") ?: return null
            val total = stats.optLong("totalBytes", 0L)
            if (total <= 0L) return null
            val bytes = stats.optLong("bytes", 0L)
            ((bytes * 100.0) / total).toFloat().coerceIn(0f, 100f)
        }.getOrNull()
    }

    // ---- rclone helpers --------------------------------------------------

    private data class RcloneResult(val exit: Int, val output: String)

    private fun runRclone(args: List<String>, timeoutSec: Long = 60): RcloneResult {
        val pb = ProcessBuilder(
            listOf(rcloneFile().absolutePath, "--config", configFile().absolutePath) + args
        )
        pb.redirectErrorStream(true)
        applyEnv(pb)
        val proc = pb.start()
        val timeout = Thread {
            try {
                if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    proc.destroy()
                }
            } catch (_: InterruptedException) {
            }
        }
        timeout.isDaemon = true
        timeout.start()
        val output = try {
            proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            timeout.interrupt()
        }
        val exit = if (proc.waitFor(10, TimeUnit.SECONDS)) proc.exitValue() else -1
        return RcloneResult(exit, output)
    }

    private fun applyEnv(pb: ProcessBuilder) {
        val env = pb.environment()
        env["HOME"] = homeDir().absolutePath
        env["TMPDIR"] = ctx().cacheDir.absolutePath
        val path = System.getenv("PATH").orEmpty()
        env["PATH"] = if (path.isBlank()) "/system/bin" else "$path:/system/bin"
    }

    private fun verifyOrThrow(token: JSONObject) {
        val res = runRclone(listOf("about", "$REMOTE:", "--json"), timeoutSec = 40)
        if (res.exit != 0) {
            // Some accounts cannot report quota; fall back to a cheap listing call.
            val ls = runRclone(listOf("lsd", "$REMOTE:"), timeoutSec = 40)
            if (ls.exit != 0) {
                throw RuntimeException(
                    "Google Drive connection failed: " +
                        summarizeError(res.output).ifBlank { "check the token and internet connection" }
                )
            }
        }
    }

    private fun fetchQuota(): String? {
        val res = runRclone(listOf("about", "$REMOTE:", "--json"), timeoutSec = 30)
        if (res.exit != 0) return null
        return parseQuota(res.output)
    }

    private fun parseQuota(output: String): String? = runCatching {
        val start = output.indexOf('{')
        val end = output.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val obj = JSONObject(output.substring(start, end + 1))
        val total = obj.optLong("total", -1L)
        val used = obj.optLong("used", -1L)
        val free = obj.optLong("free", -1L)
        when {
            used >= 0 && total > 0 ->
                "${formatBytes(used)} used of ${formatBytes(total)}"
            free >= 0 -> "${formatBytes(free)} free"
            else -> null
        }
    }.getOrNull()

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        val mb = bytes / (1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(Locale.US, "%.1f GB", gb)
        else String.format(Locale.US, "%.0f MB", mb)
    }

    private fun openBrowser(url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx().startActivity(intent)
        true
    }.onFailure { Log.w(TAG, "Could not open browser", it) }.getOrDefault(false)

    private fun extractToken(text: String): JSONObject? {
        val line = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("{") && it.endsWith("}") && it.contains("\"access_token\"") }
            ?: return null
        return runCatching { JSONObject(line) }.getOrNull()?.takeIf { it.optString("access_token").isNotBlank() }
    }

    private fun extractTokenFromPasted(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val candidate = raw.substring(start, end + 1)
        return runCatching { JSONObject(candidate) }.getOrNull()
            ?.takeIf { it.optString("access_token").isNotBlank() }
    }

    private fun saveConfig(token: JSONObject, useOwnClient: Boolean = true) {
        configDir().mkdirs()
        homeDir().mkdirs()
        val content = buildString {
            appendLine("[$REMOTE]")
            appendLine("type = drive")
            appendLine("scope = drive")
            if (useOwnClient && hasOwnClient()) {
                appendLine("client_id = ${ownClientId()}")
                appendLine("client_secret = ${ownClientSecret()}")
            }
            appendLine("token = ${token.toString()}")
        }
        configFile().writeText(content)
    }

    private fun summarizeError(output: String): String {
        val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val jsonMsg = lines.asSequence()
            .filter { it.startsWith("{") }
            .mapNotNull { line ->
                runCatching { JSONObject(line).optString("msg") }.getOrNull()
            }
            .firstOrNull { it.isNotBlank() && !it.startsWith("Stats:") }
        val raw = jsonMsg ?: lines.firstOrNull { line ->
            line.contains("Failed to", true) || line.contains("ERROR", true) ||
                line.contains("error", true) || line.contains("invalid", true) ||
                line.contains("couldn't", true)
        } ?: lines.lastOrNull()
        return raw.orEmpty()
            .replace(Regex("[\\r\\n]+"), " ")
            .take(220)
    }

    private val AUTH_URL_REGEX = Regex("http://127\\.0\\.0\\.1:53682/auth\\?[^\\s]+")
}
