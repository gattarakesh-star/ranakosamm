package com.tanakosam.downloader.data.update

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject

data class UpdateInfo(
    val latestVersion: String,
    val downloadUrl: String?,
    val hasUpdate: Boolean,
    val releaseNotes: String?
)

class YtDlpUpdateManager(private val context: Context, private val installedVersion: String?) {

    private val TAG = "YtDlpUpdateManager"
    private val GITHUB_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
    private val CONNECT_TIMEOUT_MS = 15000
    private val READ_TIMEOUT_MS = 30000

    private val updateDir: File = File(context.cacheDir, "yt-dlp-updates").apply { mkdirs() }

    /**
     * Checks GitHub for the latest yt-dlp release and compares with the installed version.
     * Must be called from a coroutine / background thread.
     */
    fun checkForUpdates(): Result<UpdateInfo> = runCatching {
        val obj = JSONObject(fetchJson(GITHUB_API))
        val tag = obj.optString("tag_name").trimStart('v')
        val notes = obj.optString("body").takeIf { it.isNotEmpty() }
        val assets = obj.optJSONArray("assets")
        var downloadUrl: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.getString("name").lowercase()
                if (name.endsWith("source.tar.gz", ignoreCase = false) || name.endsWith(".tar.gz", ignoreCase = false)) {
                    downloadUrl = asset.getString("browser_download_url")
                    break
                }
            }
        }
        val installed = installedVersion ?: "0.0.0"
        val hasUpdate = isNewer(tag, installed)
        UpdateInfo(tag, downloadUrl, hasUpdate, notes)
    }

    /**
     * Downloads the update package to app-private cache. Background thread.
     */
    fun downloadUpdate(url: String): Result<File> = runCatching {
        val dest = File(updateDir, "yt-dlp-update.tar.gz")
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
        dest
    }

    /**
     * Verifies SHA-256 of a file against an expected hex digest.
     */
    fun verifySha256(file: File, expectedSha256: String): Boolean {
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

    /**
     * Installs the downloaded update: replaces the bundled yt_dlp package with rollback.
     * Keeps the previous working directory as .bak on failure.
     */
    fun install(updateFile: File): Result<Unit> = runCatching {
        if (!updateFile.exists()) throw RuntimeException("Update file missing")
        // Locate the existing yt_dlp package dir in app-private storage
        val ytDlpDir = findYtDlpDir(context.filesDir) ?: throw RuntimeException("Could not locate bundled yt-dlp package")
        val backupDir = File(context.filesDir, "yt_dlp.bak")
        // Remove any previous backup
        runCatching { recursiveDelete(backupDir) }
        // Back up current working version
        moveDir(ytDlpDir, backupDir)
        try {
            extractTarGz(updateFile, context.filesDir)
            // Verify the new package has __init__.py
            val newInit = File(ytDlpDir, "__init__.py")
            if (!newInit.exists()) throw RuntimeException("Updated package missing __init__.py")
            // Success: remove backup
            runCatching { recursiveDelete(backupDir) }
            Log.i(TAG, "yt-dlp updated successfully")
        } catch (e: Exception) {
            // Rollback: restore previous working version
            runCatching { recursiveDelete(ytDlpDir) }
            moveDir(backupDir, ytDlpDir)
            throw e
        }
    }

    private fun findYtDlpDir(root: File, depth: Int = 0): File? {
        if (depth > 3) return null
        if (!root.exists()) return null
        val candidate = File(root, "yt_dlp")
        if (candidate.isDirectory && File(candidate, "__init__.py").exists()) return candidate
        root.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                val found = findYtDlpDir(child, depth + 1)
                if (found != null) return found
            }
        }
        return null
    }

    private fun moveDir(src: File, dst: File) {
        runCatching { recursiveDelete(dst) }
        if (!src.renameTo(dst)) {
            copyDir(src, dst)
            runCatching { recursiveDelete(src) }
        }
    }

    private fun copyDir(src: File, dst: File) {
        dst.mkdirs()
        src.listFiles()?.forEach { child ->
            val target = File(dst, child.name)
            if (child.isDirectory) copyDir(child, target) else child.copyTo(target, overwrite = true)
        }
    }

    private fun recursiveDelete(dir: File) {
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) recursiveDelete(child) else runCatching { child.delete() }
        }
        runCatching { dir.delete() }
    }

    private fun extractTarGz(tarGz: File, dest: File) {
        dest.mkdirs()
        GZIPInputStream(BufferedInputStream(tarGz.inputStream())).use { gzIn ->
            // Minimal tar parser: read 512-byte headers + file data
            val headerBuf = ByteArray(512)
            while (true) {
                val read = gzIn.read(headerBuf)
                if (read == -1 || read < 512) break
                val name = String(headerBuf.copyOfRange(0, 100)).trim { it <= ' ' }
                if (name.isEmpty()) break
                val sizeStr = String(headerBuf.copyOfRange(124, 136)).trim { it <= ' ' }
                val size = sizeStr.toLongOrNull() ?: 0L
                val isDir = headerBuf[256].toInt() == 53 || name.endsWith("/")
                val target = File(dest, name)
                if (isDir) {
                    target.mkdirs()
                } else {
                    target.parentFile.mkdirs()
                    FileOutputStream(target).use { out ->
                        var remaining = size
                        val buf = ByteArray(8192)
                        while (remaining > 0) {
                            val n = gzIn.read(buf, 0, Math.min(buf.size, remaining.toInt()))
                            if (n == -1) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
                // Pad to 512-byte boundary
                val padded = (size + 511) / 512 * 512
                var skipped = padded
                while (skipped > 0) {
                    val n = gzIn.skip(Math.min(skipped, 8192L))
                    if (n <= 0) break
                    skipped -= n
                }
            }
        }
    }

    private fun min(a: Int, b: Int): Int = if (a < b) a else b

    private fun fetchJson(urlString: String): String {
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
