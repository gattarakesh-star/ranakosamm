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
import com.tanakosam.downloader.data.update.UpdateDownloadControl
import com.tanakosam.downloader.data.update.UpdateDownloadOutcome
import com.tanakosam.downloader.ui.common.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shows a new app version (name + release notes) and handles download, pause/resume, cancel,
 * signature verification and the Android install prompt.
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
    val control = remember { UpdateDownloadControl() }

    var downloading by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var canceling by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(-1) }
    var downloadedBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(info.updateSizeBytes ?: -1L) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun cancelActiveDownload() {
        if (verifying || canceling) return
        if (paused) {
            manager.discardPartialUpdate(info.versionName)
            control.requestCancel()
            onDismiss()
            return
        }
        if (downloading) {
            canceling = true
            status = "Canceling update…"
            error = null
            control.requestCancel()
        } else {
            onDismiss()
        }
    }

    fun launchDownload() {
        if (downloading || verifying || canceling) return
        error = null
        if (!manager.canInstallPackages()) {
            manager.openInstallPermissionSettings()
            error = "Allow \"Install unknown apps\" for Tana Kosam, then tap Update now again."
            return
        }
        control.clearPause()
        downloading = true
        paused = false
        status = "Preparing update…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                manager.downloadUpdate(
                    info = info,
                    control = control,
                    onStatus = { text ->
                        mainHandler.post { if (downloading) status = text }
                    }
                ) { done, total ->
                    mainHandler.post {
                        downloadedBytes = done
                        if (total > 0L) totalBytes = total
                        progress = if (total > 0L) {
                            ((done * 100L) / total).toInt().coerceIn(0, 100)
                        } else -1
                    }
                }
            }
            result.fold(
                onSuccess = { outcome ->
                    when (outcome.outcome) {
                        UpdateDownloadOutcome.PAUSED -> {
                            downloading = false
                            paused = true
                            canceling = false
                            status = "Update paused"
                        }
                        UpdateDownloadOutcome.CANCELED -> {
                            downloading = false
                            paused = false
                            canceling = false
                            manager.discardPartialUpdate(info.versionName)
                            onDismiss()
                        }
                        UpdateDownloadOutcome.COMPLETED -> {
                            downloading = false
                            paused = false
                            canceling = false
                            progress = 100
                            status = "Verifying update…"
                            verifying = true
                            val file = outcome.file
                            val install = if (file == null) {
                                Result.failure(RuntimeException("Update file not found"))
                            } else {
                                withContext(Dispatchers.IO) {
                                    manager.verifyApk(file).mapCatching { manager.installApk(file).getOrThrow() }
                                }
                            }
                            verifying = false
                            install.fold(
                                onSuccess = {
                                    status = ""
                                    onDismiss()
                                },
                                onFailure = { e ->
                                    error = e.message ?: "Update failed"
                                    status = ""
                                }
                            )
                        }
                    }
                },
                onFailure = { e ->
                    downloading = false
                    paused = false
                    canceling = false
                    if (control.canceled) {
                        manager.discardPartialUpdate(info.versionName)
                        onDismiss()
                    } else {
                        error = e.message ?: "Download failed"
                        status = ""
                    }
                }
            )
        }
    }

    fun startFreshUpdate() {
        if (downloading || verifying || canceling) return
        error = null
        progress = 0
        downloadedBytes = 0L
        totalBytes = info.updateSizeBytes ?: -1L
        paused = false
        control.reset()
        launchDownload()
    }

    fun pauseUpdate() {
        if (!downloading || paused || canceling) return
        status = "Pausing…"
        control.requestPause()
    }

    val active = downloading || paused || verifying || canceling
    val progressVisible = (downloading || paused) && !canceling && !verifying

    AlertDialog(
        onDismissRequest = {
            if (!verifying) {
                if (downloading || paused) cancelActiveDownload() else onDismiss()
            }
        },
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
                val sizeBytes = info.updateSizeBytes
                if (sizeBytes != null && sizeBytes > 0L) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (info.patch != null) {
                            "Small update size: ${formatBytes(sizeBytes)}"
                        } else {
                            "Update size: ${formatBytes(sizeBytes)}"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (info.patch != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "No full APK download needed. The new APK is rebuilt and verified on your device.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                val points = remember(info.changelog) { briefChangelogPoints(info.changelog) }
                if (points.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "What's new",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    points.forEach { point ->
                        Text(
                            "• $point",
                            fontSize = 13.sp,
                            lineHeight = 18.sp
                        )
                        Spacer(Modifier.height(3.dp))
                    }
                }
                if (active || status.isNotBlank()) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        status,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (progressVisible) {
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
                    if (progressVisible) {
                        Spacer(Modifier.height(6.dp))
                        if (progress in 0..100) {
                            LinearProgressIndicator(
                                progress = progress / 100f,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    } else if (verifying || canceling) {
                        Spacer(Modifier.height(6.dp))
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
                if (!active && !manager.canInstallPackages()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Android will ask to allow installs from Tana Kosam the first time.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            when {
                verifying -> {
                    TextButton(onClick = {}, enabled = false) {
                        Text("Updating…")
                    }
                }
                canceling -> {
                    TextButton(onClick = {}, enabled = false) {
                        Text("Canceling…")
                    }
                }
                downloading -> {
                    TextButton(onClick = { pauseUpdate() }) {
                        Text("Pause")
                    }
                }
                paused -> {
                    TextButton(onClick = { launchDownload() }) {
                        Text("Resume")
                    }
                }
                else -> {
                    TextButton(onClick = { startFreshUpdate() }) {
                        Text(if (error != null) "Try again" else "Update now")
                    }
                }
            }
        },
        dismissButton = {
            if (downloading || paused) {
                TextButton(onClick = { cancelActiveDownload() }) {
                    Text("Cancel")
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}


/** Keeps the update popup short: max 4 brief bullet points, each clipped at a word boundary. */
private fun briefChangelogPoints(changelog: String): List<String> {
    if (changelog.isBlank()) return emptyList()
    val bulletRegex = Regex("""^\s*(?:[-*•]|\d+[.)])\s+(.+)$""")
    val bullets = changelog.lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line -> bulletRegex.find(line)?.groupValues?.getOrNull(1) }
        .map { shortenPoint(it) }
        .filter { it.isNotBlank() }
        .distinct()
        .take(4)
        .toList()
    if (bullets.isNotEmpty()) return bullets
    // Older release notes may be plain paragraphs: show only the first brief sentence/line.
    val firstParagraph = changelog.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
        ?: return emptyList()
    return listOf(shortenPoint(firstParagraph))
}

private fun shortenPoint(raw: String, maxChars: Int = 72): String {
    val clean = raw
        .replace(Regex("""\*\*|__|`"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .trimStart('-', '*', '•', ' ')
    if (clean.length <= maxChars) return clean
    val cut = clean.take(maxChars)
    val atWord = cut.substringBeforeLast(' ', cut).ifBlank { cut }
    return atWord.trimEnd(' ', ',', '.', ';', ':', '-') + "…"
}
