package com.tanakosam.downloader.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tanakosam.downloader.data.download.DownloadManager
import com.tanakosam.downloader.data.download.DownloadStatus
import com.tanakosam.downloader.ui.common.formatBytes
import com.tanakosam.downloader.ui.common.outputFileSizeBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleScaffoldScreen(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Top
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(onBack: () -> Unit) {
    val tasks by DownloadManager.tasks.collectAsState()
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Downloads") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        if (tasks.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
                EmptyStateCard(
                    icon = { Icon(Icons.Outlined.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                    title = "No downloads yet",
                    body = "Downloads you start will appear here with progress, speed, and controls."
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(tasks, key = { it.id }) { task ->
                    val outputSize = remember(task.outputPath, task.status) {
                        if (task.status == DownloadStatus.COMPLETED) {
                            outputFileSizeBytes(context, task.outputPath)
                        } else {
                            null
                        }
                    }
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(task.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(4.dp))
                            Text(task.formatLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(10.dp))
                            if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.QUEUED) {
                                LinearProgressIndicator(
                                    progress = (task.progress / 100f).coerceIn(0f, 1f),
                                    modifier = Modifier.fillMaxWidth().height(6.dp),
                                )
                                Spacer(Modifier.height(8.dp))
                            }
                            val statusLine = when (task.status) {
                                DownloadStatus.QUEUED -> "Queued"
                                DownloadStatus.RUNNING -> "${task.progress.toInt()}% • ${task.speed.ifBlank { "downloading" }} • ETA ${task.eta.ifBlank { "--" }}"
                                DownloadStatus.COMPLETED -> if (outputSize != null && outputSize > 0) {
                                    "Completed • ${formatBytes(outputSize)}"
                                } else {
                                    "Completed"
                                }
                                DownloadStatus.FAILED -> "Failed: ${task.error.orEmpty()}"
                                DownloadStatus.CANCELED -> "Canceled"
                                DownloadStatus.PAUSED -> "Paused"
                            }
                            Text(statusLine, style = MaterialTheme.typography.bodyMedium, color = if (task.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!task.outputPath.isNullOrBlank() && task.status == DownloadStatus.COMPLETED) {
                                Spacer(Modifier.height(4.dp))
                                Text(task.outputPath, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.height(8.dp))
                            Row {
                                if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.QUEUED) {
                                    IconButton(onClick = { DownloadManager.cancel(task.id) }) {
                                        Icon(Icons.Outlined.Cancel, contentDescription = "Cancel")
                                    }
                                }
                                if (task.status == DownloadStatus.FAILED || task.status == DownloadStatus.CANCELED) {
                                    IconButton(onClick = { DownloadManager.retry(context, task.id) }) {
                                        Icon(Icons.Outlined.Refresh, contentDescription = "Retry")
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Text("Retry", modifier = Modifier.align(Alignment.CenterVertically), color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(onBack: () -> Unit) {
    SimpleScaffoldScreen(title = "History", onBack = onBack) {
        EmptyStateCard(
            icon = { Icon(Icons.Outlined.History, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = "History coming next",
            body = "Completed downloads will be saved here (Room) in the next stage."
        )
    }
}

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    SimpleScaffoldScreen(title = "Settings", onBack = onBack) {
        EmptyStateCard(
            icon = { Icon(Icons.Outlined.Settings, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = "Settings coming next",
            body = "Download location, quality, theme, notifications, and yt-dlp updates will be configured here."
        )
    }
}

@Composable
private fun EmptyStateCard(
    icon: @Composable () -> Unit,
    title: String,
    body: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.Start
        ) {
            icon()
            Spacer(Modifier.height(12.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
