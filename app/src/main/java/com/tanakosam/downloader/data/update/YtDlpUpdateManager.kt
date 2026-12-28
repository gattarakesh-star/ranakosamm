package com.tanakosam.downloader.data.update

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

data class UpdateInfo(
    val latestVersion: String,
    val downloadUrl: String?,
    val checksumUrl: String?,
    val hasUpdate: Boolean,
    val releaseNotes: String?
)

/**
 * Downloads the official yt-dlp zipapp release from GitHub, verifies its SHA-256 against the
 * release's SHA2-256SUMS asset, and replaces the zipapp used by youtubedl-android
 * (noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp). Keeps a .bak copy for rollback.
 */
class YtDlpUpdateManager(private val context: Context, private val installedVersion: String?) {

    private val TAG = "YtDlpUpdateManager"
    private val GITHUB_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
    private val CONNECT_TIMEOUT_MS = 15000
    private val READ_TIMEOUT_MS = 30000
    private val ASSET_NAME = "yt-dlp"
    private val CHECKSUMS_NAME = "SHA2-256SUMS"

    private val updateDir: File = File(context.cacheDir, "yt-dlp-updates").apply { mkdirs() }
    private val markerFile: File = File(context.filesDir, "ytdlp_version.txt")
    private val installedFile: File = File(
        File(context.noBackupFilesDir, "youtubedl-android"),
        "yt-dlp/yt-dlp"
    )

    /**
     * Checks GitHub for the latest yt-dlp release and compares with the installed version.
     * Must be called from a coroutine / background thread.
     */
    fun checkForUpdates(): Result<UpdateInfo> = runCatching {
        val obj = JSONObject(fetchText(GITHUB_API))
        val tag = obj.optString("tag_name").trimStart('v')
        val notes = obj.optString("body").takeIf { it.isNotEmpty() }
        var downloadUrl: String? = null
        var checksumUrl: String? = null
        obj.optJSONArray("assets")?.let { assets ->
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                when (asset.optString("name")) {
                    ASSET_NAME -> downloadUrl = asset.optString("browser_download_url")
                    CHECKSUMS_NAME -> checksumUrl = asset.optString("browser_download_url")
                }
            }
        }
        val installed = installedVersion ?: "0.0.0"
        val hasUpdate = downloadUrl != null && isNewer(tag, installed)
        UpdateInfo(tag, downloadUrl, checksumUrl, hasUpdate, notes)
    }

    /**
     * Downloads the official yt-dlp zipapp and verifies its SHA-256 checksum.
     * Background thread.
     */
    fun downloadUpdate(url: String, checksumUrl: String?): Result<File> = runCatching {
        if (checksumUrl.isNullOrBlank()) throw RuntimeException("Checksum URL missing from release")
        val dest = File(updateDir, "yt-dlp.update")
        downloadTo(url, dest)
        val expected = parseExpectedSha256(fetchText(checksumUrl))
            ?: throw RuntimeException("SHA-256 for $ASSET_NAME not found in $CHECKSUMS_NAME")
        if (!verifySha256(dest, expected)) {
            dest.delete()
            throw RuntimeException("SHA-256 verification failed")
        }
        dest
    }

    /**
     * Installs the verified update file over the yt-dlp used by youtubedl-android.
     * Keeps the previous file as .bak and restores it on failure.
     */
    fun install(updateFile: File, version: String): Result<Unit> = runCatching {
        if (!updateFile.exists() || updateFile.length() < 1_000_000L) {
            throw RuntimeException("Update file missing or invalid")
        }
        val isZipapp = runCatching {
            ZipFile(updateFile).use { zip -> zip.getEntry("yt_dlp/version.py") != null }
        }.getOrDefault(false)
        if (!isZipapp) throw RuntimeException("Update file is not a yt-dlp zipapp")

        val target = installedFile
        target.parentFile?.mkdirs()
        val backup = File(target.parentFile, "yt-dlp.bak")
        if (backup.exists()) backup.delete()
        val hadExisting = target.exists()
        if (hadExisting && !target.renameTo(backup)) {
            target.copyTo(backup, overwrite = true)
            target.delete()
        }
        try {
            val tmp = File(target.parentFile, "yt-dlp.new")
            if (tmp.exists()) tmp.delete()
            updateFile.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            markerFile.writeText(version)
            if (backup.exists()) backup.delete()
            Log.i(TAG, "yt-dlp updated to $version (${target.length()} bytes)")
        } catch (e: Exception) {
            runCatching { if (target.exists()) target.delete() }
            if (backup.exists()) {
                if (!backup.renameTo(target)) {
                    runCatching { backup.copyTo(target, overwrite = true) }
                }
            }
            throw e
        }
    }

    private fun parseExpectedSha256(sums: String): String? {
        var result: String? = null
        for (line in sums.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val name = parts[1].removePrefix("*")
                if (name == ASSET_NAME) result = parts[0]
            }
        }
        return result
    }

    private fun verifySha256(file: File, expectedSha256: String): Boolean {
        if (!file.exists()) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (true) {
                read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        return hash.equals(expectedSha256, ignoreCase = true)
    }

    private fun downloadTo(url: String, dest: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "TanaKosam/1.0")
        try {
            connection.responseCode.takeIf { it == 200 } ?: throw RuntimeException("HTTP ${connection.responseCode}")
            connection.getInputStream().use { input ->
                val buffer = ByteArray(8192)
                FileOutputStream(dest).use { output ->
                    var read: Int
                    while (true) {
                        read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchText(urlString: String): String {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "TanaKosam/1.0")
        return try {
            connection.responseCode.takeIf { it == 200 } ?: throw RuntimeException("HTTP ${connection.responseCode}")
            connection.getInputStream().bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun isNewer(candidate: String, current: String): Boolean {
        val c = parseVersion(candidate)
        val cur = parseVersion(current)
        return versionGreaterThan(c, cur)
    }

    private fun parseVersion(v: String): List<Int> {
        return v.split(".").map { s ->
            s.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    private fun versionGreaterThan(a: List<Int>, b: List<Int>): Boolean {
        val size = maxOf(a.size, b.size)
        for (i in 0 until size) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
