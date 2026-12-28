package com.tanakosam.downloader.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val id: String,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val formatId: String?,
    val formatLabel: String,
    val isAudioOnly: Boolean,
    val audioFormat: String?,
    val status: String,
    val progress: Float,
    val speed: String,
    val eta: String,
    val downloadedText: String?,
    val outputPath: String?,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long = System.currentTimeMillis()
)
