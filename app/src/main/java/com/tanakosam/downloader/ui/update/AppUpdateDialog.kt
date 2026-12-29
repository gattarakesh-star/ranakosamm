package com.tanakosam.downloader.ui.update

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.BuildConfig
import com.tanakosam.downloader.data.update.AppUpdateInfo
import com.tanakosam.downloader.data.update.AppUpdateManager
import com.tanakosam.downloader.ui.common.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shows a new app version (name + release notes) and handles download, signature
 * verification and the Android install prompt.
 */
@Composable
fun AppUpdateDialog(
    info: AppUpdateInfo,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { AppUpdateManager(context) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(-1) }
    var downloadedBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(info.apkSizeBytes ?: -1L) }
    var downloading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun startUpdate() {
        if (busy) return
        error = null
        if (!manager.canInstallPackages()) {
            manager.openInstallPermissionSettings()
            error = "Allow \"Install unknown apps\" for Tana Kosam, then tap Update now again."
            return
        }
        busy = true
        downloading = true
        progress = 0
        downloadedBytes = 0L
        totalBytes = info.apkSizeBytes ?: -1L
        status = "Downloading update…"
        scope.launch {
            val download = withContext(Dispatchers.IO) {
                manager.downloadApk(info.apkUrl, info.versionName, info.apkSizeBytes) { done, total ->
                    mainHandler.post {
                        downloadedBytes = done
                        if (total > 0L) totalBytes = total
                        progress = if (total > 0L) {
                            ((done * 100L) / total).toInt().coerceIn(0, 100)
                        } else -1
                    }
                }
            }
            download.fold(
                onSuccess = { file ->
                    downloading = false
                    progress = 100
                    status = "Verifying update…"
                    val install = withContext(Dispatchers.IO) {
                        manager.verifyApk(file).mapCatching { manager.installApk(file).getOrThrow() }
                    }
                    install.fold(
                        onSuccess = {
                            busy = false
                            onDismiss()
                        },
                        onFailure = { e ->
                            busy = false
                            error = e.message ?: "Update failed"
                        }
                    )
                },
                onFailure = { e ->
                    busy = false
                    error = e.message ?: "Download failed"
                }
            )
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                "New update available",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Tana Kosam ${info.versionName} is available (you have ${BuildConfig.VERSION_NAME}).",
                    fontSize = 14.sp
                )
                if (info.changelog.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "What's new",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        info.changelog,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
                if (busy) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        status,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (downloading) {
                        val total = totalBytes
                        val progressText = when {
                            progress in 0..100 && total > 0L ->
                                "$progress%  •  ${formatBytes(downloadedBytes)} / ${formatBytes(total)}"
                            total > 0L ->
                                "${formatBytes(downloadedBytes)} / ${formatBytes(total)}"
                            downloadedBytes > 0L ->
                                "${formatBytes(downloadedBytes)} downloaded"
                            else -> ""
                        }
                        if (progressText.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                progressText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (progress in 0..99) {
                        LinearProgressIndicator(
                            progress = progress / 100f,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                error?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        it,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (!busy && !manager.canInstallPackages()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Android will ask you to allow \"Install unknown apps\" for Tana Kosam the first time.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { startUpdate() }, enabled = !busy) {
                Text(if (busy) "Updating…" else "Update now")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("Cancel")
            }
        }
    )
}
