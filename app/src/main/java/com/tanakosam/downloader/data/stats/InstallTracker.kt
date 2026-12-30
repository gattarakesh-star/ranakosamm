package com.tanakosam.downloader.data.stats

import android.content.Context
import android.util.Log
import com.tanakosam.downloader.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Anonymous install counter.
 *
 * Generates a random UUID on the first launch and sends it once to the Tana Kosam
 * Cloudflare Worker (`cloud/install-worker.js`), which counts unique install IDs.
 * Only the random ID and app version are sent — no names, accounts, emails, phone
 * numbers or hardware identifiers. If the first attempt is offline it retries on a
 * later launch.
 */
object InstallTracker {
    private const val TAG = "InstallTracker"
    private const val PREFS = "tanakosam_install_stats"
    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_PINGED = "pinged"
    private const val KEY_LAST_ATTEMPT = "last_attempt"
    private const val KEY_CACHED_COUNT = "cached_install_count"
    private const val RETRY_COOLDOWN_MS = 10 * 60 * 1000L
    private const val TIMEOUT_MS = 5000

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun baseUrl(): String = BuildConfig.INSTALL_TRACKER_URL.trim().trimEnd('/')

    private fun installId(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString(KEY_INSTALL_ID, id).apply()
        return id
    }

    /** Sends the one-time anonymous install ping (retried on later launches if offline). */
    suspend fun pingIfNeeded(context: Context) = withContext(Dispatchers.IO) {
        val base = baseUrl()
        if (base.isBlank()) return@withContext
        val p = prefs(context)
        if (p.getBoolean(KEY_PINGED, false)) return@withContext
        val now = System.currentTimeMillis()
        if (now - p.getLong(KEY_LAST_ATTEMPT, 0L) < RETRY_COOLDOWN_MS) return@withContext
        p.edit().putLong(KEY_LAST_ATTEMPT, now).apply()
        val ok = runCatching {
            val body = JSONObject().apply {
                put("id", installId(context))
                put("version", BuildConfig.VERSION_NAME)
            }
            val (code, obj) = request("POST", "$base/api/install", body)
            if (code in 200..299 && obj != null) {
                val total = obj.optInt("installs", -1)
                p.edit()
                    .putBoolean(KEY_PINGED, true)
                    .apply {
                        if (total >= 0) putInt(KEY_CACHED_COUNT, total)
                    }
                    .apply()
                true
            } else {
                false
            }
        }.onFailure { Log.d(TAG, "install ping failed: ${it.message}") }.getOrDefault(false)
        if (ok) Log.i(TAG, "Anonymous install counted")
    }

    fun cachedInstallCount(context: Context): Int? =
        prefs(context).getInt(KEY_CACHED_COUNT, -1).takeIf { it >= 0 }

    /** Fetches the current unique-install count from the backend, or null if offline. */
    suspend fun fetchInstallCount(context: Context): Int? = withContext(Dispatchers.IO) {
        val base = baseUrl()
        if (base.isBlank()) return@withContext null
        val count = runCatching {
            val (code, obj) = request("GET", "$base/api/stats", null)
            if (code in 200..299 && obj != null) {
                obj.optInt("installs", -1).takeIf { it >= 0 }
            } else {
                null
            }
        }.onFailure { Log.d(TAG, "fetch install count failed: ${it.message}") }.getOrNull()
        if (count != null) {
            prefs(context).edit().putInt(KEY_CACHED_COUNT, count).apply()
        }
        count
    }

    private fun request(method: String, urlStr: String, body: JSONObject?): Pair<Int, JSONObject?> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "TanaKosam/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val obj = runCatching {
                if (text.isNotBlank()) JSONObject(text) else null
            }.getOrNull()
            return code to obj
        } finally {
            conn.disconnect()
        }
    }
}
