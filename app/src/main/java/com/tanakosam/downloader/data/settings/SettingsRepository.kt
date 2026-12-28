package com.tanakosam.downloader.data.settings

import android.content.Context
import android.content.SharedPreferences

class SettingsRepository(private val prefs: SharedPreferences) {
    private val KEY_THEME_DARK = "theme_dark"
    private val KEY_DEFAULT_QUALITY = "default_quality"
    private val KEY_DEFAULT_AUDIO_FORMAT = "default_audio_format"
    private val KEY_MAX_CONCURRENT = "max_concurrent"
    private val KEY_DOWNLOAD_DIR = "download_dir"
    private val KEY_DOWNLOAD_ENGINE = "download_engine"

    val isDarkTheme: Boolean
        get() = prefs.getBoolean(KEY_THEME_DARK, false)

    fun setDarkTheme(value: Boolean) = prefs.edit().putBoolean(KEY_THEME_DARK, value).apply()

    val defaultQuality: String
        get() = prefs.getString(KEY_DEFAULT_QUALITY, "best")!!

    fun setDefaultQuality(value: String) = prefs.edit().putString(KEY_DEFAULT_QUALITY, value).apply()

    val defaultAudioFormat: String
        get() = prefs.getString(KEY_DEFAULT_AUDIO_FORMAT, "mp3")!!

    fun setDefaultAudioFormat(value: String) = prefs.edit().putString(KEY_DEFAULT_AUDIO_FORMAT, value).apply()

    val maxConcurrentDownloads: Int
        get() = prefs.getInt(KEY_MAX_CONCURRENT, 2)

    fun setMaxConcurrentDownloads(value: Int) = prefs.edit().putInt(KEY_MAX_CONCURRENT, value).apply()

    val downloadDir: String?
        get() = prefs.getString(KEY_DOWNLOAD_DIR, null)

    fun setDownloadDir(value: String?) = prefs.edit().putString(KEY_DOWNLOAD_DIR, value).apply()

    /** "aria2c" (default, fast multi-connection) or "native" (built-in yt-dlp downloader). */
    val downloadEngine: String
        get() = prefs.getString(KEY_DOWNLOAD_ENGINE, "aria2c")!!

    fun setDownloadEngine(value: String) = prefs.edit().putString(KEY_DOWNLOAD_ENGINE, value).apply()
}

fun SettingsRepository(context: Context): SettingsRepository =
    SettingsRepository(context.getSharedPreferences("tanakosam_settings", Context.MODE_PRIVATE))
