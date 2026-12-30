package com.tanakosam.downloader

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.tanakosam.downloader.data.update.AppUpdateInfo
import com.tanakosam.downloader.data.update.AppUpdateManager
import com.tanakosam.downloader.ui.navigation.TanaKosamNav
import com.tanakosam.downloader.ui.theme.TanaKosamTheme
import com.tanakosam.downloader.ui.update.AppUpdateDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val updateManager by lazy { AppUpdateManager(this) }
    private var availableUpdate by mutableStateOf<AppUpdateInfo?>(null)
    private var updateCheckRunning = false
    private var lastUpdateCheckMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        setContent {
            TanaKosamTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    TanaKosamNav()
                }
                availableUpdate?.let { info ->
                    AppUpdateDialog(
                        info = info,
                        onDismiss = {
                            updateManager.markDismissed(info.versionName)
                            availableUpdate = null
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkForAppUpdate()
    }

    /**
     * Checks on every foregrounding of the app (with a short cooldown) so a release published
     * while the process was still alive still shows its popup when the user reopens the app.
     * "Cancel" hides that version until the next release; Settings -> "Check for app updates"
     * always works on demand.
     */
    private fun checkForAppUpdate() {
        if (availableUpdate != null || updateCheckRunning) return
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheckMs < AUTO_CHECK_COOLDOWN_MS) return
        lastUpdateCheckMs = now
        updateCheckRunning = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                updateManager.checkForUpdate()
            }
            updateCheckRunning = false
            result.onSuccess { info ->
                if (info != null) {
                    updateManager.markChecked()
                    if (info.versionName != updateManager.dismissedVersion()) {
                        availableUpdate = info
                    }
                }
            }
        }
    }

    /** Android 13+ requires runtime permission before download/upload notifications can show. */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST
            )
        }
    }

    companion object {
        private const val NOTIFICATION_PERMISSION_REQUEST = 4101
        private const val AUTO_CHECK_COOLDOWN_MS = 30_000L
    }
}
