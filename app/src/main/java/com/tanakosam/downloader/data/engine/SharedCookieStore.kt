package com.tanakosam.downloader.data.engine

import android.content.Context
import android.util.Log
import com.tanakosam.downloader.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Shared YouTube burner-account cookies served by the Tana Kosam Cloudflare Worker
 * (`cloud/cookie-worker.js`).
 *
 * Cookies are fetched at runtime only when YouTube asks for sign-in / bot verification.
 * They are never bundled in the APK or stored in the repo. Manual cookies saved in
 * Settings always take precedence and are handled separately by [YtDlpEngineImpl].
 */
class SharedCookieStore(private val appContext: Context) {

    data class SharedCookie(val slot: Int, val text: String, val total: Int)

    private data class SlotResponse(
        val cookies: String?,
        val total: Int,
        val available: List<Int>
    )

    private val cookieFile = File(appContext.filesDir, SHARED_COOKIE_FILE)
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    @Volatile
    private var currentSlot: Int = prefs.getInt(KEY_SLOT, -1)

    @Volatile
    private var cachedText: String? = null

    /** File yt-dlp reads with `--cookies`; valid after [cached] or [fetchNext] succeeds. */
    val file: File
        get() = cookieFile

    /** Returns the last successfully fetched shared cookie, without touching the network. */
    fun cached(): SharedCookie? {
        synchronized(lock) {
            val slot = currentSlot
            if (slot < 0) return null
            if (cachedText.isNullOrBlank()) {
                if (!cookieFile.exists() || cookieFile.length() == 0L) return null
                val disk = runCatching { cookieFile.readText() }.getOrNull()
                if (disk.isNullOrBlank()) return null
                cachedText = disk
            }
            val text = cachedText ?: return null
            return SharedCookie(slot, text, prefs.getInt(KEY_TOTAL, 0))
        }
    }

    /**
     * Fetches the next shared cookie from the Worker, skipping [tried] slots. Prefers the
     * last working slot so subsequent restricted videos usually succeed on the first try.
     */
    suspend fun fetchNext(tried: Set<Int> = emptySet()): SharedCookie? = withContext(Dispatchers.IO) {
        val base = BuildConfig.SHARED_COOKIE_URL.trim().trimEnd('/')
        if (base.isBlank()) return@withContext null

        val order = ArrayList<Int>()
        val preferred = currentSlot
        if (preferred in 0 until MAX_SLOTS && preferred !in tried) order += preferred
        for (slot in 0 until MAX_SLOTS) {
            if (slot !in tried && slot !in order) order += slot
        }
        if (order.isEmpty()) return@withContext null

        var available: Set<Int>? = null
        for (slot in order) {
            if (available != null && slot !in available) continue
            val response = requestSlot(base, slot)
            if (response == null) continue
            if (response.available.isNotEmpty()) available = response.available.toSet()
            val text = response.cookies
            if (!text.isNullOrBlank() && looksLikeCookieFile(text)) {
                if (!store(slot, text, response.total)) return@withContext null
                Log.i(TAG, "Fetched shared YouTube cookie slot $slot (${text.length} bytes, total=${response.total})")
                return@withContext SharedCookie(slot, text, response.total)
            }
        }
        Log.w(TAG, "No shared YouTube cookie available from Worker")
        null
    }

    /** Drops a rejected slot so the next fetch moves on to another burner session. */
    fun invalidate(slot: Int) {
        synchronized(lock) {
            if (slot != currentSlot) return
            currentSlot = -1
            cachedText = null
            prefs.edit().remove(KEY_SLOT).apply()
            runCatching { cookieFile.delete() }
        }
    }

    private fun store(slot: Int, text: String, total: Int): Boolean {
        synchronized(lock) {
            return runCatching {
                cookieFile.writeText(text)
                cachedText = text
                currentSlot = slot
                prefs.edit()
                    .putInt(KEY_SLOT, slot)
                    .putInt(KEY_TOTAL, total)
                    .apply()
                true
            }.getOrElse {
                Log.w(TAG, "Could not save shared cookie slot $slot: ${it.message}")
                false
            }
        }
    }

    private fun looksLikeCookieFile(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.length >= 32 && trimmed.contains('\n') && trimmed.contains('\t')
    }

    private fun requestSlot(base: String, slot: Int): SlotResponse? {
        val url = "$base?slot=$slot"
        val conn = runCatching {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "TanaKosam/${BuildConfig.VERSION_NAME}")
                setRequestProperty("X-TanaKosam-Client", "android")
            }
        }.getOrNull() ?: return null
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val obj = runCatching { if (body.isNotBlank()) JSONObject(body) else null }.getOrNull()
                ?: return null
            val total = obj.optInt("total", 0)
            val available = ArrayList<Int>()
            val arr = obj.optJSONArray("available")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    available += arr.optInt(i, -1)
                }
                available.removeAll { it < 0 }
            }
            val cookies = if (code in 200..299 && obj.optBoolean("ok", false)) {
                obj.optString("cookies").takeIf { it.isNotBlank() }
            } else null
            if (code !in 200..299) {
                Log.i(
                    TAG,
                    "Shared cookie slot $slot unavailable (HTTP $code, total=$total" +
                        (obj.optString("error").takeIf { it.isNotBlank() }?.let { ", $it" } ?: "") + ")"
                )
                if (code >= 500 || code == 403) return null
            }
            SlotResponse(cookies, total, available)
        } catch (e: Exception) {
            Log.w(TAG, "Shared cookie request failed: ${e.javaClass.simpleName}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val TAG = "SharedCookieStore"
        const val PREFS = "tanakosam_shared_cookies"
        const val KEY_SLOT = "slot"
        const val KEY_TOTAL = "total"
        const val SHARED_COOKIE_FILE = "ytdlp_shared_cookies.txt"
        const val TIMEOUT_MS = 8000
        const val MAX_SLOTS = 4
    }
}
