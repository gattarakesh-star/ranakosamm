package com.tanakosam.downloader.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Cookie
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.BuildConfig
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.data.engine.YtDlpEngine
import com.tanakosam.downloader.data.settings.SettingsRepository
import com.tanakosam.downloader.data.update.AppUpdateInfo
import com.tanakosam.downloader.data.update.AppUpdateManager
import com.tanakosam.downloader.data.update.UpdateInfo
import com.tanakosam.downloader.data.update.YtDlpUpdateManager
import com.tanakosam.downloader.ui.update.AppUpdateDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class UpdateStage {
    Idle, Checking, Available, Downloading, Done, Error
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    settings: SettingsRepository = TanaKosamApp.instance.settings,
    engine: YtDlpEngine = TanaKosamApp.instance.engine
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme

    var dark by remember { mutableStateOf(settings.isDarkTheme) }
    var quality by remember { mutableStateOf(settings.defaultQuality) }
    var audio by remember { mutableStateOf(settings.defaultAudioFormat) }
    var maxConcurrent by remember {
        mutableStateOf(settings.maxConcurrentDownloads.toString())
    }
    var cookies by remember { mutableStateOf("") }

    var updateStage by remember { mutableStateOf(UpdateStage.Idle) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateMessage by remember { mutableStateOf("") }

    var checkingApp by remember { mutableStateOf(false) }
    var appUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var appCheckMessage by remember { mutableStateOf("") }
    var appCheckError by remember { mutableStateOf(false) }
    var showAppUpdateDialog by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Settings",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Customize your experience",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.Default.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.background
                )
            )
        }
    ) { padding ->

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(bottom = 30.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {

            Spacer(Modifier.height(4.dp))

            // APPEARANCE AND PREFERENCES

            SettingsSection(
                title = "Preferences",
                subtitle = "Control how your downloads work",
                icon = Icons.Default.Tune
            ) {

                // Dark theme

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Dark theme",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Use a darker appearance",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Switch(
                        checked = dark,
                        onCheckedChange = {
                            dark = it
                            settings.setDarkTheme(it)
                        }
                    )
                }

                SettingsDivider()

                // Default quality

                SettingsLabel(
                    title = "Default video quality",
                    subtitle = "Example: best, 1080p, 720p"
                )

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = quality,
                    onValueChange = {
                        quality = it
                        settings.setDefaultQuality(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("best") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                SettingsDivider()

                // Audio format

                SettingsLabel(
                    title = "Default audio format",
                    subtitle = "MP3, M4A and Opus are always listed for audio-only downloads"
                )

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("mp3", "m4a", "wav", "opus").forEach { format ->

                        val selected = audio.equals(
                            format,
                            ignoreCase = true
                        )

                        FilterChip(
                            selected = selected,
                            onClick = {
                                audio = format
                                settings.setDefaultAudioFormat(format)
                            },
                            label = {
                                Text(format.uppercase())
                            }
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = audio,
                    onValueChange = {
                        audio = it
                        settings.setDefaultAudioFormat(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("mp3") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                SettingsDivider()

                // Concurrent downloads

                SettingsLabel(
                    title = "Simultaneous downloads",
                    subtitle = "Maximum number of downloads at once"
                )

                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = maxConcurrent,
                    onValueChange = {
                        maxConcurrent = it.filter { char ->
                            char.isDigit()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("2") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number
                    ),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(12.dp))

                Button(
                    onClick = {
                        settings.setMaxConcurrentDownloads(
                            maxConcurrent.toIntOrNull() ?: 2
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Save preferences")
                }
            }

            // COOKIES

            SettingsSection(
                title = "Cookies",
                subtitle = "For sign-in and restricted videos",
                icon = Icons.Default.Cookie
            ) {

                Text(
                    "Paste your YouTube/Netscape cookie text here so sign-in or age-restricted videos can work.",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant,
                    lineHeight = 19.sp
                )

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = cookies,
                    onValueChange = { cookies = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(145.dp),
                    placeholder = {
                        Text("# Netscape HTTP Cookie File...")
                    },
                    maxLines = 8,
                    shape = RoundedCornerShape(14.dp)
                )

                Spacer(Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {

                    Button(
                        onClick = {
                            val result = engine.setCookies(cookies)
                            result.onSuccess {
                                cookies = ""
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Save cookies")
                    }

                    OutlinedButton(
                        onClick = {
                            cookies = ""
                            engine.setCookies("").onSuccess {}
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = colors.error
                        )
                    ) {
                        Text("Clear")
                    }
                }

                Spacer(Modifier.height(8.dp))

                val cookieActive = engine.hasCookies()

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (cookieActive) {
                        colors.primaryContainer
                    } else {
                        colors.surfaceVariant
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (cookieActive) {
                                Icons.Default.CheckCircle
                            } else {
                                Icons.Default.Info
                            },
                            contentDescription = null,
                            tint = if (cookieActive) {
                                colors.primary
                            } else {
                                colors.onSurfaceVariant
                            }
                        )

                        Spacer(Modifier.width(9.dp))

                        Text(
                            "Cookies active: ${if (cookieActive) "Yes" else "No"}",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // APP UPDATES

            SettingsSection(
                title = "App updates",
                subtitle = "Get notified when a new version is released",
                icon = Icons.Default.SystemUpdate
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Installed version",
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Tana Kosam app",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.primaryContainer
                    ) {
                        Text(
                            "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                            modifier = Modifier.padding(
                                horizontal = 12.dp,
                                vertical = 8.dp
                            ),
                            color = colors.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                SettingsDivider()

                Button(
                    onClick = {
                        checkingApp = true
                        appCheckMessage = ""
                        appCheckError = false
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                AppUpdateManager(context).checkForUpdate()
                            }
                            checkingApp = false
                            result.onSuccess { info ->
                                if (info != null) {
                                    appUpdate = info
                                    showAppUpdateDialog = true
                                    appCheckMessage = "Update available: ${info.versionName}"
                                } else {
                                    appUpdate = null
                                    appCheckMessage =
                                        "You're using the latest version (${BuildConfig.VERSION_NAME})."
                                }
                            }.onFailure {
                                appCheckError = true
                                appCheckMessage = "Update check failed: ${it.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    enabled = !checkingApp
                ) {
                    Text(if (checkingApp) "Checking…" else "Check for app updates")
                }

                if (checkingApp) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (appCheckMessage.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        appCheckMessage,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = if (appCheckError) colors.error else colors.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(8.dp))

                Text(
                    "New versions are also checked automatically when you open the app.",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant
                )
            }

            if (showAppUpdateDialog && appUpdate != null) {
                AppUpdateDialog(
                    info = appUpdate!!,
                    onDismiss = { showAppUpdateDialog = false }
                )
            }

            // ENGINE AND UPDATES

            SettingsSection(
                title = "Download engine",
                subtitle = "yt-dlp version and updates",
                icon = Icons.Default.SystemUpdate
            ) {

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Installed version",
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "Current yt-dlp engine",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.primaryContainer
                    ) {
                        Text(
                            engine.version() ?: "bundled",
                            modifier = Modifier.padding(
                                horizontal = 12.dp,
                                vertical = 8.dp
                            ),
                            color = colors.primary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }

                SettingsDivider()

                Button(
                    onClick = {
                        updateStage = UpdateStage.Checking
                        updateMessage = ""

                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                YtDlpUpdateManager(
                                    context,
                                    engine.version()
                                ).checkForUpdates()
                            }

                            result.onSuccess { info ->
                                updateInfo = info

                                updateStage =
                                    if (info.hasUpdate) {
                                        UpdateStage.Available
                                    } else {
                                        UpdateStage.Idle
                                    }

                                updateMessage =
                                    if (info.hasUpdate) {
                                        "Update available: ${info.latestVersion}"
                                    } else {
                                        "yt-dlp is up to date (${info.latestVersion})"
                                    }
                            }.onFailure {
                                updateStage = UpdateStage.Error
                                updateMessage =
                                    "Update check failed: ${it.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    enabled = updateStage != UpdateStage.Checking &&
                            updateStage != UpdateStage.Downloading
                ) {
                    Text("Check for updates")
                }

                if (updateStage == UpdateStage.Checking) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (updateStage == UpdateStage.Available &&
                    updateInfo != null
                ) {
                    val info = updateInfo!!

                    Spacer(Modifier.height(12.dp))

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.primaryContainer.copy(alpha = 0.6f)
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Text(
                                "New version available",
                                fontWeight = FontWeight.Bold,
                                color = colors.primary
                            )

                            Spacer(Modifier.height(5.dp))

                            Text(
                                "Latest: ${info.latestVersion}",
                                fontSize = 13.sp
                            )

                            Text(
                                "Installed: ${engine.version() ?: "?"}",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Button(
                        onClick = {
                            val url = info.downloadUrl
                                ?: return@Button

                            updateStage = UpdateStage.Downloading
                            updateMessage = "Downloading update..."

                            scope.launch {
                                val mgr = YtDlpUpdateManager(
                                    context,
                                    engine.version()
                                )

                                val dl = withContext(Dispatchers.IO) {
                                    mgr.downloadUpdate(
                                        url,
                                        info.checksumUrl
                                    )
                                }

                                dl.onSuccess { file ->
                                    updateMessage = "Installing update..."

                                    val inst = mgr.install(
                                        file,
                                        info.latestVersion
                                    )

                                    inst.onSuccess {
                                        updateStage = UpdateStage.Done
                                        updateMessage =
                                            "yt-dlp updated to ${info.latestVersion}. Restart app to use new version."
                                    }.onFailure {
                                        updateStage = UpdateStage.Error
                                        updateMessage =
                                            "Install failed (previous version kept): ${it.message}"
                                    }

                                }.onFailure {
                                    updateStage = UpdateStage.Error
                                    updateMessage =
                                        "Download/verification failed: ${it.message}"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        enabled = updateStage != UpdateStage.Downloading
                    ) {
                        Text("Download & install")
                    }
                }

                if (updateStage == UpdateStage.Downloading) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (updateMessage.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        updateMessage,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = if (updateStage == UpdateStage.Error) {
                            colors.error
                        } else {
                            colors.onSurfaceVariant
                        }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    subtitle: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.primaryContainer,
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = colors.primary
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column {
                    Text(
                        title,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                    Text(
                        subtitle,
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            content()
        }
    }
}

@Composable
private fun SettingsDivider() {
    Divider(
        modifier = Modifier.padding(vertical = 14.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
private fun SettingsLabel(
    title: String,
    subtitle: String
) {
    Column {
        Text(
            title,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            subtitle,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
