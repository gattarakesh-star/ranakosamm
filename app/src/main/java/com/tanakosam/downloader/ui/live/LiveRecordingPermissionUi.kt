package com.tanakosam.downloader.ui.live

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tanakosam.downloader.data.live.LiveRecordingPermissions

data class LivePermissionState(
    val exactAlarm: Boolean,
    val ignoringBattery: Boolean,
    val notifications: Boolean
)

data class LivePermissionUi(
    val state: LivePermissionState,
    val refresh: () -> Unit
)

/** Permission state that refreshes whenever the user returns from a system settings screen. */
@Composable
fun rememberLiveRecordingPermissions(): LivePermissionUi {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    fun read() = LivePermissionState(
        exactAlarm = LiveRecordingPermissions.canScheduleExactAlarms(context),
        ignoringBattery = LiveRecordingPermissions.isIgnoringBatteryOptimizations(context),
        notifications = LiveRecordingPermissions.canPostNotifications(context)
    )
    var state by remember { mutableStateOf(read()) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME || event == Lifecycle.Event.ON_START) {
                state = read()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return LivePermissionUi(state = state, refresh = { state = read() })
}

@Composable
fun ReliabilityWarningCard(
    text: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = colors.errorContainer)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.WarningAmber,
                    contentDescription = null,
                    tint = colors.onErrorContainer,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = colors.onErrorContainer,
                    modifier = Modifier.weight(1f)
                )
            }
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End
                ) {
                    TextButton(onClick = onAction) {
                        Text(
                            actionLabel,
                            fontWeight = FontWeight.Bold,
                            color = colors.error
                        )
                    }
                }
            }
        }
    }
}
