package com.tanakosam.downloader.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.engine.YtDlpEngine
import com.tanakosam.downloader.data.settings.SettingsRepository
import com.tanakosam.downloader.data.update.UpdateInfo
import com.tanakosam.downloader.data.update.YtDlpUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class UpdateStage { Idle, Checking, Available, Downloading, Done, Error }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    settings: SettingsRepository = TanaKosamApp.instance.settings,
    engine: YtDlpEngine = TanaKosamApp.instance.engine
) {
    val context = LocalContext.current
    var dark by remember { mutableStateOf(settings.isDarkTheme) }
    var quality by remember { mutableStateOf(settings.defaultQuality) }
    var audio by remember { mutableStateOf(settings.defaultAudioFormat) }
    var maxConcurrent by remember { mutableStateOf(settings.maxConcurrentDownloads.toString()) }
    var cookies by remember { mutableStateOf("") }
    var updateStage by remember { mutableStateOf(UpdateStage.Idle) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateMessage by remember { mutableStateOf("") }

    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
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
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                        Switch(
                            checked = dark,
                            onCheckedChange = { value ->
                                dark = value
                                settings.setDarkTheme(value)
                            }
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Default quality", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = quality,
                        onValueChange = { quality = it; settings.setDefaultQuality(it) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("best") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Default audio format", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = audio,
                        onValueChange = { audio = it; settings.setDefaultAudioFormat(it) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("mp3") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Max simultaneous downloads", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = maxConcurrent,
                        onValueChange = { maxConcurrent = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("2") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Button(
                        onClick = {
                            settings.setMaxConcurrentDownloads(maxConcurrent.toIntOrNull() ?: 2)
                        },
                        modifier = Modifier.align(Alignment.Start),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Save preferences")
                    }
                }
            }

            Spacer(Modifier.height(20.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("Cookies (Netscape format)", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Paste your YouTube/Netscape cookie text here so sign-in/age-restricted videos work.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = cookies,
                        onValueChange = { cookies = it },
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                        placeholder = { Text("# Netscape HTTP Cookie File...") },
                        keyboardOptions = KeyboardOptions.Default,
                        maxLines = 8,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Button(
                            onClick = {
                                val result = engine.setCookies(cookies)
                                result.onSuccess {
                                    cookies = ""
                                }
                                // ignore failure for now
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Save cookies")
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                // clear
                                cookies = ""
                                engine.setCookies("").onSuccess {}
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            )
                        ) {
                            Text("Clear")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Cookies active: ${if (engine.hasCookies()) "yes" else "no"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text("Engine", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("yt-dlp version", style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.weight(1f))
                        Text(engine.version() ?: "bundled", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Button(
                            onClick = {
                                updateStage = UpdateStage.Checking
                                updateMessage = ""
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        YtDlpUpdateManager(context, engine.version()).checkForUpdates()
                                    }
                                    result.onSuccess { info ->
                                        updateInfo = info
                                        updateStage = if (info.hasUpdate) UpdateStage.Available else UpdateStage.Idle
                                        updateMessage = if (info.hasUpdate) "Update available: ${info.latestVersion}" else "yt-dlp is up to date (${info.latestVersion})"
                                    }.onFailure {
                                        updateStage = UpdateStage.Error
                                        updateMessage = "Update check failed: ${it.message}"
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Check for updates")
                        }
                        if (updateStage == UpdateStage.Checking) {
                            Spacer(Modifier.width(8.dp))
                            androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(16.dp))
                        }
                    }
                    if (updateStage == UpdateStage.Available && updateInfo != null) {
                        Spacer(Modifier.height(8.dp))
                        Text("Latest: ${updateInfo!!.latestVersion}  (installed: ${engine.version() ?: "?"})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        Button(
                            onClick = {
                                val url = updateInfo!!.downloadUrl ?: return@Button
                                updateStage = UpdateStage.Downloading
                                updateMessage = "Downloading update..."
                                scope.launch {
                                    val dl = withContext(Dispatchers.IO) {
                                        YtDlpUpdateManager(context, engine.version()).downloadUpdate(url)
                                    }
                                    dl.onSuccess { file ->
                                        updateMessage = "Verifying update..."
                                        val mgr = YtDlpUpdateManager(context, engine.version())
                                        val ok = file.exists() && file.length() > 0
                                        if (ok) {
                                            updateStage = UpdateStage.Downloading
                                            updateMessage = "Installing update..."
                                            val inst = mgr.install(file)
                                            inst.onSuccess {
                                                updateStage = UpdateStage.Done
                                                updateMessage = "yt-dlp updated. Restart app to use new version."
                                            }.onFailure {
                                                updateStage = UpdateStage.Error
                                                updateMessage = "Install failed (previous version kept): ${it.message}"
                                            }
                                        } else {
                                            updateStage = UpdateStage.Error
                                            updateMessage = "Update verification failed (checksum unavailable for manual install)."
                                        }
                                    }.onFailure {
                                        updateStage = UpdateStage.Error
                                        updateMessage = "Download failed: ${it.message}"
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Download & install")
                        }
                    }
                    if (updateMessage.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(updateMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(Modifier.height(40.dp))
        }
    }
}
