package com.tanakosam.downloader.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.tanakosam.downloader.BuildConfig

class SettingsRepository(private val prefs: SharedPreferences) {
    private val KEY_THEME_DARK = "theme_dark"
    private val KEY_DEFAULT_QUALITY = "default_quality"
    private val KEY_DEFAULT_AUDIO_FORMAT = "default_audio_format"
    private val KEY_MAX_CONCURRENT = "max_concurrent"
    private val KEY_DOWNLOAD_DIR = "download_dir"
    private val KEY_DOWNLOAD_ENGINE = "download_engine"
    private val KEY_CLOUD_WORKER_URL = "cloud_worker_url"
    private val KEY_CLOUD_API_KEY = "cloud_api_key"
    private val KEY_DRIVE_ASK_MOBILE_DATA = "drive_ask_mobile_data"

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

    /** Ask before uploading to Google Drive over mobile data. Enabled by default. */
    val askMobileDataForDriveUpload: Boolean
        get() = prefs.getBoolean(KEY_DRIVE_ASK_MOBILE_DATA, true)

    fun setAskMobileDataForDriveUpload(value: Boolean) =
        prefs.edit().putBoolean(KEY_DRIVE_ASK_MOBILE_DATA, value).apply()

    fun setDownloadEngine(value: String) = prefs.edit().putString(KEY_DOWNLOAD_ENGINE, value).apply()

    /** Base URL of the cloud worker (Oracle VM), e.g. http://1.2.3.4:8080. Falls back to BuildConfig. */
    val cloudWorkerUrl: String
        get() = prefs.getString(KEY_CLOUD_WORKER_URL, null) ?: BuildConfig.CLOUD_WORKER_URL

    fun setCloudWorkerUrl(value: String) = prefs.edit().putString(KEY_CLOUD_WORKER_URL, value).apply()

    /** Shared invite key the worker expects in X-Api-Key. Falls back to BuildConfig. */
    val cloudApiKey: String
        get() = prefs.getString(KEY_CLOUD_API_KEY, null) ?: BuildConfig.CLOUD_API_KEY

    fun setCloudApiKey(value: String) = prefs.edit().putString(KEY_CLOUD_API_KEY, value).apply()
}

fun SettingsRepository(context: Context): SettingsRepository =
    SettingsRepository(context.getSharedPreferences("tanakosam_settings", Context.MODE_PRIVATE))
