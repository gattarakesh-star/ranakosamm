package com.tanakosam.downloader.data.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.tanakosam.downloader.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONObject

data class AppUpdateInfo(
    val versionName: String,
    val changelog: String,
    val apkUrl: String,
    val apkSizeBytes: Long?,
    val releaseUrl: String?
)

/**
 * Checks GitHub Releases (https://github.com/gattarakesh-star/ranakosamm/releases) for a newer
 * Tana Kosam APK, downloads it with progress, verifies that it carries the same package name,
 * a higher versionCode and the same signing certificate as the installed app, then opens
 * Android's install prompt via FileProvider.
 *
 * Release requirements: tag like "v1.8.0" and an APK asset attached to the release.
 */
class AppUpdateManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val updatesDir = File(context.cacheDir, "app-updates")

    /**
     * Every app start checks once for a newer release, so a newly published update always
     * shows its popup on the next launch. The dismissed-version check still prevents the
     * same version from nagging again after the user cancels it.
     */
    fun shouldAutoCheck(now: Long = System.currentTimeMillis()): Boolean {
        synchronized(autoCheckLock) {
            if (autoCheckClaimed) return false
            autoCheckClaimed = true
            return true
        }
    }

    fun dismissedVersion(): String? = prefs.getString(KEY_DISMISSED_VERSION, null)

    fun markDismissed(versionName: String) {
        prefs.edit().putString(KEY_DISMISSED_VERSION, versionName).apply()
    }

    fun markChecked(now: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
    }

    /**
     * Returns the newer release, or null when the app is already up to date. Must be called
     * from a background thread / Dispatchers.IO.
     */
    fun checkForUpdate(): Result<AppUpdateInfo?> = runCatching {
        val body = fetchText(RELEASES_LATEST_API)
        val obj = JSONObject(body)
        val tag = obj.optString("tag_name").trim().trimStart('v', 'V')
        if (tag.isBlank()) return@runCatching null

        var apkUrl: String? = null
        var apkSize: Long? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    val url = asset.optString("browser_download_url")
                    if (url.startsWith("https://")) {
                        apkUrl = url
                        apkSize = asset.optLong("size").takeIf { it > 0L }
                        break
                    }
                }
            }
        }
        if (apkUrl == null) {
            Log.w(TAG, "Release $tag has no APK asset")
            return@runCatching null
        }
        if (!isVersionNewer(tag, BuildConfig.VERSION_NAME)) return@runCatching null

        AppUpdateInfo(
            versionName = tag,
            changelog = obj.optString("body").trim().take(MAX_CHANGELOG_CHARS),
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            releaseUrl = obj.optString("html_url").takeIf { it.startsWith("https://") }
        )
    }

    /**
     * Downloads the release APK to cacheDir/app-updates, reporting (downloadedBytes, totalBytes)
     * so the dialog can show both percentage and MB progress. totalBytes is -1 if unknown.
     */
    fun downloadApk(
        url: String,
        versionName: String,
        expectedSizeBytes: Long? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): Result<File> = runCatching {
        updatesDir.mkdirs()
        updatesDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        val safeVersion = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(updatesDir, "TanaKosam-$safeVersion.apk")
        val tmp = File(updatesDir, "TanaKosam-$safeVersion.apk.part")

        var current = url
        var redirects = 0
        var conn: HttpURLConnection? = null
        while (true) {
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "TanaKosam/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/octet-stream")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val location = c.getHeaderField("Location")
                c.disconnect()
                if (location.isNullOrBlank() || ++redirects > 5) {
                    throw RuntimeException("Download redirect failed")
                }
                current = URL(URL(current), location).toString()
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                throw RuntimeException("Download failed (HTTP $code)")
            }
            conn = c
            break
        }
        val c = conn ?: throw RuntimeException("Download failed")
        try {
            val headerTotal = c.contentLengthLong
            val total = when {
                headerTotal > 0L -> headerTotal
                expectedSizeBytes != null && expectedSizeBytes > 0L -> expectedSizeBytes
                else -> -1L
            }
            onProgress(0L, total)
            c.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastEmit = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (pct != lastPct || now - lastEmit >= 120L) {
                            lastPct = pct
                            lastEmit = now
                            onProgress(done, total)
                        }
                    }
                    onProgress(done, if (total > 0L) total else done)
                }
            }
        } finally {
            c.disconnect()
        }
        if (tmp.length() < 1_000_000L) {
            tmp.delete()
            throw RuntimeException("Downloaded update file is too small")
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        dest
    }

    /**
     * Verifies the downloaded APK: same package name, higher versionCode and the exact same
     * signing certificate as the currently installed app (so a debug build can never be
     * installed over the release build, and tampered APKs are rejected).
     */
    fun verifyApk(file: File): Result<Unit> = runCatching {
        if (!file.exists()) throw RuntimeException("Update file not found")
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw RuntimeException("Downloaded file is not a valid APK")
        if (archive.packageName != context.packageName) {
            throw RuntimeException("Update package does not match this app")
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archive.versionCode.toLong()
        }
        if (archiveCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw RuntimeException("Update is not newer than the installed version")
        }
        val installed = pm.getPackageInfo(context.packageName, flags)
        val installedSha = signingSha256(installed)
            ?: throw RuntimeException("Could not read installed app signature")
        val archiveSha = signingSha256(archive)
            ?: throw RuntimeException("Update is not signed")
        if (installedSha != archiveSha) {
            throw RuntimeException("Update is signed with a different key than the installed app")
        }
    }

    private fun signingSha256(info: PackageInfo): String? {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return null
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        val sig = signatures?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /** Opens Android's installer for the verified APK using a FileProvider content:// URI. */
    fun installApk(file: File): Result<Unit> = runCatching {
        if (!canInstallPackages()) {
            throw RuntimeException("Allow \"Install unknown apps\" for Tana Kosam, then try again")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("apk", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun fetchText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TanaKosam/${BuildConfig.VERSION_NAME}")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = conn.responseCode
            when {
                code == 404 -> throw RuntimeException("No published release found yet")
                code == 403 -> throw RuntimeException("GitHub rate limit reached; try again later")
                code !in 200..299 -> throw RuntimeException("Update check failed (HTTP $code)")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun isVersionNewer(remote: String, current: String): Boolean {
        val a = parseVersion(remote) ?: return false
        val b = parseVersion(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parseVersion(value: String): List<Int>? {
        val cleaned = value.trim().trimStart('v', 'V').substringBefore('-').substringBefore('+')
        if (cleaned.isBlank()) return null
        val parts = ArrayList<Int>()
        for (part in cleaned.split('.')) {
            parts += part.toIntOrNull() ?: return null
        }
        return parts
    }

    companion object {
        private const val TAG = "AppUpdateManager"
        private const val RELEASES_LATEST_API =
            "https://api.github.com/repos/gattarakesh-star/ranakosamm/releases/latest"
        private const val PREFS_NAME = "app_update_prefs"
        private const val KEY_LAST_CHECK = "last_auto_check_ms"
        private const val KEY_DISMISSED_VERSION = "dismissed_version"
        private const val MAX_CHANGELOG_CHARS = 1200
        private val autoCheckLock = Any()
        @Volatile private var autoCheckClaimed = false
    }
}
