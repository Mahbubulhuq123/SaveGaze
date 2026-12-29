package com.savegaze.ui.screens

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.savegaze.data.PreferencesManager
import com.savegaze.guard.BlockPChallengeDialog
import com.savegaze.guard.ContentGuardLists
import com.savegaze.guard.ContentGuardRules
import com.savegaze.guard.DeviceAdminHelper
import com.savegaze.guard.EmailOtpConfig
import com.savegaze.guard.EnableUninstallProtectionDialog
import com.savegaze.guard.OtpChallengeDialog
import com.savegaze.guard.OtpDeliveryClient
import com.savegaze.guard.OtpRules
import com.savegaze.guard.OtpSession
import com.savegaze.guard.OtpVerifyResult
import com.savegaze.guard.SaveGazeVpnService
import com.savegaze.guard.SevereNudityRules
import com.savegaze.guard.SevereTitleEntry
import com.savegaze.guard.TelegramOtpConfig
import com.savegaze.guard.UnlockMethod
import com.savegaze.ui.theme.SaveGazeCard
import com.savegaze.ui.theme.SettingsSectionHeader
import com.savegaze.ui.theme.StatusDot
import com.savegaze.ui.theme.ctaButtonColors
import com.savegaze.ui.theme.saveGazeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class InstalledAppItem(
    val label: String,
    val packageName: String
)

@Composable
fun GuardScreen(
    preferencesManager: PreferencesManager,
    onRequestVpnStart: () -> Unit,
    onStopVpn: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val ext = MaterialTheme.saveGazeColors

    val websiteEnabled by preferencesManager.websiteBlockerEnabledFlow.collectAsState(initial = false)
    val keywordEnabled by preferencesManager.keywordBlockerEnabledFlow.collectAsState(initial = false)
    val appEnabled by preferencesManager.appBlockerEnabledFlow.collectAsState(initial = false)
    val tamperEnabled by preferencesManager.tamperGuardEnabledFlow.collectAsState(initial = false)
    val blockAdbWhenProtected by preferencesManager.blockAdbWhenProtectedFlow.collectAsState(initial = false)
    val lockoutEnabled by preferencesManager.crossBlockLockoutEnabledFlow.collectAsState(initial = false)
    val socialBlocked by preferencesManager.blockSocialDistractionsFlow.collectAsState(initial = false)
    val severeNudityEnabled by preferencesManager.severeNudityBlockerEnabledFlow.collectAsState(initial = false)
    val blockedSevereTitles by preferencesManager.blockedSevereTitlesFlow.collectAsState(initial = emptyList())
    val customKeywords by preferencesManager.customKeywordsFlow.collectAsState(initial = emptySet())
    val customWebsites by preferencesManager.customWebsitesFlow.collectAsState(initial = emptySet())
    val blockedApps by preferencesManager.blockedAppsFlow.collectAsState(initial = emptySet())
    val masterHash by preferencesManager.masterPasswordHashFlow.collectAsState(initial = null)
    val unlockMethod by preferencesManager.unlockMethodFlow.collectAsState(initial = UnlockMethod.PASSWORD_AND_SENTENCE)
    val emailOtpConfig by preferencesManager.emailOtpConfigFlow.collectAsState(initial = EmailOtpConfig())
    val telegramOtpConfig by preferencesManager.telegramOtpConfigFlow.collectAsState(initial = TelegramOtpConfig())
    val recentBlocks by preferencesManager.recentBlockCountFlow.collectAsState(initial = 0)
    val totalBlocks by preferencesManager.totalBlockedCountFlow.collectAsState(initial = 0)
    val vpnRunning by SaveGazeVpnService.isRunningFlow.collectAsState()

    var adminActive by remember { mutableStateOf(DeviceAdminHelper.isActive(context)) }
    var isDeviceOwner by remember { mutableStateOf(DeviceAdminHelper.isDeviceOwner(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                adminActive = DeviceAdminHelper.isActive(context)
                isDeviceOwner = DeviceAdminHelper.isDeviceOwner(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var challengeTitle by remember { mutableStateOf<String?>(null) }
    var challengeAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showEnableTamperConfirm by remember { mutableStateOf(false) }
    var showDeviceOwnerGuide by remember { mutableStateOf(false) }

    // Current-email verification gate (required whenever changing or removing a verified email)
    var pendingEmailCurrentCheck by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingEmailCheckTitle by remember { mutableStateOf("Change Verified Email") }

    if (showEnableTamperConfirm) {
        EnableUninstallProtectionDialog(
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onConfirm = {
                showEnableTamperConfirm = false
                scope.launch {
                    preferencesManager.setTamperGuardEnabled(true)
                    if (DeviceAdminHelper.isDeviceOwner(context)) {
                        DeviceAdminHelper.syncDeviceOwnerPolicies(context, true, blockAdbWhenProtected)
                    } else {
                        DeviceAdminHelper.requestEnable(context)
                    }
                }
            },
            onDismiss = { showEnableTamperConfirm = false }
        )
    }

    if (showDeviceOwnerGuide) {
        AlertDialog(
            onDismissRequest = { showDeviceOwnerGuide = false },
            containerColor = ext.cardSurface,
            title = { Text("Safe Mode & ADB lock setup", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    "Standard Device Admin blocks direct uninstall and power-menu Safe Mode, but Android allows " +
                        "hardware Safe Mode boot and 'adb uninstall' unless SaveGaze is set as Device Owner.\n\n" +
                        "One-time setup (Android allows only one Device Owner per device):\n" +
                        "1. Temporarily remove Google/Samsung accounts and disable Secure Folder.\n" +
                        "2. Connect to PC and run:\n${DeviceAdminHelper.DEVICE_OWNER_ADB_COMMAND}\n" +
                        "3. Sign back into your accounts.\n\n" +
                        "Once active, OS-level Safe Mode boot and ADB uninstall stay blocked while in-app updates keep working."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(DeviceAdminHelper.DEVICE_OWNER_ADB_COMMAND))
                        Toast.makeText(context, "ADB command copied", Toast.LENGTH_SHORT).show()
                        showDeviceOwnerGuide = false
                    }
                ) {
                    Text("Copy command")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeviceOwnerGuide = false }) {
                    Text("Close")
                }
            }
        )
    }

    fun requireChallenge(title: String, action: () -> Unit) {
        challengeTitle = title
        challengeAction = action
    }

    fun runGatedIfProtected(title: String, action: () -> Unit) {
        if (tamperEnabled) {
            requireChallenge(title, action)
        } else {
            action()
        }
    }

    challengeTitle?.let { title ->
        BlockPChallengeDialog(
            actionTitle = title,
            storedPasswordHash = masterHash,
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onSuccess = {
                challengeTitle = null
                val act = challengeAction
                challengeAction = null
                act?.invoke()
            },
            onDismiss = {
                challengeTitle = null
                challengeAction = null
            }
        )
    }

    pendingEmailCurrentCheck?.let { onVerifiedCurrent ->
        OtpChallengeDialog(
            actionTitle = pendingEmailCheckTitle,
            unlockMethod = UnlockMethod.EMAIL_OTP,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onSuccess = {
                pendingEmailCurrentCheck = null
                onVerifiedCurrent()
            },
            onDismiss = {
                pendingEmailCurrentCheck = null
            }
        )
    }

    var newKeyword by remember { mutableStateOf("") }
    var newWebsite by remember { mutableStateOf("") }
    var newSevereTitle by remember { mutableStateOf("") }
    var showAppPicker by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }

    // Email code state
    var editingEmail by remember { mutableStateOf(false) }
    var recipientEmailInput by remember { mutableStateOf("") }
    var emailSetupTarget by remember { mutableStateOf("") }
    var emailSetupSession by remember { mutableStateOf<OtpSession?>(null) }
    var emailSetupCodeInput by remember { mutableStateOf("") }
    var sendingEmailSetup by remember { mutableStateOf(false) }
    var emailSetupError by remember { mutableStateOf<String?>(null) }

    // Telegram code state
    var pendingPairCode by remember { mutableStateOf<String?>(null) }
    var pendingInviteUrl by remember { mutableStateOf<String?>(null) }
    var pendingTelegramDraft by remember { mutableStateOf<TelegramOtpConfig?>(null) }
    var telegramSetupSession by remember { mutableStateOf<OtpSession?>(null) }
    var telegramSetupCodeInput by remember { mutableStateOf("") }
    var startingTelegramPair by remember { mutableStateOf(false) }
    var checkingTelegramPair by remember { mutableStateOf(false) }
    var testingTelegramOtp by remember { mutableStateOf(false) }
    var telegramSetupStatus by remember { mutableStateOf<String?>(null) }
    var telegramSetupError by remember { mutableStateOf<String?>(null) }

    fun sendNewEmailSetupCode(targetEmail: String) {
        val code = OtpRules.generateOtpCode()
        sendingEmailSetup = true
        emailSetupError = null
        scope.launch {
            val res = OtpDeliveryClient.sendEmailOtp(
                recipientEmail = targetEmail,
                code = code,
                actionTitle = "Verify Email Setup",
                isSetup = true
            )
            sendingEmailSetup = false
            if (res.isSuccess) {
                emailSetupTarget = targetEmail
                emailSetupSession = OtpRules.createSession(code)
                emailSetupCodeInput = ""
                Toast.makeText(
                    context,
                    "Code sent to ${OtpRules.maskEmail(targetEmail)}. Check inbox or spam",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                emailSetupError = res.exceptionOrNull()?.message ?: "Could not send verification code"
            }
        }
    }

    fun startTelegramConnect() {
        startingTelegramPair = true
        telegramSetupError = null
        telegramSetupStatus = "Creating connect link..."
        scope.launch {
            val res = OtpDeliveryClient.startTelegramPairing()
            startingTelegramPair = false
            if (res.isFailure) {
                telegramSetupStatus = null
                telegramSetupError = res.exceptionOrNull()?.message ?: "Could not start Telegram pairing"
                return@launch
            }
            val pair = res.getOrThrow()
            pendingPairCode = pair.pairCode
            pendingInviteUrl = pair.inviteUrl
            pendingTelegramDraft = null
            telegramSetupSession = null
            telegramSetupCodeInput = ""
            telegramSetupStatus = "Tap Start in @${pair.botUsername} or send ${pair.pairCode}, then tap Check status"
            val directUri = Uri.parse("tg://resolve?domain=${pair.botUsername}&start=${pair.pairCode}")
            val opened = runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, directUri))
                true
            }.getOrElse {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pair.inviteUrl)))
                    true
                }.getOrDefault(false)
            }
            if (!opened) {
                clipboard.setText(AnnotatedString(pair.inviteUrl))
                Toast.makeText(
                    context,
                    "Link copied. Open it in Telegram and tap Start",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun sendTelegramSetupCode(draft: TelegramOtpConfig) {
        val code = OtpRules.generateOtpCode()
        checkingTelegramPair = true
        telegramSetupError = null
        telegramSetupStatus = "Sending code to ${draft.displayLabel()}..."
        scope.launch {
            val res = OtpDeliveryClient.sendTelegramOtp(
                config = draft,
                code = code,
                actionTitle = "Verify Telegram Setup",
                isSetup = true
            )
            checkingTelegramPair = false
            if (res.isSuccess) {
                telegramSetupSession = OtpRules.createSession(code)
                telegramSetupCodeInput = ""
                telegramSetupStatus = "Code sent to ${draft.displayLabel()}. Enter it below"
            } else {
                telegramSetupStatus = null
                telegramSetupError = res.exceptionOrNull()?.message ?: "Could not send Telegram code"
            }
        }
    }

    fun checkTelegramConnected() {
        val code = pendingPairCode ?: return
        if (checkingTelegramPair) return
        checkingTelegramPair = true
        telegramSetupError = null
        telegramSetupStatus = "Checking Telegram connection..."
        scope.launch {
            val res = OtpDeliveryClient.checkTelegramPairStatus(code)
            checkingTelegramPair = false
            if (res.isFailure) {
                telegramSetupStatus = null
                telegramSetupError = res.exceptionOrNull()?.message ?: "Could not check Telegram status"
                return@launch
            }
            val status = res.getOrNull()
            if (status == null || !status.paired) {
                telegramSetupStatus = "Not connected yet — open @SaveGaze_Bot, tap Start or send $code, then check again"
                return@launch
            }
            val draft = TelegramOtpConfig(
                chatId = status.chatId,
                partnerToken = status.partnerToken,
                displayName = status.displayName,
                username = status.username
            )
            pendingTelegramDraft = draft
            sendTelegramSetupCode(draft)
        }
    }

    val latestPendingPairCode by rememberUpdatedState(pendingPairCode)
    val latestPendingTelegramDraft by rememberUpdatedState(pendingTelegramDraft)
    val latestCheckingTelegramPair by rememberUpdatedState(checkingTelegramPair)
    val latestCheckTelegramConnected by rememberUpdatedState(::checkTelegramConnected)
    var awaitingReturnFromTelegram by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (latestPendingPairCode != null && latestPendingTelegramDraft == null) {
                        awaitingReturnFromTelegram = true
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (awaitingReturnFromTelegram) {
                        awaitingReturnFromTelegram = false
                        if (latestPendingPairCode != null && latestPendingTelegramDraft == null && !latestCheckingTelegramPair) {
                            latestCheckTelegramConnected()
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showAppPicker) {
        AppPickerDialog(
            currentlyBlocked = blockedApps,
            onToggleApp = { pkg, currentlyAdded ->
                if (currentlyAdded) {
                    if (tamperEnabled) showAppPicker = false
                    runGatedIfProtected("Unblock App ($pkg)") {
                        scope.launch { preferencesManager.removeBlockedApp(pkg) }
                    }
                } else {
                    scope.launch { preferencesManager.addBlockedApp(pkg) }
                }
            },
            onDismiss = { showAppPicker = false }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Text(
            text = "Guard",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )

        // 1. DNS filter
        SettingsSectionHeader(title = "DNS filter")
        SaveGazeCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusDot(color = if (vpnRunning) ext.positive else MaterialTheme.colorScheme.outline)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = if (vpnRunning) "Active" else "Off",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Recent $recentBlocks / ${ContentGuardRules.CROSS_BLOCK_LIMIT} · Total $totalBlocks",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                if (vpnRunning) {
                    OutlinedButton(
                        onClick = { runGatedIfProtected("Stop DNS Filter") { onStopVpn() } },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Stop")
                    }
                } else {
                    Button(
                        onClick = onRequestVpnStart,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Outlined.VpnKey, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Start")
                    }
                }
            }
        }

        // 2. Filters
        SettingsSectionHeader(title = "Filters")
        SaveGazeCard {
            GuardToggleRow(
                title = "Websites",
                subtitle = "${ContentGuardLists.DEFAULT_ADULT_DOMAINS.size}+ built-in domains and your list",
                checked = websiteEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Website Filter") {
                            scope.launch { preferencesManager.setWebsiteBlockerEnabled(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setWebsiteBlockerEnabled(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "Keywords",
                subtitle = "${ContentGuardLists.DEFAULT_KEYWORDS.size}+ built-in keywords and your list",
                checked = keywordEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Keyword Filter") {
                            scope.launch { preferencesManager.setKeywordBlockerEnabled(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setKeywordBlockerEnabled(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "Apps",
                subtitle = "Blocks selected apps on launch (${blockedApps.size} selected)",
                checked = appEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable App Filter") {
                            scope.launch { preferencesManager.setAppBlockerEnabled(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setAppBlockerEnabled(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "5-strike lockout",
                subtitle = "Locks screen for 5 minutes after 5 blocked attempts in 10 minutes",
                checked = lockoutEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Auto-Lockout") {
                            scope.launch { preferencesManager.setCrossBlockLockoutEnabled(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setCrossBlockLockoutEnabled(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "Severe nudity titles",
                subtitle = "${SevereNudityRules.DEFAULT_SEVERE_NUDITY_TITLES.size}+ built-in titles plus live movie ratings check",
                checked = severeNudityEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Disable Severe Nudity Blocker") {
                            scope.launch { preferencesManager.setSevereNudityBlockerEnabled(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setSevereNudityBlockerEnabled(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "Social media sites",
                subtitle = "Adds Instagram, TikTok, Facebook, Reddit, X, and Telegram",
                checked = socialBlocked,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        runGatedIfProtected("Unblock Social Sites") {
                            scope.launch { preferencesManager.setBlockSocialDistractions(false) }
                        }
                    } else {
                        scope.launch { preferencesManager.setBlockSocialDistractions(true) }
                    }
                }
            )
            HorizontalDivider(color = ext.cardBorder)

            GuardToggleRow(
                title = "Uninstall lock",
                subtitle = "Locks disabling filters, changing gender, editing lists, and uninstalling",
                checked = tamperEnabled,
                onCheckedChange = { wantOn ->
                    if (!wantOn) {
                        requireChallenge("Disable Uninstall Lock") {
                            scope.launch {
                                preferencesManager.grantTemporaryTamperUnlock(90_000L)
                                preferencesManager.setTamperGuardEnabled(false)
                                DeviceAdminHelper.disable(context)
                                adminActive = DeviceAdminHelper.isActive(context)
                                isDeviceOwner = DeviceAdminHelper.isDeviceOwner(context)
                            }
                        }
                    } else {
                        showEnableTamperConfirm = true
                    }
                }
            )
        }

        // 3. Uninstall lock & unlock method
        SettingsSectionHeader(title = "Uninstall lock & verification")
        SaveGazeCard {
            Text(
                text = if (isDeviceOwner) "Device owner · Active" else "Device admin",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = when {
                    isDeviceOwner && tamperEnabled ->
                        "OS-level lock active — Safe Mode boot and ADB uninstall are blocked (updates still work)"
                    isDeviceOwner ->
                        "Ready — turn on Uninstall lock above to lock Safe Mode boot and ADB uninstall"
                    adminActive ->
                        "Blocks direct uninstall, adb uninstall, and power-menu Safe Mode. Activate Device Owner for OS-level Safe Mode & ADB lock."
                    else ->
                        "Enable device admin to prevent uninstalling SaveGaze"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (isDeviceOwner) {
                Spacer(modifier = Modifier.height(6.dp))
                GuardToggleRow(
                    title = "Block USB debugging (ADB)",
                    subtitle = "Turns off ADB completely while Uninstall lock is on (in-app updates still work)",
                    checked = blockAdbWhenProtected,
                    onCheckedChange = { wantOn ->
                        val apply: () -> Unit = {
                            scope.launch {
                                preferencesManager.setBlockAdbWhenProtected(wantOn)
                                DeviceAdminHelper.syncDeviceOwnerPolicies(context, tamperEnabled, wantOn)
                            }
                        }
                        if (!wantOn && tamperEnabled) {
                            runGatedIfProtected("Allow USB Debugging (ADB)", apply)
                        } else {
                            apply()
                        }
                    }
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isDeviceOwner) {
                    OutlinedButton(
                        onClick = {
                            requireChallenge("Remove Device Owner") {
                                scope.launch {
                                    preferencesManager.grantTemporaryTamperUnlock(90_000L)
                                    preferencesManager.setTamperGuardEnabled(false)
                                    val cleared = DeviceAdminHelper.clearDeviceOwner(context)
                                    adminActive = DeviceAdminHelper.isActive(context)
                                    isDeviceOwner = DeviceAdminHelper.isDeviceOwner(context)
                                    val msg = if (cleared) {
                                        "Device owner removed. Settings unlocked for 90s"
                                    } else {
                                        "Could not remove device owner"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Remove device owner")
                    }
                } else if (!adminActive) {
                    Button(
                        onClick = { DeviceAdminHelper.requestEnable(context) },
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Outlined.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Enable admin")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            requireChallenge("Deactivate Device Admin") {
                                scope.launch {
                                    preferencesManager.grantTemporaryTamperUnlock(90_000L)
                                    preferencesManager.setTamperGuardEnabled(false)
                                    DeviceAdminHelper.disable(context)
                                    adminActive = DeviceAdminHelper.isActive(context)
                                    isDeviceOwner = DeviceAdminHelper.isDeviceOwner(context)
                                    Toast.makeText(context, "Device admin removed. Settings unlocked for 90s", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Deactivate admin")
                    }
                }

                OutlinedButton(
                    onClick = {
                        requireChallenge("Unlock Android Settings (60s)") {
                            scope.launch {
                                preferencesManager.grantTemporaryTamperUnlock(60_000L)
                                Toast.makeText(context, "Settings unlocked for 60 seconds", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Unlock settings")
                }
            }
            if (!isDeviceOwner) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showDeviceOwnerGuide = true },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Safe Mode & ADB lock setup")
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "Unlock method",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))

            UnlockMethod.entries.forEach { method ->
                val selected = unlockMethod == method
                val ready = when (method) {
                    UnlockMethod.PASSWORD_AND_SENTENCE -> true
                    UnlockMethod.EMAIL_OTP -> emailOtpConfig.isValid
                    UnlockMethod.TELEGRAM_OTP -> telegramOtpConfig.isValid
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .selectable(
                            selected = selected,
                            onClick = {
                                if (selected) return@selectable
                                if (!ready) {
                                    val msg = if (method == UnlockMethod.EMAIL_OTP) {
                                        "Verify an email address below first"
                                    } else {
                                        "Connect Telegram below first"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    return@selectable
                                }
                                runGatedIfProtected("Switch Unlock Method to ${method.displayName}") {
                                    scope.launch {
                                        preferencesManager.setUnlockMethod(method)
                                        Toast.makeText(context, "Unlock method set to ${method.displayName}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            role = Role.RadioButton
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = method.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = when {
                                method == UnlockMethod.EMAIL_OTP && !ready -> "Verify an email address below"
                                method == UnlockMethod.EMAIL_OTP -> "Sends code to ${emailOtpConfig.maskedRecipient()}"
                                method == UnlockMethod.TELEGRAM_OTP && !ready -> "Connect Telegram below"
                                method == UnlockMethod.TELEGRAM_OTP -> "Sends code to ${telegramOtpConfig.displayLabel()}"
                                else -> method.description
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(12.dp))

            // Master password
            Text(
                text = if (masterHash.isNullOrBlank()) "Master password (optional)" else "Master password set",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newPassword,
                    onValueChange = { newPassword = it },
                    label = { Text("New password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    enabled = newPassword.isNotBlank(),
                    colors = ctaButtonColors(),
                    shape = RoundedCornerShape(8.dp),
                    onClick = {
                        val pw = newPassword.trim()
                        if (masterHash.isNullOrBlank()) {
                            scope.launch {
                                preferencesManager.setMasterPassword(pw)
                                newPassword = ""
                                Toast.makeText(context, "Master password saved", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            requireChallenge("Change Master Password") {
                                scope.launch {
                                    preferencesManager.setMasterPassword(pw)
                                    newPassword = ""
                                    Toast.makeText(context, "Master password updated", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                ) {
                    Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Save")
                }
            }
            if (!masterHash.isNullOrBlank()) {
                TextButton(
                    onClick = {
                        requireChallenge("Remove Master Password") {
                            scope.launch {
                                preferencesManager.setMasterPassword("")
                                Toast.makeText(context, "Master password removed", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) {
                    Text("Remove password")
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(12.dp))

            // Email code
            Text(
                text = if (emailOtpConfig.isValid) "Email code · Verified" else "Email code",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (emailOtpConfig.isValid) {
                    "Verified: ${emailOtpConfig.maskedRecipient()}. Changing or removing requires a code sent to this address."
                } else {
                    "Receive 6-digit unlock codes by email"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (emailOtpConfig.isValid && !editingEmail) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            editingEmail = true
                            recipientEmailInput = ""
                            emailSetupSession = null
                            emailSetupCodeInput = ""
                            emailSetupError = null
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Change email")
                    }
                    TextButton(
                        onClick = {
                            val removeAction = {
                                scope.launch {
                                    preferencesManager.clearEmailOtpConfig()
                                    editingEmail = false
                                    recipientEmailInput = ""
                                    emailSetupTarget = ""
                                    emailSetupSession = null
                                    emailSetupCodeInput = ""
                                    emailSetupError = null
                                    Toast.makeText(context, "Email removed", Toast.LENGTH_SHORT).show()
                                }
                                Unit
                            }
                            if (tamperEnabled && unlockMethod != UnlockMethod.EMAIL_OTP) {
                                requireChallenge("Remove Verified Email") {
                                    pendingEmailCheckTitle = "Remove Verified Email"
                                    pendingEmailCurrentCheck = { removeAction() }
                                }
                            } else {
                                pendingEmailCheckTitle = "Remove Verified Email"
                                pendingEmailCurrentCheck = { removeAction() }
                            }
                        }
                    ) {
                        Text("Remove")
                    }
                }
            } else {
                OutlinedTextField(
                    value = recipientEmailInput,
                    onValueChange = {
                        recipientEmailInput = it
                        emailSetupError = null
                        if (it.trim() != emailSetupTarget) {
                            emailSetupSession = null
                        }
                    },
                    label = { Text(if (emailOtpConfig.isValid) "New email address" else "Email address") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val cleanInput = recipientEmailInput.trim()
                    val sameAsVerified = emailOtpConfig.isValid &&
                        cleanInput.equals(emailOtpConfig.recipientEmail.trim(), ignoreCase = true)
                    Button(
                        enabled = OtpRules.isValidEmail(cleanInput) && !sendingEmailSetup && !sameAsVerified,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp),
                        onClick = {
                            emailSetupError = null
                            if (OtpRules.requiresCurrentEmailVerification(emailOtpConfig, cleanInput)) {
                                pendingEmailCheckTitle = "Change Verified Email"
                                pendingEmailCurrentCheck = { sendNewEmailSetupCode(cleanInput) }
                            } else {
                                sendNewEmailSetupCode(cleanInput)
                            }
                        }
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (sendingEmailSetup) "Sending..." else "Send code")
                    }
                    if (emailOtpConfig.isValid) {
                        TextButton(
                            onClick = {
                                editingEmail = false
                                emailSetupSession = null
                                emailSetupCodeInput = ""
                                emailSetupError = null
                            }
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            }

            if (emailSetupSession != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = emailSetupCodeInput,
                        onValueChange = { incoming ->
                            emailSetupCodeInput = incoming.filter(Char::isDigit).take(OtpRules.OTP_LENGTH)
                            emailSetupError = null
                        },
                        label = { Text("6-digit code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = emailSetupCodeInput.length == OtpRules.OTP_LENGTH,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp),
                        onClick = {
                            val (res, updated) = OtpRules.verify(emailSetupCodeInput, emailSetupSession)
                            emailSetupSession = updated
                            when (res) {
                                OtpVerifyResult.VALID -> {
                                    val verifiedConfig = EmailOtpConfig(recipientEmail = emailSetupTarget, verified = true)
                                    val saveAction = {
                                        scope.launch {
                                            preferencesManager.setEmailOtpConfig(verifiedConfig)
                                            editingEmail = false
                                            emailSetupSession = null
                                            emailSetupCodeInput = ""
                                            emailSetupError = null
                                            Toast.makeText(context, "Email verified and saved", Toast.LENGTH_SHORT).show()
                                        }
                                        Unit
                                    }
                                    if (tamperEnabled && emailOtpConfig.isValid && unlockMethod != UnlockMethod.EMAIL_OTP) {
                                        requireChallenge("Update Verified Email") { saveAction() }
                                    } else {
                                        saveAction()
                                    }
                                }
                                OtpVerifyResult.INVALID -> {
                                    emailSetupError = "Incorrect code"
                                }
                                OtpVerifyResult.EXPIRED -> {
                                    emailSetupError = "Code expired. Request a new code"
                                }
                                OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                    emailSetupSession = null
                                    emailSetupError = "Too many attempts. Request a new code"
                                }
                                OtpVerifyResult.NOT_SENT -> {
                                    emailSetupError = "Send a code first"
                                }
                            }
                        }
                    ) {
                        Text("Verify")
                    }
                }
            }
            if (emailSetupError != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = emailSetupError!!,
                    style = MaterialTheme.typography.labelMedium,
                    color = ext.destructive
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(12.dp))

            // Telegram code (single primary action at any state — never stacked filled buttons)
            Text(
                text = if (telegramOtpConfig.isValid) "Telegram code · Connected" else "Telegram code",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (telegramOtpConfig.isValid) {
                    "Connected to ${telegramOtpConfig.displayLabel()}"
                } else {
                    "Receive 6-digit unlock codes from @SaveGaze_Bot"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (pendingPairCode != null && pendingTelegramDraft == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !checkingTelegramPair,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp),
                        onClick = { checkTelegramConnected() }
                    ) {
                        Text(if (checkingTelegramPair) "Checking..." else "Check status")
                    }
                    if (!pendingInviteUrl.isNullOrBlank()) {
                        OutlinedButton(
                            shape = RoundedCornerShape(8.dp),
                            onClick = {
                                clipboard.setText(AnnotatedString(pendingInviteUrl!!))
                                Toast.makeText(context, "Invite link copied", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("Copy link")
                        }
                    }
                    TextButton(
                        enabled = !startingTelegramPair && !checkingTelegramPair,
                        onClick = { startTelegramConnect() }
                    ) {
                        Text("Retry")
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (telegramOtpConfig.isValid) {
                        OutlinedButton(
                            enabled = !startingTelegramPair && !checkingTelegramPair,
                            shape = RoundedCornerShape(8.dp),
                            onClick = { startTelegramConnect() }
                        ) {
                            Text(if (startingTelegramPair) "Connecting..." else "Reconnect")
                        }
                        OutlinedButton(
                            enabled = !testingTelegramOtp,
                            shape = RoundedCornerShape(8.dp),
                            onClick = {
                                testingTelegramOtp = true
                                scope.launch {
                                    val code = OtpRules.generateOtpCode()
                                    val res = OtpDeliveryClient.sendTelegramOtp(
                                        config = telegramOtpConfig,
                                        code = code,
                                        actionTitle = "Test Telegram Setup",
                                        isSetup = true
                                    )
                                    testingTelegramOtp = false
                                    val msg = if (res.isSuccess) {
                                        "Test code sent to ${telegramOtpConfig.displayLabel()}"
                                    } else {
                                        res.exceptionOrNull()?.message ?: "Could not send test code"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        ) {
                            Text(if (testingTelegramOtp) "Sending..." else "Send test")
                        }
                    } else {
                        Button(
                            enabled = !startingTelegramPair && !checkingTelegramPair,
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp),
                            onClick = { startTelegramConnect() }
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (startingTelegramPair) "Connecting..." else "Connect Telegram")
                        }
                    }
                }
            }

            if (telegramOtpConfig.isValid) {
                TextButton(
                    onClick = {
                        val disconnectAction = {
                            scope.launch {
                                preferencesManager.clearTelegramOtpConfig()
                                pendingPairCode = null
                                pendingInviteUrl = null
                                pendingTelegramDraft = null
                                telegramSetupSession = null
                                telegramSetupStatus = null
                                Toast.makeText(context, "Telegram disconnected", Toast.LENGTH_SHORT).show()
                            }
                            Unit
                        }
                        if (tamperEnabled) {
                            requireChallenge("Disconnect Telegram") { disconnectAction() }
                        } else {
                            disconnectAction()
                        }
                    }
                ) {
                    Text("Disconnect")
                }
            }

            if (pendingTelegramDraft != null && telegramSetupSession != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = telegramSetupCodeInput,
                        onValueChange = { incoming ->
                            telegramSetupCodeInput = incoming.filter(Char::isDigit).take(OtpRules.OTP_LENGTH)
                            telegramSetupError = null
                        },
                        label = { Text("6-digit code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = telegramSetupCodeInput.length == OtpRules.OTP_LENGTH,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp),
                        onClick = {
                            val (res, updated) = OtpRules.verify(telegramSetupCodeInput, telegramSetupSession)
                            telegramSetupSession = updated
                            when (res) {
                                OtpVerifyResult.VALID -> {
                                    val verifiedTg = pendingTelegramDraft!!
                                    val saveAction = {
                                        scope.launch {
                                            preferencesManager.setTelegramOtpConfig(verifiedTg)
                                            pendingPairCode = null
                                            pendingInviteUrl = null
                                            pendingTelegramDraft = null
                                            telegramSetupCodeInput = ""
                                            telegramSetupStatus = null
                                            telegramSetupError = null
                                            Toast.makeText(context, "Telegram connected", Toast.LENGTH_SHORT).show()
                                        }
                                        Unit
                                    }
                                    if (tamperEnabled && telegramOtpConfig.isValid) {
                                        requireChallenge("Update Telegram") { saveAction() }
                                    } else {
                                        saveAction()
                                    }
                                }
                                OtpVerifyResult.INVALID -> {
                                    telegramSetupError = "Incorrect code"
                                }
                                OtpVerifyResult.EXPIRED -> {
                                    telegramSetupError = "Code expired. Request a new code"
                                }
                                OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                    telegramSetupSession = null
                                    telegramSetupError = "Too many attempts. Request a new code"
                                }
                                OtpVerifyResult.NOT_SENT -> {
                                    telegramSetupError = "Request a code first"
                                }
                            }
                        }
                    ) {
                        Text("Verify")
                    }
                }
                TextButton(
                    enabled = !checkingTelegramPair,
                    onClick = { pendingTelegramDraft?.let { sendTelegramSetupCode(it) } }
                ) {
                    Text("Resend code")
                }
            }

            if (telegramSetupStatus != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = telegramSetupStatus!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (telegramSetupError != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = telegramSetupError!!,
                    style = MaterialTheme.typography.labelMedium,
                    color = ext.destructive
                )
            }
        }

        // 4. Blocked lists (titles, keywords, websites, apps)
        SettingsSectionHeader(title = "Blocked lists")
        SaveGazeCard {
            CustomListSection(
                title = "Titles (${SevereNudityRules.DEFAULT_SEVERE_NUDITY_TITLES.size} built-in · ${blockedSevereTitles.size} custom)",
                subtitle = "Built-in severe nudity list plus automatic movie database check",
                placeholder = "Title or IMDb ID",
                inputValue = newSevereTitle,
                onInputChange = { newSevereTitle = it },
                items = blockedSevereTitles.map { entry ->
                    if (!entry.imdbId.isNullOrBlank()) "${entry.title} (${entry.imdbId})" else entry.title
                }.sorted(),
                onAdd = {
                    val clean = newSevereTitle.trim()
                    if (clean.isNotEmpty()) {
                        val imdb = SevereNudityRules.extractImdbId(clean)
                        val titleOnly = if (imdb != null) clean.replace(imdb, "", ignoreCase = true).trim().ifBlank { imdb } else clean
                        val key = SevereNudityRules.normalizeTitleKey(titleOnly).ifBlank { clean.lowercase() }
                        scope.launch {
                            preferencesManager.addBlockedSevereTitle(
                                SevereTitleEntry(key = key, title = titleOnly, imdbId = imdb, severity = "severe")
                            )
                        }
                        newSevereTitle = ""
                    }
                },
                onRemove = { label ->
                    val target = blockedSevereTitles.firstOrNull { entry ->
                        val display = if (!entry.imdbId.isNullOrBlank()) "${entry.title} (${entry.imdbId})" else entry.title
                        display == label
                    }
                    if (target != null) {
                        runGatedIfProtected("Remove Blocked Title (${target.title})") {
                            scope.launch { preferencesManager.removeBlockedSevereTitle(target.key) }
                        }
                    }
                }
            )

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(14.dp))

            CustomListSection(
                title = "Keywords (${customKeywords.size} custom)",
                subtitle = null,
                placeholder = "Keyword",
                inputValue = newKeyword,
                onInputChange = { newKeyword = it },
                items = customKeywords.sorted(),
                onAdd = {
                    val clean = newKeyword.trim()
                    if (clean.isNotEmpty()) {
                        scope.launch { preferencesManager.addCustomKeyword(clean) }
                        newKeyword = ""
                    }
                },
                onRemove = { item ->
                    runGatedIfProtected("Remove Keyword ($item)") {
                        scope.launch { preferencesManager.removeCustomKeyword(item) }
                    }
                }
            )

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(14.dp))

            CustomListSection(
                title = "Websites (${customWebsites.size} custom)",
                subtitle = null,
                placeholder = "example.com",
                inputValue = newWebsite,
                onInputChange = { newWebsite = it },
                items = customWebsites.sorted(),
                onAdd = {
                    val clean = newWebsite.trim()
                    if (clean.isNotEmpty()) {
                        scope.launch { preferencesManager.addCustomWebsite(clean) }
                        newWebsite = ""
                    }
                },
                onRemove = { item ->
                    runGatedIfProtected("Unblock Website ($item)") {
                        scope.launch { preferencesManager.removeCustomWebsite(item) }
                    }
                }
            )

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = ext.cardBorder)
            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Apps (${blockedApps.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                OutlinedButton(
                    onClick = { showAppPicker = true },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Pick apps")
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            if (blockedApps.isEmpty()) {
                Text(
                    text = "No apps selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    blockedApps.sorted().forEach { pkg ->
                        AssistChip(
                            onClick = {
                                runGatedIfProtected("Unblock App ($pkg)") {
                                    scope.launch { preferencesManager.removeBlockedApp(pkg) }
                                }
                            },
                            label = { Text(pkg) },
                            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp)) }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
private fun GuardToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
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
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun CustomListSection(
    title: String,
    subtitle: String?,
    placeholder: String,
    inputValue: String,
    onInputChange: (String) -> Unit,
    items: List<String>,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
    if (!subtitle.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    Spacer(modifier = Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = inputValue,
            onValueChange = onInputChange,
            label = { Text(placeholder) },
            singleLine = true,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(
            onClick = onAdd,
            enabled = inputValue.isNotBlank(),
            shape = RoundedCornerShape(8.dp)
        ) {
            Text("Add")
        }
    }
    if (items.isNotEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items.forEach { item ->
                AssistChip(
                    onClick = { onRemove(item) },
                    label = { Text(item) },
                    trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp)) }
                )
            }
        }
    }
}

@Composable
private fun AppPickerDialog(
    currentlyBlocked: Set<String>,
    onToggleApp: (String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val ext = MaterialTheme.saveGazeColors
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            pm.getInstalledApplications(0)
                .filter { it.packageName != context.packageName && (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName in ContentGuardLists.BROWSER_PACKAGES }
                .map {
                    InstalledAppItem(
                        label = pm.getApplicationLabel(it).toString(),
                        packageName = it.packageName
                    )
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
    }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps
        else apps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ext.cardSurface,
        title = { Text("Select apps", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(filtered, key = { it.packageName }) { app ->
                        val isBlocked = app.packageName in currentlyBlocked
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    app.packageName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = isBlocked,
                                onCheckedChange = { onToggleApp(app.packageName, isBlocked) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}
