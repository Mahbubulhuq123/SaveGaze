package com.savegaze.update

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.savegaze.ui.theme.ctaButtonColors
import com.savegaze.ui.theme.saveGazeColors
import java.util.Locale

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "Unknown size"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.getDefault(), "%.1f GB", gb)
        mb >= 1.0 -> String.format(Locale.getDefault(), "%.1f MB", mb)
        kb >= 1.0 -> String.format(Locale.getDefault(), "%.1f KB", kb)
        else -> "$bytes B"
    }
}

private data class ReminderOption(
    val title: String,
    val subtitle: String,
    val delayMillis: Long
)

private val reminderOptions = listOf(
    ReminderOption(
        title = "Next launch",
        subtitle = "Ask again next time SaveGaze opens",
        delayMillis = 0L
    ),
    ReminderOption(
        title = "In 4 hours",
        subtitle = "Snooze reminder for 4 hours",
        delayMillis = 4 * 3600 * 1000L
    ),
    ReminderOption(
        title = "Tomorrow",
        subtitle = "Remind in 24 hours",
        delayMillis = 24 * 3600 * 1000L
    ),
    ReminderOption(
        title = "In 3 days",
        subtitle = "Remind in 3 days",
        delayMillis = 3 * 24 * 3600 * 1000L
    ),
    ReminderOption(
        title = "Manual only",
        subtitle = "Check from Settings when ready",
        delayMillis = Long.MAX_VALUE - 1000000000L
    )
)

@Composable
fun UpdateDialog(
    status: UpdateStatus,
    currentVersion: String,
    onStartDownload: (UpdateInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onInstallApk: (java.io.File) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    onDismissWithDontShowAgain: (versionName: String) -> Unit = {},
    onRemindLater: (delayMillis: Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (status is UpdateStatus.Idle || status is UpdateStatus.UpToDate || status is UpdateStatus.Checking) {
        return
    }

    val ext = MaterialTheme.saveGazeColors
    val isDownloading = status is UpdateStatus.Downloading
    var showCancelConfirm by remember { mutableStateOf(false) }
    var showReminderOptions by remember { mutableStateOf(false) }
    var selectedReminderIndex by remember { mutableIntStateOf(0) }
    var dontShowAgain by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = {
            if (!isDownloading) {
                when {
                    showReminderOptions -> showReminderOptions = false
                    showCancelConfirm -> showCancelConfirm = false
                    else -> onDismiss()
                }
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !isDownloading,
            dismissOnClickOutside = !isDownloading
        ),
        containerColor = ext.cardSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.padding(16.dp),
        title = null,
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
            ) {
                when (status) {
                    is UpdateStatus.UpdateAvailable -> {
                        if (showReminderOptions) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Schedule,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "Remind later",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Choose when to be reminded about v${status.info.versionName}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                reminderOptions.forEachIndexed { index, option ->
                                    val selected = selectedReminderIndex == index
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                                        else ext.subtleSurface,
                                        border = BorderStroke(
                                            width = 1.dp,
                                            color = if (selected) MaterialTheme.colorScheme.primary
                                            else ext.cardBorder
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(role = Role.RadioButton) { selectedReminderIndex = index }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            RadioButton(
                                                selected = selected,
                                                onClick = { selectedReminderIndex = index },
                                                colors = RadioButtonDefaults.colors(
                                                    selectedColor = MaterialTheme.colorScheme.primary
                                                )
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Column {
                                                Text(
                                                    text = option.title,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Text(
                                                    text = option.subtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (showCancelConfirm) {
                            Text(
                                text = "Skip v${status.info.versionName}?",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = "You can update later from Settings.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(12.dp))

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Checkbox) { dontShowAgain = !dontShowAgain }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = dontShowAgain,
                                    onCheckedChange = { dontShowAgain = it },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = MaterialTheme.colorScheme.primary
                                    )
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Don't show again for v${status.info.versionName}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.SystemUpdate,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "Update available",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = ext.subtleSurface,
                                    border = BorderStroke(1.dp, ext.cardBorder)
                                ) {
                                    Text(
                                        text = "v$currentVersion",
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Text(
                                    text = "  ->  ",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Text(
                                        text = "v${status.info.versionName}",
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (status.info.apkSize > 0L) {
                                    Text(
                                        text = "Size: ${formatBytes(status.info.apkSize)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (status.info.publishedAt.isNotBlank()) {
                                    Text(
                                        text = "Released: ${status.info.publishedAt.take(10)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 160.dp),
                                shape = RoundedCornerShape(8.dp),
                                color = ext.subtleSurface,
                                border = BorderStroke(1.dp, ext.cardBorder)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .padding(12.dp)
                                ) {
                                    Text(
                                        text = "Release notes",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = status.info.releaseNotes.ifBlank { "Bug fixes and stability improvements." },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    is UpdateStatus.Downloading -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.CloudDownload,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Downloading update",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        LinearProgressIndicator(
                            progress = { status.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            trackColor = ext.subtleSurface
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val percent = (status.progress * 100).toInt()
                            Text(
                                text = "$percent%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "${formatBytes(status.downloadedBytes)} / ${formatBytes(status.totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    is UpdateStatus.DownloadCompleted -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = ext.positive,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Ready to install",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = "SaveGaze v${status.info.versionName} is downloaded and ready to install.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    is UpdateStatus.PermissionRequired -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Security,
                                contentDescription = null,
                                tint = ext.warning,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Install permission needed",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = "Allow 'Install unknown apps' for SaveGaze in Android settings to finish updating.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    is UpdateStatus.Error -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = ext.destructive,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Update failed",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = status.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.destructive
                        )
                    }

                    else -> {}
                }
            }
        },
        confirmButton = {
            when (status) {
                is UpdateStatus.UpdateAvailable -> {
                    if (showReminderOptions) {
                        Button(
                            onClick = {
                                val delay = reminderOptions[selectedReminderIndex].delayMillis
                                showReminderOptions = false
                                onRemindLater(delay)
                            },
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Save")
                        }
                    } else if (showCancelConfirm) {
                        Button(
                            onClick = {
                                showCancelConfirm = false
                                onStartDownload(status.info)
                            },
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Update now")
                        }
                    } else {
                        Button(
                            onClick = {
                                showCancelConfirm = false
                                showReminderOptions = false
                                onStartDownload(status.info)
                            },
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Update")
                        }
                    }
                }

                is UpdateStatus.Downloading -> {
                    OutlinedButton(
                        onClick = onCancelDownload,
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Cancel")
                    }
                }

                is UpdateStatus.DownloadCompleted -> {
                    Button(
                        onClick = { onInstallApk(status.apkFile) },
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Install")
                    }
                }

                is UpdateStatus.PermissionRequired -> {
                    Button(
                        onClick = onOpenSettings,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Open settings")
                    }
                }

                is UpdateStatus.Error -> {
                    Button(
                        onClick = onDismiss,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Close")
                    }
                }

                else -> {}
            }
        },
        dismissButton = {
            if (status is UpdateStatus.UpdateAvailable) {
                if (showReminderOptions) {
                    TextButton(onClick = { showReminderOptions = false }) {
                        Text("Back")
                    }
                } else if (showCancelConfirm) {
                    TextButton(
                        onClick = {
                            val info = status.info
                            if (dontShowAgain) {
                                onDismissWithDontShowAgain(info.versionName)
                            } else {
                                onDismiss()
                            }
                            showCancelConfirm = false
                        }
                    ) {
                        Text("Skip")
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { showCancelConfirm = true }) {
                            Text("Skip")
                        }
                        OutlinedButton(
                            onClick = { showReminderOptions = true },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Later")
                        }
                    }
                }
            } else if (status is UpdateStatus.PermissionRequired) {
                TextButton(onClick = { onInstallApk(status.apkFile) }) {
                    Text("Try install")
                }
            }
        }
    )
}
