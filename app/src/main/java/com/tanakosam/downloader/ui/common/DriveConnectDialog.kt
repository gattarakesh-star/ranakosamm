package com.tanakosam.downloader.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanakosam.downloader.data.drive.DriveAuthState
import com.tanakosam.downloader.data.drive.DriveManager

/**
 * Shown while Tana Kosam redirects the user to Google's sign-in page (via rclone) before a
 * Drive action. The caller watches [DriveManager.auth] for [DriveAuthState.Success] and then
 * continues the requested upload automatically.
 */
@Composable
fun DriveConnectDialog(onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    val driveAuth by DriveManager.auth.collectAsState()

    AlertDialog(
        onDismissRequest = {
            DriveManager.cancelBrowserAuth()
            DriveManager.resetAuthState()
            onCancel()
        },
        title = { Text("Connect Google Drive") },
        text = {
            Column {
                when (val auth = driveAuth) {
                    DriveAuthState.Idle, DriveAuthState.Starting -> {
                        Text("Starting Google sign-in…")
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Your browser will open the Google Drive login page. The upload starts automatically after you sign in.",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                    is DriveAuthState.WaitingForBrowser -> {
                        Text(
                            "Complete sign-in in your browser: tap Allow on the Google page, then come back to Tana Kosam. The upload starts automatically after sign-in.",
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Browser didn't open? Tap here to open the Google sign-in page.",
                            fontSize = 13.sp,
                            color = colors.primary,
                            modifier = Modifier.clickable {
                                runCatching { uriHandler.openUri(auth.url) }
                            }
                        )
                    }
                    DriveAuthState.Finishing -> {
                        Text("Finishing Google sign-in…")
                    }
                    DriveAuthState.Success -> {
                        Text("Google Drive connected. Starting your upload…")
                    }
                    is DriveAuthState.Error -> {
                        Text(
                            "Google Drive sign-in failed: ${auth.message}",
                            color = colors.error
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Tap Try again to reopen the Google login page.",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (val auth = driveAuth) {
                is DriveAuthState.WaitingForBrowser -> {
                    TextButton(onClick = { runCatching { uriHandler.openUri(auth.url) } }) {
                        Text("Open sign-in page")
                    }
                }
                is DriveAuthState.Error -> {
                    TextButton(onClick = {
                        DriveManager.resetAuthState()
                        DriveManager.startBrowserAuth()
                    }) {
                        Text("Try again")
                    }
                }
                else -> Unit
            }
        },
        dismissButton = {
            TextButton(onClick = {
                DriveManager.cancelBrowserAuth()
                DriveManager.resetAuthState()
                onCancel()
            }) {
                Text("Cancel")
            }
        }
    )
}
