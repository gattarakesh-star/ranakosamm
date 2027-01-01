package com.tanakosam.downloader.data.live

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent, process-safe store for scheduled live recordings. Small enough (a handful of
 * items) for a JSON array in SharedPreferences, and readable synchronously from alarm/service
 * receivers before the rest of the app has initialised.
 */
object LiveRecordingStore {
    private const val PREFS_NAME = "tanakosam_live_recordings"
    private const val KEY_ITEMS = "items"
    private val lock = Any()

    private var prefs: SharedPreferences? = null
    private val _recordings = MutableStateFlow<List<LiveRecording>>(emptyList())
    val recordings: StateFlow<List<LiveRecording>> = _recordings.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val app = context.applicationContext
            val p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            _recordings.value = load(p)
        }
    }

    private fun ensureInit(context: Context) {
        if (prefs == null) init(context)
    }

    fun snapshot(context: Context): List<LiveRecording> {
        ensureInit(context)
        synchronized(lock) { return _recordings.value }
    }

    fun get(context: Context, id: String): LiveRecording? {
        ensureInit(context)
        synchronized(lock) { return _recordings.value.firstOrNull { it.id == id } }
    }

    fun add(context: Context, recording: LiveRecording): LiveRecording {
        ensureInit(context)
        synchronized(lock) {
            val list = _recordings.value + recording
            saveLocked(list, persist = true)
            return recording
        }
    }

    fun update(
        context: Context,
        id: String,
        persist: Boolean = true,
        transform: (LiveRecording) -> LiveRecording
    ): LiveRecording? {
        ensureInit(context)
        synchronized(lock) {
            var updated: LiveRecording? = null
            val list = _recordings.value.map { item ->
                if (item.id == id) {
                    transform(item).also { updated = it }
                } else item
            }
            if (updated != null) saveLocked(list, persist)
            return updated
        }
    }

    fun remove(context: Context, id: String): LiveRecording? {
        ensureInit(context)
        synchronized(lock) {
            val removed = _recordings.value.firstOrNull { it.id == id }
            if (removed != null) {
                saveLocked(_recordings.value.filter { it.id != id }, persist = true)
            }
            return removed
        }
    }

    private fun saveLocked(list: List<LiveRecording>, persist: Boolean) {
        _recordings.value = list
        if (!persist) return
        val p = prefs ?: return
        val array = JSONArray()
        for (item in list) {
            runCatching { array.put(toJson(item)) }
        }
        // commit() so a recording status transition is on disk even if the service/process is
        // stopped immediately afterwards.
        p.edit().putString(KEY_ITEMS, array.toString()).commit()
    }

    private fun load(p: SharedPreferences): List<LiveRecording> {
        val raw = p.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val list = ArrayList<LiveRecording>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                fromJson(obj)?.let { list += it }
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun toJson(r: LiveRecording): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("sourceUrl", r.sourceUrl)
        put("streamUrl", r.streamUrl)
        put("title", r.title)
        put("formatLabel", r.formatLabel)
        put("userAgent", r.userAgent ?: JSONObject.NULL)
        put("startAt", r.startAt)
        put("durationSeconds", r.durationSeconds)
        put("endAt", r.endAt)
        put("status", r.status.name)
        put("recordedSeconds", r.recordedSeconds)
        put("outputPath", r.outputPath ?: JSONObject.NULL)
        put("error", r.error ?: JSONObject.NULL)
        put("createdAt", r.createdAt)
        put("updatedAt", r.updatedAt)
        put("startedAt", r.startedAt ?: JSONObject.NULL)
        put("endedAt", r.endedAt ?: JSONObject.NULL)
    }

    private fun fromJson(o: JSONObject): LiveRecording? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val streamUrl = o.optString("streamUrl").takeIf { it.isNotBlank() } ?: return null
        val startAt = o.optLong("startAt", 0L).takeIf { it > 0L } ?: return null
        val durationSeconds = o.optLong("durationSeconds", 0L).takeIf { it > 0L } ?: return null
        val status = runCatching {
            LiveRecordingStatus.valueOf(o.optString("status"))
        }.getOrDefault(LiveRecordingStatus.SCHEDULED)
        fun nullableString(key: String): String? =
            if (o.isNull(key)) null else o.optString(key).takeIf { it.isNotBlank() }
        return LiveRecording(
            id = id,
            sourceUrl = o.optString("sourceUrl").ifBlank { streamUrl },
            streamUrl = streamUrl,
            title = o.optString("title").ifBlank { "Live recording" },
            formatLabel = o.optString("formatLabel").ifBlank { "HLS live" },
            userAgent = nullableString("userAgent"),
            startAt = startAt,
            durationSeconds = durationSeconds,
            endAt = o.optLong("endAt", startAt + durationSeconds * 1000L)
                .takeIf { it > startAt } ?: (startAt + durationSeconds * 1000L),
            status = status,
            recordedSeconds = o.optLong("recordedSeconds", 0L).coerceAtLeast(0L),
            outputPath = nullableString("outputPath"),
            error = nullableString("error"),
            createdAt = o.optLong("createdAt", startAt),
            updatedAt = o.optLong("updatedAt", startAt),
            startedAt = if (o.isNull("startedAt")) null
            else o.optLong("startedAt", 0L).takeIf { it > 0L },
            endedAt = if (o.isNull("endedAt")) null
            else o.optLong("endedAt", 0L).takeIf { it > 0L }
        )
    }
}
