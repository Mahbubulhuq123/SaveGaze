package com.savegaze.ui.screens

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.savegaze.data.BlurStyle
import com.savegaze.data.PreferencesManager
import com.savegaze.guard.BlockPChallengeDialog
import com.savegaze.guard.ContentGuardRules
import com.savegaze.guard.DeviceAdminHelper
import com.savegaze.guard.EmailOtpConfig
import com.savegaze.guard.EnableUninstallProtectionDialog
import com.savegaze.guard.TelegramOtpConfig
import com.savegaze.guard.UnlockMethod
import com.savegaze.ml.GenderFilter
import com.savegaze.service.CommunitySkipRules
import com.savegaze.service.DrmAppPolicy
import com.savegaze.service.IntimateActionMode
import com.savegaze.service.SaveGazeAccessibilityService
import com.savegaze.service.SaveGazeMediaListenerService
import com.savegaze.ui.theme.SaveGazeCard
import com.savegaze.ui.theme.StatusDot
import com.savegaze.ui.theme.saveGazeColors
import com.savegaze.update.AppUpdateManager
import com.savegaze.update.UpdateStatus
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/** Anchor targets used by Home shortcuts to deep-link into Settings. */
enum class SettingsSection(val title: String) {
    GENDER("Gender filter"),
    FACE("Blur faces"),
    INTIMATE_GUARD("Video & audio guard"),
    FULL_BODY("Full body"),
    UNINSTALL_PROTECTION("Uninstall lock"),
    SENSITIVITY("Detection sensitivity"),
    INTENSITY("Blur radius"),
    STYLE("Overlay style"),
    OPACITY("Overlay opacity"),
    UPDATES("Updates")
}

@Composable
fun SettingsScreen(
    preferencesManager: PreferencesManager,
    updateManager: AppUpdateManager,
    sectionToReveal: SettingsSection? = null,
    onSectionRevealed: () -> Unit = {},
    hasAudioPermission: Boolean = true,
    hasMediaProjection: Boolean = true,
    onRequestAudioPermissions: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val sectionOffsets = remember { mutableStateMapOf<SettingsSection, Int>() }
    val revealPaddingPx = with(LocalDensity.current) { 12.dp.roundToPx() }
    val targetOffset = sectionToReveal?.let { sectionOffsets[it] }
    val ext = MaterialTheme.saveGazeColors

    val updateStatus by updateManager.status.collectAsState()

    LaunchedEffect(updateStatus) {
        if (updateStatus is UpdateStatus.UpToDate) {
            val ver = updateManager.getCurrentVersionName()
            Toast.makeText(context, "SaveGaze is up to date (v$ver)", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(sectionToReveal, targetOffset) {
        val section = sectionToReveal ?: return@LaunchedEffect
        val offset = sectionOffsets[section] ?: return@LaunchedEffect
        scrollState.animateScrollTo((offset - revealPaddingPx).coerceAtLeast(0))
        onSectionRevealed()
    }

    val selectedGender by preferencesManager.genderFilterFlow.collectAsState(initial = GenderFilter.NONE)
    val autoCheckUpdates by preferencesManager.autoCheckUpdatesFlow.collectAsState(initial = true)
    val remindTimestamp by preferencesManager.remindMeLaterTimestampFlow.collectAsState(initial = 0L)
    val dismissedVersion by preferencesManager.dismissedUpdateVersionFlow.collectAsState(initial = null)
    val sensitivityPreference by preferencesManager.sensitivityFlow.collectAsState(initial = 0.25f)
    var sensitivity by remember { mutableFloatStateOf(sensitivityPreference) }
    val blurIntensityPreference by preferencesManager.blurIntensityFlow.collectAsState(initial = 25)
    var blurIntensity by remember { mutableIntStateOf(blurIntensityPreference) }
    val blurStyle by preferencesManager.blurStyleFlow.collectAsState(initial = BlurStyle.SOLID_BLACK)
    val blurOpacity by preferencesManager.blurOpacityFlow.collectAsState(initial = 100)
    var sliderOpacity by remember { mutableFloatStateOf(blurOpacity.toFloat()) }
    val blurFaces by preferencesManager.blurFacesFlow.collectAsState(initial = false)
    val intimateGuardEnabled by preferencesManager.intimateGuardEnabledFlow.collectAsState(initial = false)
    val intimateAudioEnabled by preferencesManager.intimateAudioEnabledFlow.collectAsState(initial = false)
    val autoMovieCastEnabled by preferencesManager.autoMovieAudioCastEnabledFlow.collectAsState(initial = false)
    val intimateActionMode by preferencesManager.intimateActionModeFlow.collectAsState(initial = IntimateActionMode.SMART_CONTEXT)
    val drmAppPolicy by preferencesManager.drmAppPolicyFlow.collectAsState(initial = DrmAppPolicy.WARN_ONLY)
    val communitySkipEnabled by preferencesManager.communitySkipEnabledFlow.collectAsState(initial = false)
    val severeNudityBlockerEnabled by preferencesManager.severeNudityBlockerEnabledFlow.collectAsState(initial = false)
    val customSkipEntries by preferencesManager.customSkipEntriesFlow.collectAsState(initial = emptyList())
    val lifecycleOwner = LocalLifecycleOwner.current
    var isMediaSyncEnabled by remember {
        mutableStateOf(SaveGazeMediaListenerService.isNotificationAccessEnabled(context))
    }
    var showAddTimestampDialog by remember { mutableStateOf(false) }
    var customTitleInput by remember { mutableStateOf("") }
    var customRangesInput by remember { mutableStateOf("") }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isMediaSyncEnabled = SaveGazeMediaListenerService.isNotificationAccessEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val tamperEnabled by preferencesManager.tamperGuardEnabledFlow.collectAsState(initial = false)
    val masterHash by preferencesManager.masterPasswordHashFlow.collectAsState(initial = null)
    val unlockMethod by preferencesManager.unlockMethodFlow.collectAsState(initial = UnlockMethod.PASSWORD_AND_SENTENCE)
    val emailOtpConfig by preferencesManager.emailOtpConfigFlow.collectAsState(initial = EmailOtpConfig())
    val telegramOtpConfig by preferencesManager.telegramOtpConfigFlow.collectAsState(initial = TelegramOtpConfig())
    var pendingChallengeTitle by remember { mutableStateOf<String?>(null) }
    var pendingChallengeAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showEnableTamperConfirm by remember { mutableStateOf(false) }
    var howItWorksExpanded by remember { mutableStateOf(false) }

    if (showEnableTamperConfirm) {
        EnableUninstallProtectionDialog(
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onConfirm = {
                showEnableTamperConfirm = false
                coroutineScope.launch {
                    preferencesManager.setTamperGuardEnabled(true)
                    DeviceAdminHelper.requestEnable(context)
                }
            },
            onDismiss = { showEnableTamperConfirm = false }
        )
    }

    fun runGatedIfProtected(title: String, action: () -> Unit) {
        if (tamperEnabled) {
            pendingChallengeTitle = title
            pendingChallengeAction = action
        } else {
            action()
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

    if (showAddTimestampDialog) {
        val parsedSegments = remember(customRangesInput) {
            CommunitySkipRules.parseCustomTimestampsInput(customRangesInput)
        }
        AlertDialog(
            onDismissRequest = { showAddTimestampDialog = false },
            containerColor = ext.cardSurface,
            title = { Text("Add timestamps", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column {
                    OutlinedTextField(
                        value = customTitleInput,
                        onValueChange = { customTitleInput = it },
                        label = { Text("Movie or show title") },
                        placeholder = { Text("e.g. Title S01E06") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = customRangesInput,
                        onValueChange = { customRangesInput = it },
                        label = { Text("Time ranges or JSON") },
                        placeholder = { Text("e.g. 35:30-37:10, 42:10-43:00") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (parsedSegments.isNotEmpty()) {
                            "${parsedSegments.size} segment(s) parsed."
                        } else {
                            "Enter start-end ranges (mm:ss-mm:ss) or paste timestamp JSON."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (parsedSegments.isNotEmpty()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val t = customTitleInput.trim()
                        val segs = parsedSegments
                        if (t.isNotBlank() && segs.isNotEmpty()) {
                            coroutineScope.launch {
                                preferencesManager.saveCustomSkipEntry(t, segs)
                            }
                            customTitleInput = ""
                            customRangesInput = ""
                            showAddTimestampDialog = false
                        }
                    },
                    enabled = customTitleInput.isNotBlank() && parsedSegments.isNotEmpty(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddTimestampDialog = false }) {
                    Text("Cancel")
                }
            }
        )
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

    LaunchedEffect(blurOpacity) {
        sliderOpacity = blurOpacity.toFloat()
    }

    LaunchedEffect(sensitivityPreference) {
        sensitivity = sensitivityPreference
    }

    LaunchedEffect(blurIntensityPreference) {
        blurIntensity = blurIntensityPreference
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Blurring, video guard, and app updates",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(16.dp))

        // Gender Filter
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.GENDER, sectionOffsets)
        ) {
            Text(
                text = "Gender filter",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Choose which detected people are covered when sensitive content appears.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingsRadioOption(
                label = "None",
                description = "Screen blurring is off",
                selected = selectedGender == GenderFilter.NONE,
                onClick = { selectGender(GenderFilter.NONE) }
            )

            SettingsRadioOption(
                label = "Male only",
                description = "Cover full male body on sensitive content",
                selected = selectedGender == GenderFilter.MALE_ONLY,
                onClick = { selectGender(GenderFilter.MALE_ONLY) }
            )

            SettingsRadioOption(
                label = "Female only",
                description = "Cover full female body on sensitive content",
                selected = selectedGender == GenderFilter.FEMALE_ONLY,
                onClick = { selectGender(GenderFilter.FEMALE_ONLY) }
            )

            SettingsRadioOption(
                label = "Both",
                description = "Cover full body on sensitive content for both genders",
                selected = selectedGender == GenderFilter.BOTH,
                onClick = { selectGender(GenderFilter.BOTH) }
            )

            if (tamperEnabled && selectedGender != GenderFilter.NONE) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Changing the selected gender requires your unlock method.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Blur Faces
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.FACE, sectionOffsets)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .toggleable(
                        value = blurFaces,
                        onValueChange = { checked ->
                            if (!checked) {
                                runGatedIfProtected("Disable Face Blurring") {
                                    coroutineScope.launch { preferencesManager.setBlurFaces(false) }
                                }
                            } else {
                                coroutineScope.launch { preferencesManager.setBlurFaces(true) }
                            }
                        },
                        role = Role.Switch
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Blur faces",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (blurFaces) {
                            "Covers faces of the selected gender in addition to body coverage."
                        } else {
                            "Leaves faces visible and covers only sensitive body areas."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = blurFaces, onCheckedChange = null)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Video & Audio Guard
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.INTIMATE_GUARD, sectionOffsets)
        ) {
            Text(
                text = "Video & audio guard",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Covers the screen and skips or exits when an intimate scene is detected.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            SettingsSwitchRow(
                title = "Skip intimate scenes",
                subtitle = "Covers screen first, then skips forward, swipes past reels, or navigates back",
                checked = intimateGuardEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Intimate Video Guard") {
                            coroutineScope.launch { preferencesManager.setIntimateGuardEnabled(false) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setIntimateGuardEnabled(true) }
                    }
                }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsSwitchRow(
                title = "Block severe nudity titles",
                subtitle = "Blocks movies and shows rated severe for nudity across players and browsers",
                checked = severeNudityBlockerEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Severe Nudity Blocker") {
                            coroutineScope.launch { preferencesManager.setSevereNudityBlockerEnabled(false) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setSevereNudityBlockerEnabled(true) }
                    }
                }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsSwitchRow(
                title = "Auto audio capture",
                subtitle = "Starts playback audio scanning on movie players and stops when you leave",
                checked = autoMovieCastEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Auto Audio Capture") {
                            coroutineScope.launch { preferencesManager.setAutoMovieAudioCastEnabled(false) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setAutoMovieAudioCastEnabled(true) }
                    }
                }
            )

            HorizontalDivider(color = ext.cardBorder)

            SettingsSwitchRow(
                title = "Audio detection",
                subtitle = "Scans device playback audio using screen cast permission",
                checked = intimateAudioEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Playback Audio Detection") {
                            coroutineScope.launch { preferencesManager.setIntimateAudioEnabled(false) }
                            SaveGazeAccessibilityService.stopScreenCastIfOptional()
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setIntimateAudioEnabled(true) }
                        if (!hasAudioPermission || !hasMediaProjection) {
                            onRequestAudioPermissions()
                        }
                    }
                }
            )

            if (intimateGuardEnabled && intimateAudioEnabled && (!hasAudioPermission || !hasMediaProjection)) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onRequestAudioPermissions,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Allow audio and screen capture")
                }
            }

            HorizontalDivider(color = ext.cardBorder)

            SettingsSwitchRow(
                title = "Timestamp skip",
                subtitle = "Skips known timestamps automatically and falls back to on-device detection",
                checked = communitySkipEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Timestamp Skip") {
                            coroutineScope.launch { preferencesManager.setCommunitySkipEnabled(false) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setCommunitySkipEnabled(true) }
                    }
                }
            )

            if (communitySkipEnabled) {
                Spacer(modifier = Modifier.height(8.dp))
                if (isMediaSyncEnabled) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(color = ext.positive)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Notification access enabled for player sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.positive
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Allow notification access")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Custom timestamps (${customSkipEntries.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (customSkipEntries.isEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "No custom timestamps saved.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    customSkipEntries.forEach { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.displayTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                val summary = entry.segments.joinToString(", ") {
                                    "${CommunitySkipRules.formatMs(it.startMs)}-${CommunitySkipRules.formatMs(it.endMs)}"
                                }
                                Text(
                                    text = summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                onClick = {
                                    runGatedIfProtected("Remove Timestamp (${entry.displayTitle})") {
                                        coroutineScope.launch { preferencesManager.removeCustomSkipEntry(entry.key) }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Delete timestamp",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showAddTimestampDialog = true },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Add timestamps")
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "When a scene is detected",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            IntimateActionMode.entries.forEach { mode ->
                SettingsRadioOption(
                    label = mode.displayName,
                    description = mode.description,
                    selected = intimateActionMode == mode,
                    onClick = {
                        coroutineScope.launch { preferencesManager.setIntimateActionMode(mode) }
                    }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "DRM apps",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            DrmAppPolicy.entries.forEach { policy ->
                SettingsRadioOption(
                    label = policy.displayName,
                    description = policy.description,
                    selected = drmAppPolicy == policy,
                    onClick = {
                        if (drmAppPolicy == DrmAppPolicy.AUTO_BLOCK && policy != DrmAppPolicy.AUTO_BLOCK) {
                            runGatedIfProtected("Change DRM App Policy") {
                                coroutineScope.launch { preferencesManager.setDrmAppPolicy(policy) }
                            }
                        } else {
                            coroutineScope.launch { preferencesManager.setDrmAppPolicy(policy) }
                        }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Uninstall Lock
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.UNINSTALL_PROTECTION, sectionOffsets)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .toggleable(
                        value = tamperEnabled,
                        onValueChange = { wantOn ->
                            if (wantOn) {
                                showEnableTamperConfirm = true
                            } else {
                                pendingChallengeTitle = "Disable Uninstall Protection"
                                pendingChallengeAction = {
                                    coroutineScope.launch {
                                        preferencesManager.grantTemporaryTamperUnlock(90_000L)
                                        preferencesManager.setTamperGuardEnabled(false)
                                        DeviceAdminHelper.disable(context)
                                    }
                                }
                            }
                        },
                        role = Role.Switch
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Uninstall lock",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (tamperEnabled) {
                            "Active. Disabling toggles, changing selected gender, editing lists, or uninstalling requires your unlock method. Updates stay allowed."
                        } else {
                            "Off. All settings and lists can be changed freely."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(checked = tamperEnabled, onCheckedChange = null)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Detection Sensitivity
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.SENSITIVITY, sectionOffsets)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Detection sensitivity",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = String.format(Locale.getDefault(), "%.2f", sensitivity),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Lower values catch more borderline content; higher values require stronger confidence.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            Slider(
                value = sensitivity,
                onValueChange = { sensitivity = it },
                onValueChangeFinished = {
                    if (sensitivity > sensitivityPreference && tamperEnabled) {
                        val target = sensitivity
                        sensitivity = sensitivityPreference
                        runGatedIfProtected("Loosen Detection Sensitivity") {
                            sensitivity = target
                            coroutineScope.launch { preferencesManager.setSensitivity(target) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setSensitivity(sensitivity) }
                    }
                },
                valueRange = 0.15f..0.45f,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary
                )
            )

            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "0.15 Sensitive",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "0.45 Strict",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Blur Radius
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.INTENSITY, sectionOffsets)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Blur radius",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "$blurIntensity px",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Slider(
                value = blurIntensity.toFloat(),
                onValueChange = { blurIntensity = it.roundToInt() },
                onValueChangeFinished = {
                    coroutineScope.launch { preferencesManager.setBlurIntensity(blurIntensity) }
                },
                valueRange = 10f..40f,
                steps = 29,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary
                )
            )

            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Light",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "Heavy",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Overlay Style
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.STYLE, sectionOffsets)
        ) {
            Text(
                text = "Overlay style",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(6.dp))

            BlurStyle.entries.forEach { style ->
                SettingsRadioOption(
                    label = style.displayName,
                    description = style.description,
                    selected = blurStyle == style,
                    onClick = {
                        coroutineScope.launch { preferencesManager.setBlurStyle(style) }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Overlay Opacity
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.OPACITY, sectionOffsets)
        ) {
            val displayOpacity = sliderOpacity.roundToInt()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Overlay opacity",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (displayOpacity == 100) "100% · Solid" else "$displayOpacity%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Slider(
                value = sliderOpacity,
                onValueChange = { sliderOpacity = it },
                onValueChangeFinished = {
                    coroutineScope.launch { preferencesManager.setBlurOpacity(sliderOpacity.roundToInt()) }
                },
                valueRange = 50f..100f,
                steps = 9,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary
                )
            )

            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(100 to "100%", 90 to "90%", 75 to "75%", 60 to "60%").forEach { (pct, label) ->
                    OpacityPresetChip(
                        label = label,
                        selected = displayOpacity == pct,
                        onClick = {
                            sliderOpacity = pct.toFloat()
                            coroutineScope.launch { preferencesManager.setBlurOpacity(pct) }
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Updates
        SaveGazeCard(
            modifier = Modifier.registerSettingsSection(SettingsSection.UPDATES, sectionOffsets)
        ) {
            val vName = updateManager.getCurrentVersionName()
            val vCode = updateManager.getCurrentVersionCode()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Updates",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Installed v$vName (build $vCode)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            when (val status = updateStatus) {
                is UpdateStatus.Checking -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Checking for updates...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                is UpdateStatus.UpdateAvailable -> {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = ext.subtleSurface,
                        border = BorderStroke(1.dp, ext.cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Version v${status.info.versionName} available",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = status.info.releaseNotes.take(120).ifBlank { "Bug fixes and stability improvements." },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = { updateManager.startDownload(status.info) },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Download v${status.info.versionName}")
                            }
                        }
                    }
                }

                is UpdateStatus.UpToDate -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = ext.positive,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "SaveGaze is up to date",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                is UpdateStatus.Error -> {
                    Text(
                        text = status.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.destructive
                    )
                }

                else -> {
                    val now = System.currentTimeMillis()
                    if (remindTimestamp > now) {
                        val remainingHours = ((remindTimestamp - now) / (3600 * 1000L)).coerceAtLeast(1L)
                        Text(
                            text = "Update reminder snoozed for about ${remainingHours}h.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (!dismissedVersion.isNullOrBlank()) {
                        Text(
                            text = "Prompt for v$dismissedVersion is muted. You can still check manually.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = { updateManager.checkForUpdates(manual = true) },
                enabled = updateStatus !is UpdateStatus.Checking && updateStatus !is UpdateStatus.Downloading,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (updateStatus is UpdateStatus.Checking) "Checking..." else "Check for updates")
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(8.dp))

            SettingsSwitchRow(
                title = "Check automatically",
                subtitle = "Check for newer releases on launch",
                checked = autoCheckUpdates,
                onCheckedChange = { enabled ->
                    if (!enabled) {
                        runGatedIfProtected("Disable Automatic Update Checks") {
                            coroutineScope.launch { preferencesManager.setAutoCheckUpdates(false) }
                        }
                    } else {
                        coroutineScope.launch { preferencesManager.setAutoCheckUpdates(true) }
                    }
                }
            )

            if (remindTimestamp > 0L || !dismissedVersion.isNullOrBlank()) {
                TextButton(
                    onClick = {
                        updateManager.resetUpdatePreferences()
                        Toast.makeText(context, "Update reminders reset", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("Reset muted updates")
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // About
        SaveGazeCard {
            Text(
                text = "About",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = "SaveGaze",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val vName = updateManager.getCurrentVersionName()
                    val vCode = updateManager.getCurrentVersionCode()
                    Text(
                        text = "Version $vName (build $vCode)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Privacy",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Everything runs on this device. No screen data is uploaded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // How It Works
        SaveGazeCard(padding = 0.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (howItWorksExpanded) "Collapse How it works" else "Expand How it works"
                    ) { howItWorksExpanded = !howItWorksExpanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "How it works",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (howItWorksExpanded) {
                        Icons.Default.KeyboardArrowUp
                    } else {
                        Icons.Default.KeyboardArrowDown
                    },
                    contentDescription = if (howItWorksExpanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(
                visible = howItWorksExpanded,
                enter = expandVertically(),
                exit = shrinkVertically()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                ) {
                    HorizontalDivider(color = ext.cardBorder)
                    Spacer(modifier = Modifier.height(12.dp))

                    HowItWorksStep(
                        number = "1",
                        title = "Screen scanning",
                        description = "Uses Android accessibility to inspect frames on-device."
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    HowItWorksStep(
                        number = "2",
                        title = "Local detection",
                        description = "Identifies sensitive body regions, faces, and intimate video scenes locally."
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    HowItWorksStep(
                        number = "3",
                        title = "Overlay and blocking",
                        description = "Covers detected regions, skips intimate scenes, and blocks listed sites, keywords, and apps."
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    HowItWorksStep(
                        number = "4",
                        title = "Optional lock",
                        description = "Uninstall lock prevents casual changes until verified with your chosen unlock method."
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .toggleable(
                value = checked,
                onValueChange = onCheckedChange,
                role = Role.Switch
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SettingsRadioOption(
    label: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = MaterialTheme.colorScheme.primary
            )
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun OpacityPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val ext = MaterialTheme.saveGazeColors
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else ext.subtleSurface,
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else ext.cardBorder
        ),
        modifier = Modifier
            .defaultMinSize(minHeight = 44.dp, minWidth = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun HowItWorksStep(
    number: String,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = number,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun Modifier.registerSettingsSection(
    section: SettingsSection,
    offsets: MutableMap<SettingsSection, Int>
): Modifier = onGloballyPositioned { coordinates ->
    offsets[section] = coordinates.positionInParent().y.roundToInt()
}
