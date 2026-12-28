package com.tanakosam.downloader

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.tanakosam.downloader.data.update.AppUpdateInfo
import com.tanakosam.downloader.data.update.AppUpdateManager
import com.tanakosam.downloader.ui.navigation.TanaKosamNav
import com.tanakosam.downloader.ui.theme.TanaKosamTheme
import com.tanakosam.downloader.ui.update.AppUpdateDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TanaKosamTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    TanaKosamNav()
                }
                AutoUpdateCheck()
            }
        }
    }
}

/**
 * Silently checks GitHub Releases for a newer app version when the app opens (at most once
 * every 12 hours) and shows an update dialog if one is available. "Later" hides that version
 * until the next release; Settings -> "Check for app updates" always works on demand.
 */
@Composable
private fun AutoUpdateCheck() {
    val context = LocalContext.current
    val manager = remember { AppUpdateManager(context) }
    var update by remember { mutableStateOf<AppUpdateInfo?>(null) }

    LaunchedEffect(Unit) {
        if (!manager.shouldAutoCheck()) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            val r = manager.checkForUpdate()
            if (r.isSuccess) manager.markChecked()
            r
        }
        val info = result.getOrNull()
        if (info != null && info.versionName != manager.dismissedVersion()) {
            update = info
        }
    }

    update?.let { info ->
        AppUpdateDialog(
            info = info,
            onDismiss = {
                manager.markDismissed(info.versionName)
                update = null
            }
        )
    }
}
