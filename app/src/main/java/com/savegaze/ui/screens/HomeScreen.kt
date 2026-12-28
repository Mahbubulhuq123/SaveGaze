package com.savegaze.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.savegaze.data.BlurStyle
import com.savegaze.data.PreferencesManager
import com.savegaze.guard.BankingLockForegroundService
import com.savegaze.guard.BlockPChallengeDialog
import com.savegaze.guard.ContentGuardRules
import com.savegaze.guard.EmailOtpConfig
import com.savegaze.guard.SaveGazeVpnService
import com.savegaze.guard.TelegramOtpConfig
import com.savegaze.guard.UnlockMethod
import com.savegaze.ml.GenderFilter
import com.savegaze.service.DetectorStatus
import com.savegaze.service.SaveGazeAccessibilityService
import com.savegaze.service.SaveGazeMediaListenerService
import com.savegaze.ui.theme.SaveGazeCard
import com.savegaze.ui.theme.SettingsSectionHeader
import com.savegaze.ui.theme.StatusDot
import com.savegaze.ui.theme.ctaButtonColors
import com.savegaze.ui.theme.saveGazeColors
import com.savegaze.update.AppUpdateManager
import com.savegaze.update.UpdateStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val serviceName = ComponentName(context, SaveGazeAccessibilityService::class.java)
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabledServices.contains(serviceName.flattenToString())
}

private enum class ProtectionState {
    CHECKING,
    OFF,
    PAUSED,
    STARTING,
    ERROR,
    ACTIVE
}

private enum class HealthLevel {
    OK,
    WARN,
    ERROR,
    NEUTRAL
}

private fun formatFrameAge(lastFrameAtMillis: Long, nowMillis: Long): String {
    if (lastFrameAtMillis <= 0L) return "Not yet"
    val ageMillis = (nowMillis - lastFrameAtMillis).coerceAtLeast(0L)
    return when {
        ageMillis < 2_000L -> "Just now"
        ageMillis < 60_000L -> "${ageMillis / 1000}s ago"
        else -> "${ageMillis / 60_000}m ago"
    }
}

private fun frameHealthLevel(lastFrameAtMillis: Long, nowMillis: Long): HealthLevel {
    if (lastFrameAtMillis <= 0L) return HealthLevel.NEUTRAL
    val ageMillis = (nowMillis - lastFrameAtMillis).coerceAtLeast(0L)
    return if (ageMillis > 5_000L) HealthLevel.WARN else HealthLevel.OK
}

private fun genderDisplayLabel(filter: GenderFilter): String = when (filter) {
    GenderFilter.NONE -> "None"
    GenderFilter.FEMALE_ONLY -> "Female"
    GenderFilter.MALE_ONLY -> "Male"
    GenderFilter.BOTH -> "Both"
}

@Composable
fun HomeScreen(
    preferencesManager: PreferencesManager,
    updateManager: AppUpdateManager,
    onOpenSettings: (SettingsSection) -> Unit = {},
    onOpenGuard: () -> Unit = {},
    onRequestVpnStart: () -> Unit = {},
    hasMediaProjection: Boolean = true,
    hasAudioPermission: Boolean = true,
    onRequestMediaProjection: () -> Unit = {},
    onRequestAudioPermissions: () -> Unit = {},
    onStopAudioCast: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val ext = MaterialTheme.saveGazeColors

    val updateStatus by updateManager.status.collectAsState()

    var isServiceEnabled by remember { mutableStateOf<Boolean?>(null) }
    var isMediaSyncEnabled by remember { mutableStateOf(SaveGazeMediaListenerService.isNotificationAccessEnabled(context)) }
    val masterEnabled by preferencesManager.isEnabledFlow.collectAsState(initial = null)
    val health by SaveGazeAccessibilityService.healthFlow.collectAsState()
    val bankingLockActive by BankingLockForegroundService.isRunningFlow.collectAsState()
    val vpnRunning by SaveGazeVpnService.isRunningFlow.collectAsState()
    val masterHash by preferencesManager.masterPasswordHashFlow.collectAsState(initial = null)
    val unlockMethod by preferencesManager.unlockMethodFlow.collectAsState(initial = UnlockMethod.PASSWORD_AND_SENTENCE)
    val emailOtpConfig by preferencesManager.emailOtpConfigFlow.collectAsState(initial = EmailOtpConfig())
    val telegramOtpConfig by preferencesManager.telegramOtpConfigFlow.collectAsState(initial = TelegramOtpConfig())
    val tamperEnabled by preferencesManager.tamperGuardEnabledFlow.collectAsState(initial = false)
    val recentBlocks by preferencesManager.recentBlockCountFlow.collectAsState(initial = 0)
    val totalBlocks by preferencesManager.totalBlockedCountFlow.collectAsState(initial = 0)

    var pendingChallengeTitle by remember { mutableStateOf<String?>(null) }
    var pendingChallengeAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showBankingPauseConfirm by remember { mutableStateOf(false) }
    var hasUsageAccess by remember { mutableStateOf(BankingLockForegroundService.hasUsageAccess(context)) }
    var hasOverlayPerm by remember { mutableStateOf(BankingLockForegroundService.hasOverlayPermission(context)) }
    var canAutoResume by remember { mutableStateOf(SaveGazeAccessibilityService.canAutoResumeAccessibility(context)) }

    val resumeSaveGaze: () -> Unit = {
        if (SaveGazeAccessibilityService.resumeFromBankingPause(context)) {
            Toast.makeText(context, "SaveGaze resumed", Toast.LENGTH_SHORT).show()
            coroutineScope.launch {
                delay(350L)
                isServiceEnabled = isAccessibilityServiceEnabled(context)
                delay(650L)
                isServiceEnabled = isAccessibilityServiceEnabled(context)
            }
        } else {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    fun runGatedIfProtected(title: String, action: () -> Unit) {
        if (tamperEnabled) {
            pendingChallengeTitle = title
            pendingChallengeAction = action
        } else {
            action()
        }
    }

    pendingChallengeTitle?.let { title ->
        BlockPChallengeDialog(
            actionTitle = title,
            storedPasswordHash = masterHash,
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onSuccess = {
                pendingChallengeTitle = null
                val act = pendingChallengeAction
                pendingChallengeAction = null
                act?.invoke()
            },
            onDismiss = {
                pendingChallengeTitle = null
                pendingChallengeAction = null
            }
        )
    }

    if (showBankingPauseConfirm) {
        val permsReady = hasUsageAccess && hasOverlayPerm
        AlertDialog(
            onDismissRequest = { showBankingPauseConfirm = false },
            title = { Text("Pause for banking?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (permsReady) {
                            "Turns off SaveGaze accessibility and VPN so banking apps like NexusPay can open, " +
                                "and locks all other apps until you resume SaveGaze. " +
                                "No unlock challenge is required to start banking mode."
                        } else {
                            "To lock other apps while SaveGaze is paused for banking, grant the one-time permissions below first."
                        }
                    )
                    if (!hasUsageAccess) {
                        OutlinedButton(
                            onClick = {
                                val pkgIntent = Intent(
                                    Settings.ACTION_USAGE_ACCESS_SETTINGS,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(pkgIntent) }
                                    .onFailure {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                        }
                                    }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Allow Usage access")
                        }
                    }
                    if (!hasOverlayPerm) {
                        OutlinedButton(
                            onClick = {
                                val overlayIntent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(overlayIntent) }
                                    .onFailure {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                                        }
                                    }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Allow display over other apps")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = permsReady,
                    onClick = {
                        showBankingPauseConfirm = false
                        val executePause: () -> Unit = {
                            val disabled = SaveGazeAccessibilityService.pauseForBanking(context)
                            if (!disabled) {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            } else {
                                Toast.makeText(
                                    context,
                                    "Banking mode active. Other apps are locked until you resume SaveGaze.",
                                    Toast.LENGTH_LONG
                                ).show()
                                coroutineScope.launch {
                                    delay(400L)
                                    isServiceEnabled = isAccessibilityServiceEnabled(context)
                                    delay(600L)
                                    isServiceEnabled = isAccessibilityServiceEnabled(context)
                                }
                            }
                        }
                        if (ContentGuardRules.requiresChallengeForBankingPause(tamperEnabled)) {
                            runGatedIfProtected("Pause for Banking", executePause)
                        } else {
                            executePause()
                        }
                    }
                ) {
                    Text("Pause now")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBankingPauseConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    val selectedGender by preferencesManager.genderFilterFlow.collectAsState(initial = GenderFilter.NONE)
    val sensitivity by preferencesManager.sensitivityFlow.collectAsState(initial = 0.25f)
    val blurStyle by preferencesManager.blurStyleFlow.collectAsState(initial = BlurStyle.SOLID_BLACK)
    val blurOpacity by preferencesManager.blurOpacityFlow.collectAsState(initial = 100)
    val intimateGuardEnabled by preferencesManager.intimateGuardEnabledFlow.collectAsState(initial = false)
    val intimateAudioEnabled by preferencesManager.intimateAudioEnabledFlow.collectAsState(initial = false)
    val autoMovieCastEnabled by preferencesManager.autoMovieAudioCastEnabledFlow.collectAsState(initial = false)
    val communitySkipEnabled by preferencesManager.communitySkipEnabledFlow.collectAsState(initial = false)

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val enabledNow = isAccessibilityServiceEnabled(context)
                isServiceEnabled = enabledNow
                isMediaSyncEnabled = SaveGazeMediaListenerService.isNotificationAccessEnabled(context)
                hasUsageAccess = BankingLockForegroundService.hasUsageAccess(context)
                hasOverlayPerm = BankingLockForegroundService.hasOverlayPermission(context)
                canAutoResume = SaveGazeAccessibilityService.canAutoResumeAccessibility(context)
                if (BankingLockForegroundService.isBankingPausePersistedActive(context) &&
                    !enabledNow &&
                    !BankingLockForegroundService.isRunningFlow.value &&
                    hasUsageAccess &&
                    hasOverlayPerm
                ) {
                    BankingLockForegroundService.start(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isServiceEnabled = isAccessibilityServiceEnabled(context)
        isMediaSyncEnabled = SaveGazeMediaListenerService.isNotificationAccessEnabled(context)
        hasUsageAccess = BankingLockForegroundService.hasUsageAccess(context)
        hasOverlayPerm = BankingLockForegroundService.hasOverlayPermission(context)
        canAutoResume = SaveGazeAccessibilityService.canAutoResumeAccessibility(context)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val systemEnabled = isServiceEnabled == true
    val protectionState = when {
        isServiceEnabled == null -> ProtectionState.CHECKING
        !systemEnabled -> ProtectionState.OFF
        masterEnabled == null -> ProtectionState.CHECKING
        masterEnabled == false -> ProtectionState.PAUSED
        health.detectorStatus == DetectorStatus.FAILED -> ProtectionState.ERROR
        !health.overlayActive && health.lastError != null -> ProtectionState.ERROR
        !health.serviceRunning ||
            health.detectorStatus == DetectorStatus.LOADING ||
            !health.overlayActive -> ProtectionState.STARTING
        else -> ProtectionState.ACTIVE
    }

    val bankingModeShown = bankingLockActive && !systemEnabled
    val statusDotColor = when {
        bankingModeShown -> ext.warning
        protectionState == ProtectionState.ACTIVE -> ext.positive
        protectionState == ProtectionState.PAUSED || protectionState == ProtectionState.STARTING -> ext.warning
        protectionState == ProtectionState.ERROR -> ext.destructive
        else -> MaterialTheme.colorScheme.outline
    }

    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(systemEnabled, masterEnabled) {
        if (systemEnabled && masterEnabled == true) {
            while (true) {
                nowMillis = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val selectGender: (GenderFilter) -> Unit = { target ->
        if (target != selectedGender) {
            val apply = {
                coroutineScope.launch { preferencesManager.setGenderFilter(target) }
                Unit
            }
            if (ContentGuardRules.requiresChallengeForGenderChange(tamperEnabled, selectedGender, target)) {
                runGatedIfProtected("Change Gender Filter", apply)
            } else {
                apply()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Text(
            text = "SaveGaze",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "On-device screen blur and content blocking",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(16.dp))

        val currentUpdate = updateStatus
        if (currentUpdate is UpdateStatus.UpdateAvailable) {
            val info = currentUpdate.info
            SaveGazeCard(
                modifier = Modifier.clickable { updateManager.checkForUpdates(manual = true) }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Update v${info.versionName} available",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Download and install in place",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { updateManager.startDownload(info) },
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Update")
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // Protection & Gender quick control (one cohesive primary card)
        SaveGazeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (protectionState == ProtectionState.CHECKING || protectionState == ProtectionState.STARTING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = statusDotColor
                    )
                } else {
                    StatusDot(color = statusDotColor, size = 10.dp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            bankingModeShown -> "Banking mode active"
                            protectionState == ProtectionState.CHECKING -> "Checking status"
                            protectionState == ProtectionState.OFF -> "Accessibility off"
                            protectionState == ProtectionState.PAUSED -> "Protection paused"
                            protectionState == ProtectionState.STARTING -> "Starting"
                            protectionState == ProtectionState.ERROR -> "Needs attention"
                            else -> "Protection active"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = when {
                            bankingModeShown -> if (canAutoResume) {
                                "Only banking apps allowed. Tap below to resume SaveGaze."
                            } else {
                                "Only banking apps allowed. Resume SaveGaze when done."
                            }
                            protectionState == ProtectionState.CHECKING -> "Checking accessibility service"
                            protectionState == ProtectionState.OFF -> "Enable accessibility access to start"
                            protectionState == ProtectionState.PAUSED -> "Scanning and blurring are off"
                            protectionState == ProtectionState.STARTING -> "Loading detector and overlay"
                            protectionState == ProtectionState.ERROR -> health.lastError ?: "Could not start — reopen the app"
                            else -> if (selectedGender == GenderFilter.NONE) {
                                "Running — select a gender below to blur content"
                            } else {
                                "Blurring ${genderDisplayLabel(selectedGender).lowercase(Locale.getDefault())} content"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = systemEnabled && masterEnabled == true,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            runGatedIfProtected("Pause SaveGaze Protection") {
                                coroutineScope.launch { preferencesManager.setIsEnabled(false) }
                            }
                        } else {
                            coroutineScope.launch { preferencesManager.setIsEnabled(true) }
                        }
                    },
                    enabled = systemEnabled && protectionState != ProtectionState.CHECKING
                )
            }

            if (bankingModeShown) {
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = resumeSaveGaze,
                    colors = ctaButtonColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Resume SaveGaze")
                }
                if (!canAutoResume) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = {
                            val endLock: () -> Unit = {
                                SaveGazeAccessibilityService.endBankingPauseWithoutResuming(context)
                            }
                            if (ContentGuardRules.requiresChallengeToBypassBankingLock(tamperEnabled, canAutoResume)) {
                                runGatedIfProtected("Turn Off Banking Lock", endLock)
                            } else {
                                endLock()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 44.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(if (tamperEnabled) "Turn off without resuming" else "Turn off banking pause")
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Tip: grant WRITE_SECURE_SETTINGS once via ADB for 1-tap auto-resume without opening Settings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (protectionState == ProtectionState.OFF) {
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = resumeSaveGaze,
                    colors = ctaButtonColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (canAutoResume) "Resume SaveGaze" else "Open accessibility settings")
                }
            }

            if (systemEnabled && !bankingLockActive) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        hasUsageAccess = BankingLockForegroundService.hasUsageAccess(context)
                        hasOverlayPerm = BankingLockForegroundService.hasOverlayPermission(context)
                        showBankingPauseConfirm = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 44.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Pause for banking")
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Gender filter",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = genderDisplayLabel(selectedGender),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GenderQuickChip(
                    label = "None",
                    selected = selectedGender == GenderFilter.NONE,
                    modifier = Modifier.weight(1f),
                    onClick = { selectGender(GenderFilter.NONE) }
                )
                GenderQuickChip(
                    label = "Female",
                    selected = selectedGender == GenderFilter.FEMALE_ONLY,
                    modifier = Modifier.weight(1f),
                    onClick = { selectGender(GenderFilter.FEMALE_ONLY) }
                )
                GenderQuickChip(
                    label = "Male",
                    selected = selectedGender == GenderFilter.MALE_ONLY,
                    modifier = Modifier.weight(1f),
                    onClick = { selectGender(GenderFilter.MALE_ONLY) }
                )
                GenderQuickChip(
                    label = "Both",
                    selected = selectedGender == GenderFilter.BOTH,
                    modifier = Modifier.weight(1f),
                    onClick = { selectGender(GenderFilter.BOTH) }
                )
            }

            val genderHint = when {
                selectedGender == GenderFilter.NONE -> "Select a gender to enable screen blurring"
                tamperEnabled -> "Locked while Uninstall lock is on"
                else -> null
            }
            if (genderHint != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = genderHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                Spacer(modifier = Modifier.height(12.dp))
                if (!hasMediaProjection) {
                    OutlinedButton(
                        onClick = onRequestMediaProjection,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Allow screen capture (Android 10)")
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(color = ext.positive)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Screen capture active",
                            style = MaterialTheme.typography.labelMedium,
                            color = ext.positive
                        )
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && intimateGuardEnabled) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = ext.cardBorder)
                Spacer(modifier = Modifier.height(12.dp))
                if (!intimateAudioEnabled && !hasMediaProjection) {
                    Text(
                        text = if (autoMovieCastEnabled) {
                            "Audio capture idle — starts in movie players"
                        } else {
                            "Visual and caption detection active"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (!hasAudioPermission || !hasMediaProjection) {
                    OutlinedButton(
                        onClick = onRequestAudioPermissions,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Enable audio detection")
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(color = ext.positive)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Audio capture active",
                                style = MaterialTheme.typography.labelMedium,
                                color = ext.positive
                            )
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            OutlinedButton(
                                onClick = {
                                    runGatedIfProtected("Stop Audio Capture") {
                                        coroutineScope.launch {
                                            preferencesManager.setIntimateAudioEnabled(false)
                                        }
                                        onStopAudioCast()
                                    }
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Stop")
                            }
                        }
                    }
                }
            }
        }

        // System Status
        if (systemEnabled && masterEnabled == true) {
            SettingsSectionHeader(title = "Status")
            SaveGazeCard {
                HealthRow(
                    label = "Detector",
                    value = when (health.detectorStatus) {
                        DetectorStatus.LOADING -> "Loading"
                        DetectorStatus.READY -> "Ready"
                        DetectorStatus.FAILED -> "Error"
                    },
                    level = when (health.detectorStatus) {
                        DetectorStatus.LOADING -> HealthLevel.NEUTRAL
                        DetectorStatus.READY -> HealthLevel.OK
                        DetectorStatus.FAILED -> HealthLevel.ERROR
                    }
                )

                HealthRow(
                    label = "Overlay",
                    value = if (health.overlayActive) "Active" else "Standby",
                    level = when {
                        health.overlayActive -> HealthLevel.OK
                        health.serviceRunning -> HealthLevel.ERROR
                        else -> HealthLevel.NEUTRAL
                    }
                )

                HealthRow(
                    label = "Last scan",
                    value = formatFrameAge(health.lastFrameAtMillis, nowMillis),
                    level = frameHealthLevel(health.lastFrameAtMillis, nowMillis)
                )

                HealthRow(
                    label = "DNS filter",
                    value = if (vpnRunning) "On ($totalBlocks blocked)" else "Off",
                    level = if (vpnRunning) HealthLevel.OK else HealthLevel.NEUTRAL
                )

                HealthRow(
                    label = "Lockout",
                    value = "$recentBlocks / ${ContentGuardRules.CROSS_BLOCK_LIMIT} in 10m",
                    level = if (recentBlocks > 0) HealthLevel.WARN else HealthLevel.NEUTRAL
                )

                HealthRow(
                    label = "Timestamps",
                    value = when {
                        !communitySkipEnabled -> "Off"
                        !isMediaSyncEnabled -> "Needs access"
                        !health.activeSkipMatchInfo.isNullOrBlank() -> health.activeSkipMatchInfo!!
                        else -> "Ready"
                    },
                    level = when {
                        !communitySkipEnabled -> HealthLevel.NEUTRAL
                        !isMediaSyncEnabled -> HealthLevel.WARN
                        else -> HealthLevel.OK
                    }
                )

                if (communitySkipEnabled && !isMediaSyncEnabled) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Allow notification access")
                    }
                }

                if (!vpnRunning) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onRequestVpnStart,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VpnKey,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Enable DNS filter")
                    }
                }

                health.lastError?.let { error ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.destructive
                    )
                }
            }
        }

        // Shortcuts
        SettingsSectionHeader(title = "Shortcuts")
        SaveGazeCard {
            SettingsShortcutRow(
                icon = Icons.Outlined.People,
                title = "Gender filter",
                value = genderDisplayLabel(selectedGender),
                onClick = { onOpenSettings(SettingsSection.GENDER) }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsShortcutRow(
                icon = Icons.Outlined.Tune,
                title = "Sensitivity",
                value = String.format(Locale.getDefault(), "Threshold %.2f", sensitivity),
                onClick = { onOpenSettings(SettingsSection.SENSITIVITY) }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsShortcutRow(
                icon = Icons.Outlined.Palette,
                title = "Overlay",
                value = "${blurStyle.displayName} · $blurOpacity%",
                onClick = { onOpenSettings(SettingsSection.STYLE) }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsShortcutRow(
                icon = Icons.Outlined.Shield,
                title = "Blocking & lock",
                value = "Websites, keywords, apps, and uninstall lock",
                onClick = onOpenGuard
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun HealthRow(
    label: String,
    value: String,
    level: HealthLevel
) {
    val ext = MaterialTheme.saveGazeColors
    val indicatorColor = when (level) {
        HealthLevel.OK -> ext.positive
        HealthLevel.WARN -> ext.warning
        HealthLevel.ERROR -> ext.destructive
        HealthLevel.NEUTRAL -> MaterialTheme.colorScheme.outline
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusDot(color = indicatorColor, size = 7.dp)
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = if (level == HealthLevel.NEUTRAL) MaterialTheme.colorScheme.onSurface else indicatorColor
        )
    }
}

@Composable
private fun SettingsShortcutRow(
    icon: ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun GenderQuickChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = MaterialTheme.saveGazeColors
    Surface(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton
            ),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else ext.subtleSurface,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else ext.cardBorder
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
        }
    }
}
