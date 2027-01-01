package com.tanakosam.downloader.ui.live

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tanakosam.downloader.data.live.LiveRecording
import com.tanakosam.downloader.data.live.LiveRecordingPermissions
import com.tanakosam.downloader.data.live.LiveRecordingScheduler
import com.tanakosam.downloader.data.live.LiveRecordingStatus
import com.tanakosam.downloader.data.live.LiveRecordingStore
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

private enum class LengthMode { DURATION, END_TIME }

private const val MAX_DURATION_SECONDS = 24L * 3600L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleLiveRecordingDialog(
    sourceUrl: String,
    streamUrl: String,
    defaultTitle: String,
    formatLabel: String,
    userAgent: String?,
    initial: LiveRecording? = null,
    allowImmediate: Boolean = false,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val immediateAllowed = allowImmediate && initial == null
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val permissions = rememberLiveRecordingPermissions()

    var title by remember(initial?.id) {
        mutableStateOf(initial?.title ?: defaultTitle)
    }
    var startAt by remember(initial?.id) {
        mutableStateOf(initial?.startAt ?: defaultStartAt())
    }
    var startNow by remember(initial?.id) {
        mutableStateOf(initial == null && allowImmediate)
    }
    var mode by remember(initial?.id) { mutableStateOf(LengthMode.DURATION) }
    val initialDuration = initial?.durationSeconds ?: 30L * 60L
    var hoursText by remember(initial?.id) {
        mutableStateOf((initialDuration / 3600L).toString())
    }
    var minutesText by remember(initial?.id) {
        mutableStateOf(((initialDuration % 3600L) / 60L).toString())
    }
    var secondsText by remember(initial?.id) {
        mutableStateOf((initialDuration % 60L).toString())
    }
    var endAt by remember(initial?.id) {
        mutableStateOf((initial?.endAt ?: ((initial?.startAt ?: startAt) + initialDuration * 1000L)))
    }
    var attempted by remember { mutableStateOf(false) }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissions.refresh()
        if (!granted) {
            LiveRecordingPermissions.openNotificationSettings(context)
        }
    }

    fun editDate(current: Long, onPicked: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = current }
        DatePickerDialog(
            context,
            { _, year, month, day ->
                cal.set(Calendar.YEAR, year)
                cal.set(Calendar.MONTH, month)
                cal.set(Calendar.DAY_OF_MONTH, day)
                onPicked(cal.timeInMillis)
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    fun editTime(current: Long, onPicked: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = current }
        TimePickerDialog(
            context,
            { _, hour, minute ->
                cal.set(Calendar.HOUR_OF_DAY, hour)
                cal.set(Calendar.MINUTE, minute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                onPicked(cal.timeInMillis)
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            false
        ).show()
    }

    val now = System.currentTimeMillis()
    val durationSeconds: Long = if (mode == LengthMode.DURATION) {
        val h = hoursText.toLongOrNull() ?: -1L
        val m = minutesText.toLongOrNull() ?: -1L
        val s = secondsText.toLongOrNull() ?: -1L
        if (h < 0L || m < 0L || s < 0L) -1L else h * 3600L + m * 60L + s
    } else {
        (endAt - startAt) / 1000L
    }
    val startError = when {
        startNow -> null
        startAt <= now + 1000L -> "Pick a start time in the future."
        else -> null
    }
    val durationError = when {
        mode == LengthMode.DURATION &&
            (hoursText.toLongOrNull() == null || minutesText.toLongOrNull() == null ||
                secondsText.toLongOrNull() == null) -> "Enter numbers for hours, minutes and seconds."
        mode == LengthMode.END_TIME && endAt <= startAt -> "End time must be after the start time."
        durationSeconds <= 0L -> "Recording length must be at least 1 second."
        durationSeconds > MAX_DURATION_SECONDS -> "Maximum recording length is 24 hours."
        else -> null
    }
    val titleError = if (title.trim().isBlank()) "Enter a name for this recording." else null
    val canSave = startError == null && durationError == null && titleError == null

    fun save() {
        attempted = true
        if (!canSave) return
        if (!startNow && startAt <= System.currentTimeMillis() + 1000L) return
        val cleanTitle = title.trim().take(100)
        val cleanLabel = formatLabel.trim().ifBlank { "HLS live" }
        val start = if (startNow) System.currentTimeMillis() else startAt
        val duration = if (startNow && mode == LengthMode.END_TIME) 30L * 60L else durationSeconds
        val end = start + duration * 1000L
        val updatedAt = System.currentTimeMillis()
        val existing = initial
        if (existing != null) {
            LiveRecordingScheduler.cancel(context, existing.id)
            val updated = LiveRecordingStore.update(context, existing.id) {
                it.copy(
                    sourceUrl = sourceUrl,
                    streamUrl = streamUrl,
                    title = cleanTitle,
                    formatLabel = cleanLabel,
                    userAgent = userAgent,
                    startAt = start,
                    durationSeconds = duration,
                    endAt = end,
                    status = LiveRecordingStatus.SCHEDULED,
                    recordedSeconds = 0L,
                    outputPath = null,
                    error = null,
                    updatedAt = updatedAt,
                    startedAt = null,
                    endedAt = null
                )
            }
            if (updated != null) {
                LiveRecordingScheduler.schedule(context, updated)
            }
        } else {
            val recording = LiveRecording(
                id = "live-${UUID.randomUUID()}",
                sourceUrl = sourceUrl,
                streamUrl = streamUrl,
                title = cleanTitle,
                formatLabel = cleanLabel,
                userAgent = userAgent,
                startAt = start,
                durationSeconds = duration,
                endAt = end,
                createdAt = updatedAt,
                updatedAt = updatedAt
            )
            LiveRecordingStore.add(context, recording)
            if (startNow) {
                LiveRecordingScheduler.triggerNow(context, recording.id)
            } else {
                LiveRecordingScheduler.schedule(context, recording)
            }
        }
        onSaved()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = colors.surface,
                tonalElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * 0.94f)
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp)
                ) {
                    Text(
                        if (initial != null) "Edit live recording"
                        else if (startNow) "Record live channel"
                        else "Schedule live recording",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (startNow) {
                            "Tana Kosam will start recording this channel now in the background " +
                                "(screen off is fine) and save the clip to Downloads/TanaKosam."
                        } else {
                            "Tana Kosam will wake up at the exact start time, record in the background " +
                                "(screen off is fine) and save the clip to Downloads/TanaKosam."
                        },
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = colors.onSurfaceVariant
                    )

                    if (immediateAllowed) {
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = startNow,
                                onClick = {
                                    startNow = true
                                    mode = LengthMode.DURATION
                                },
                                label = { Text("Record now") }
                            )
                            FilterChip(
                                selected = !startNow,
                                onClick = { startNow = false },
                                label = { Text("Schedule") }
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it.take(100) },
                        label = { Text("Recording name") },
                        singleLine = true,
                        isError = attempted && titleError != null,
                        supportingText = if (attempted && titleError != null) {
                            { Text(titleError) }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    )

                    Spacer(Modifier.height(14.dp))

                    if (!startNow) {
                    Text(
                        "Start time",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                editDate(startAt) { picked ->
                                    val time = Calendar.getInstance().apply { timeInMillis = startAt }
                                    val updated = Calendar.getInstance().apply {
                                        timeInMillis = picked
                                        set(Calendar.HOUR_OF_DAY, time.get(Calendar.HOUR_OF_DAY))
                                        set(Calendar.MINUTE, time.get(Calendar.MINUTE))
                                        set(Calendar.SECOND, 0)
                                        set(Calendar.MILLISECOND, 0)
                                    }.timeInMillis
                                    startAt = updated
                                    if (mode == LengthMode.END_TIME && endAt <= updated) {
                                        endAt = updated + 30L * 60L * 1000L
                                    }
                                }
                            },
                            modifier = Modifier.weight(1.25f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                Icons.Default.CalendarMonth,
                                contentDescription = null,
                                modifier = Modifier.height(18.dp)
                            )
                            Spacer(Modifier.height(0.dp))
                            Text(
                                " " + formatDate(startAt),
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                editTime(startAt) { picked ->
                                    startAt = picked
                                    if (mode == LengthMode.END_TIME && endAt <= picked) {
                                        endAt = picked + 30L * 60L * 1000L
                                    }
                                }
                            },
                            modifier = Modifier.weight(0.95f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                Icons.Default.Schedule,
                                contentDescription = null,
                                modifier = Modifier.height(18.dp)
                            )
                            Text(
                                " " + formatTime(startAt),
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                    }
                    if (attempted && startError != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            startError,
                            fontSize = 11.sp,
                            color = colors.error
                        )
                    }
                    }

                    Spacer(Modifier.height(14.dp))

                    Text(
                        if (startNow) "Recording length" else "Stop recording",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = mode == LengthMode.DURATION,
                            onClick = { mode = LengthMode.DURATION },
                            label = { Text("After a duration") }
                        )
                        if (!startNow) {
                            FilterChip(
                                selected = mode == LengthMode.END_TIME,
                                onClick = {
                                    mode = LengthMode.END_TIME
                                    val currentDuration = durationSeconds.coerceAtLeast(60L)
                                    if (endAt <= startAt) {
                                        endAt = startAt + currentDuration * 1000L
                                    }
                                },
                                label = { Text("At an end time") }
                            )
                        }
                    }

                    if (mode == LengthMode.DURATION) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DurationField(
                                value = hoursText,
                                onValueChange = { hoursText = digitsOnly(it, 2) },
                                label = "Hours",
                                modifier = Modifier.weight(1f)
                            )
                            DurationField(
                                value = minutesText,
                                onValueChange = { minutesText = digitsOnly(it, 2) },
                                label = "Minutes",
                                modifier = Modifier.weight(1f)
                            )
                            DurationField(
                                value = secondsText,
                                onValueChange = { secondsText = digitsOnly(it, 2) },
                                label = "Seconds",
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "15m" to 15 * 60L,
                                "30m" to 30 * 60L,
                                "1h" to 3600L,
                                "2h" to 7200L
                            ).forEach { (label, secs) ->
                                OutlinedButton(
                                    onClick = {
                                        hoursText = (secs / 3600L).toString()
                                        minutesText = ((secs % 3600L) / 60L).toString()
                                        secondsText = (secs % 60L).toString()
                                    },
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                        horizontal = 10.dp,
                                        vertical = 4.dp
                                    ),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(label, fontSize = 11.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Recording length: ${formatDurationClock(durationSeconds.coerceAtLeast(0L))}",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                    } else {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    editDate(endAt) { picked ->
                                        val time = Calendar.getInstance().apply { timeInMillis = endAt }
                                        endAt = Calendar.getInstance().apply {
                                            timeInMillis = picked
                                            set(Calendar.HOUR_OF_DAY, time.get(Calendar.HOUR_OF_DAY))
                                            set(Calendar.MINUTE, time.get(Calendar.MINUTE))
                                            set(Calendar.SECOND, 0)
                                            set(Calendar.MILLISECOND, 0)
                                        }.timeInMillis
                                    }
                                },
                                modifier = Modifier.weight(1.25f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    Icons.Default.CalendarMonth,
                                    contentDescription = null,
                                    modifier = Modifier.height(18.dp)
                                )
                                Text(
                                    " " + formatDate(endAt),
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    editTime(endAt) { picked -> endAt = picked }
                                },
                                modifier = Modifier.weight(0.95f),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(
                                    Icons.Default.Schedule,
                                    contentDescription = null,
                                    modifier = Modifier.height(18.dp)
                                )
                                Text(
                                    " " + formatTime(endAt),
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            }
                        }
                        if (startError == null && durationError == null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Recording length: ${formatDurationClock(durationSeconds)}",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    if (durationError != null && (attempted || mode == LengthMode.END_TIME && endAt <= startAt)) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            durationError,
                            fontSize = 11.sp,
                            color = colors.error
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    if (!startNow && !permissions.state.exactAlarm) {
                        ReliabilityWarningCard(
                            text = "Exact alarms are off. Android may start the recording late while the phone is idle. Allow \"Alarms & reminders\" for on-time starts.",
                            actionLabel = "Allow exact alarms",
                            onAction = { LiveRecordingPermissions.openExactAlarmSettings(context) }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (!permissions.state.ignoringBattery) {
                        ReliabilityWarningCard(
                            text = "Battery optimization can stop long recordings when the screen is off. Disable it for Tana Kosam for reliable background recording.",
                            actionLabel = "Disable battery optimization",
                            onAction = { LiveRecordingPermissions.requestIgnoreBatteryOptimizations(context) }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (!permissions.state.notifications) {
                        ReliabilityWarningCard(
                            text = "Notifications are off. Allow them so you can see the live recording progress and stop it from the notification shade.",
                            actionLabel = "Allow notifications",
                            onAction = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    LiveRecordingPermissions.openNotificationSettings(context)
                                }
                            }
                        )
                        Spacer(Modifier.height(8.dp))
                    }

                    Divider(color = colors.outlineVariant)
                    Spacer(Modifier.height(10.dp))

                    Text(
                        "Audio + video are recorded as-is (no re-encode) from the start time onward. " +
                            "Keep internet on; Wi-Fi or mobile data both work. DRM-protected streams cannot be recorded.",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = colors.onSurfaceVariant
                    )

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel")
                        }
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = { save() },
                            enabled = canSave,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                if (initial != null) "Save changes"
                                else if (startNow) "Start recording"
                                else if (!permissions.state.exactAlarm) "Schedule anyway"
                                else "Schedule recording",
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DurationField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
        shape = RoundedCornerShape(12.dp)
    )
}

private fun defaultStartAt(): Long {
    val now = System.currentTimeMillis()
    // Next full minute, at least ~1 minute from now.
    return ((now + 120_000L) / 60_000L) * 60_000L
}

private fun digitsOnly(value: String, maxLen: Int): String =
    value.filter { it.isDigit() }.take(maxLen)

private fun formatDate(ms: Long): String =
    SimpleDateFormat("EEE, d MMM yyyy", Locale.getDefault()).format(Date(ms))

private fun formatTime(ms: Long): String =
    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ms))

private fun formatDurationClock(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600L
    val m = (s % 3600L) / 60L
    val sec = s % 60L
    return if (h > 0) String.format(Locale.US, "%dh %02dm %02ds", h, m, sec)
    else String.format(Locale.US, "%dm %02ds", m, sec)
}
