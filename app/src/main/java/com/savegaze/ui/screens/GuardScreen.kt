package com.savegaze.ui.screens

import android.app.admin.DevicePolicyManager
import android.content.Context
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ElevatedCard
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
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
import com.savegaze.guard.OtpDeliveryClient
import com.savegaze.guard.OtpRules
import com.savegaze.guard.OtpSession
import com.savegaze.guard.OtpVerifyResult
import com.savegaze.guard.SaveGazeVpnService
import com.savegaze.guard.SevereNudityRules
import com.savegaze.guard.SevereTitleEntry
import com.savegaze.guard.TelegramOtpConfig
import com.savegaze.guard.UnlockMethod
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

    val websiteEnabled by preferencesManager.websiteBlockerEnabledFlow.collectAsState(initial = false)
    val keywordEnabled by preferencesManager.keywordBlockerEnabledFlow.collectAsState(initial = false)
    val appEnabled by preferencesManager.appBlockerEnabledFlow.collectAsState(initial = false)
    val tamperEnabled by preferencesManager.tamperGuardEnabledFlow.collectAsState(initial = false)
    val lockoutEnabled by preferencesManager.crossBlockLockoutEnabledFlow.collectAsState(initial = false)
    val socialBlocked by preferencesManager.blockSocialDistractionsFlow.collectAsState(initial = false)
    val severeNudityEnabled by preferencesManager.severeNudityBlockerEnabledFlow.collectAsState(initial = true)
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
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                adminActive = DeviceAdminHelper.isActive(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Pending challenge action
    var challengeTitle by remember { mutableStateOf<String?>(null) }
    var challengeAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showEnableTamperConfirm by remember { mutableStateOf(false) }

    if (showEnableTamperConfirm) {
        EnableUninstallProtectionDialog(
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onConfirm = {
                showEnableTamperConfirm = false
                scope.launch {
                    preferencesManager.setTamperGuardEnabled(true)
                    DeviceAdminHelper.requestEnable(context)
                }
            },
            onDismiss = { showEnableTamperConfirm = false }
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

    var newKeyword by remember { mutableStateOf("") }
    var newWebsite by remember { mutableStateOf("") }
    var newSevereTitle by remember { mutableStateOf("") }
    var showAppPicker by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }

    // Zero-setup Email OTP state
    var recipientEmailInput by remember { mutableStateOf("") }
    var emailSetupTarget by remember { mutableStateOf("") }
    var emailSetupSession by remember { mutableStateOf<OtpSession?>(null) }
    var emailSetupCodeInput by remember { mutableStateOf("") }
    var sendingEmailSetup by remember { mutableStateOf(false) }
    var emailSetupError by remember { mutableStateOf<String?>(null) }

    // Zero-setup Telegram OTP pairing state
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

    LaunchedEffect(emailOtpConfig) {
        if (recipientEmailInput.isEmpty() && emailOtpConfig.recipientEmail.isNotEmpty()) {
            recipientEmailInput = emailOtpConfig.recipientEmail
        }
    }

    fun sendTelegramSetupCode(draft: TelegramOtpConfig) {
        val code = OtpRules.generateOtpCode()
        checkingTelegramPair = true
        telegramSetupError = null
        telegramSetupStatus = "Sending 6-digit verification code to ${draft.displayLabel()}..."
        scope.launch {
            val res = OtpDeliveryClient.sendTelegramOtp(
                config = draft,
                code = code,
                actionTitle = "Verify Telegram OTP Setup",
                isSetup = true
            )
            checkingTelegramPair = false
            if (res.isSuccess) {
                telegramSetupSession = OtpRules.createSession(code)
                telegramSetupCodeInput = ""
                telegramSetupStatus = "6-digit code sent to ${draft.displayLabel()}. Enter it below to finish."
            } else {
                telegramSetupStatus = null
                telegramSetupError = res.exceptionOrNull()?.message ?: "Could not send Telegram verification code."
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
                telegramSetupError = res.exceptionOrNull()?.message ?: "Could not check Telegram status."
                return@launch
            }
            val status = res.getOrNull()
            if (status == null || !status.paired) {
                telegramSetupStatus = "Not connected yet — open the invite link in Telegram and tap Start, then check again."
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

    DisposableEffect(lifecycleOwner, pendingPairCode, pendingTelegramDraft, checkingTelegramPair) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (pendingPairCode != null && pendingTelegramDraft == null && !checkingTelegramPair) {
                    checkTelegramConnected()
                }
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
            text = "ContentGuard Shield",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "DNS firewall, keyword & app blocker, 5-in-10m auto-lockout, and tamper defense",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(16.dp))

        // Summary Stats & VPN Status
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (vpnRunning) "DNS Website Firewall Active" else "DNS Website Firewall Off",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (vpnRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                        Text(
                            text = "Recent blocks: $recentBlocks / ${ContentGuardRules.CROSS_BLOCK_LIMIT} (10m) · Total blocked: $totalBlocks",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Button(
                        onClick = {
                            if (vpnRunning) {
                                runGatedIfProtected("Stop DNS Firewall") { onStopVpn() }
                            } else {
                                onRequestVpnStart()
                            }
                        },
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (vpnRunning) "Stop" else "Start")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Core Guard Toggles
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Text("Protection Modules", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(8.dp))

                GuardToggleRow(
                    title = "Website & Domain Blocker",
                    subtitle = "Blocks ${ContentGuardLists.DEFAULT_ADULT_DOMAINS.size}+ adult domains & custom sites via DNS + URL bar",
                    checked = websiteEnabled,
                    onCheckedChange = { wantOn ->
                        if (!wantOn) {
                            runGatedIfProtected("Disable Website Blocker") {
                                scope.launch { preferencesManager.setWebsiteBlockerEnabled(false) }
                            }
                        } else {
                            scope.launch { preferencesManager.setWebsiteBlockerEnabled(true) }
                        }
                    }
                )
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "Keyword Blocker (URL & Screen)",
                    subtitle = "Blocks ${ContentGuardLists.DEFAULT_KEYWORDS.size}+ adult keywords & custom words in URLs/pages",
                    checked = keywordEnabled,
                    onCheckedChange = { wantOn ->
                        if (!wantOn) {
                            runGatedIfProtected("Disable Keyword Blocker") {
                                scope.launch { preferencesManager.setKeywordBlockerEnabled(false) }
                            }
                        } else {
                            scope.launch { preferencesManager.setKeywordBlockerEnabled(true) }
                        }
                    }
                )
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "App Blocker",
                    subtitle = "Blocks selected distracting apps instantly on launch (${blockedApps.size} selected)",
                    checked = appEnabled,
                    onCheckedChange = { wantOn ->
                        if (!wantOn) {
                            runGatedIfProtected("Disable App Blocker") {
                                scope.launch { preferencesManager.setAppBlockerEnabled(false) }
                            }
                        } else {
                            scope.launch { preferencesManager.setAppBlockerEnabled(true) }
                        }
                    }
                )
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "5-in-10m Cross-Block Auto-Lockout",
                    subtitle = "Locks screen for 5 minutes after 5 blocked attempts within 10 minutes",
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
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "Block Severe/Extreme Nudity Movies & Series",
                    subtitle = "Blocks movies/series rated Severe or Extreme for nudity (via Nuvio Parents Guide) across Nuvio, all video apps & all browsers (${blockedSevereTitles.size} cached)",
                    checked = severeNudityEnabled,
                    onCheckedChange = { wantOn ->
                        if (!wantOn) {
                            runGatedIfProtected("Disable Severe Nudity Movie/Series Blocker") {
                                scope.launch { preferencesManager.setSevereNudityBlockerEnabled(false) }
                            }
                        } else {
                            scope.launch { preferencesManager.setSevereNudityBlockerEnabled(true) }
                        }
                    }
                )
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "Block Social Media Sites",
                    subtitle = "Also block Instagram, TikTok, Facebook, Reddit, X, Telegram domains",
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
                Divider(color = MaterialTheme.colorScheme.outlineVariant)

                GuardToggleRow(
                    title = "Uninstall & Settings Tamper Shield",
                    subtitle = "When ON, requires challenge to turn OFF toggles or remove timestamps/keywords/websites, and blocks uninstall/Force Stop (in-app & ADB updates stay allowed)",
                    checked = tamperEnabled,
                    onCheckedChange = { wantOn ->
                        if (!wantOn) {
                            requireChallenge("Disable Uninstall & Tamper Shield") {
                                scope.launch {
                                    preferencesManager.grantTemporaryTamperUnlock(90_000L)
                                    preferencesManager.setTamperGuardEnabled(false)
                                    DeviceAdminHelper.disable(context)
                                    adminActive = DeviceAdminHelper.isActive(context)
                                }
                            }
                        } else {
                            showEnableTamperConfirm = true
                        }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Device Admin & Settings Access
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AdminPanelSettings, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Uninstall Defense & Unlock Method", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (adminActive) "Device Admin is ACTIVE (uninstallation blocked until deactivated)." else "Activate Device Admin so SaveGaze cannot be casually uninstalled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!adminActive) {
                        Button(
                            onClick = { DeviceAdminHelper.requestEnable(context) }
                        ) {
                            Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Enable Admin Lock")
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
                                        Toast.makeText(context, "Device Admin removed & Settings unlocked for 90s", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        ) {
                            Text("Deactivate Admin")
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
                        }
                    ) {
                        Text("Unlock Settings")
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                Divider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Unlock Method (Choose One)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Choose how Uninstall Protection challenges are verified (like FocusGuard).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))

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
                            .selectable(
                                selected = selected,
                                onClick = {
                                    if (selected) return@selectable
                                    if (!ready) {
                                        val msg = if (method == UnlockMethod.EMAIL_OTP) {
                                            "Verify & save your Email OTP below first."
                                        } else {
                                            "Connect & verify Telegram OTP below first."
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
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = method.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = when {
                                    method == UnlockMethod.EMAIL_OTP && !ready -> "Not verified yet — enter & verify your email below"
                                    method == UnlockMethod.EMAIL_OTP -> "Sends OTP to ${emailOtpConfig.maskedRecipient()}"
                                    method == UnlockMethod.TELEGRAM_OTP && !ready -> "Not connected yet — connect Telegram below"
                                    method == UnlockMethod.TELEGRAM_OTP -> "Sends OTP to ${telegramOtpConfig.displayLabel()}"
                                    else -> method.description
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Divider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = if (masterHash.isNullOrBlank()) "Set Master Password (Optional)" else "Master Password is Set",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newPassword,
                        onValueChange = { newPassword = it },
                        label = { Text("New Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = newPassword.isNotBlank(),
                        onClick = {
                            val pw = newPassword.trim()
                            if (masterHash.isNullOrBlank()) {
                                scope.launch {
                                    preferencesManager.setMasterPassword(pw)
                                    newPassword = ""
                                    Toast.makeText(context, "Master Password saved", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                requireChallenge("Change Master Password") {
                                    scope.launch {
                                        preferencesManager.setMasterPassword(pw)
                                        newPassword = ""
                                        Toast.makeText(context, "Master Password updated", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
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
                                    Toast.makeText(context, "Master Password cleared", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    ) {
                        Text("Remove Master Password")
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                Divider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(12.dp))

                // Zero-Setup Email OTP Configuration
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Email, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (emailOtpConfig.isValid) "Email OTP — Verified" else "Email OTP",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (emailOtpConfig.isValid) {
                        "Verified email: ${emailOtpConfig.maskedRecipient()}. No SMTP or API setup required."
                    } else {
                        "Enter your email (or accountability partner's email), tap Send Verification Code, and confirm the 6-digit OTP. No SMTP or API setup required."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = recipientEmailInput,
                    onValueChange = {
                        recipientEmailInput = it
                        emailSetupError = null
                        if (it.trim() != emailSetupTarget) {
                            emailSetupSession = null
                        }
                    },
                    label = { Text("Recipient Email") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = OtpRules.isValidEmail(recipientEmailInput) && !sendingEmailSetup,
                        onClick = {
                            val cleanEmail = recipientEmailInput.trim()
                            val code = OtpRules.generateOtpCode()
                            sendingEmailSetup = true
                            emailSetupError = null
                            scope.launch {
                                val res = OtpDeliveryClient.sendEmailOtp(
                                    recipientEmail = cleanEmail,
                                    code = code,
                                    actionTitle = "Verify Email OTP Setup",
                                    isSetup = true
                                )
                                sendingEmailSetup = false
                                if (res.isSuccess) {
                                    emailSetupTarget = cleanEmail
                                    emailSetupSession = OtpRules.createSession(code)
                                    emailSetupCodeInput = ""
                                    Toast.makeText(
                                        context,
                                        "6-digit code sent to ${OtpRules.maskEmail(cleanEmail)} (check inbox/spam).",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    emailSetupError = res.exceptionOrNull()?.message ?: "Could not send verification code."
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (sendingEmailSetup) "Sending..." else "Send Verification Code")
                    }
                    if (emailOtpConfig.isValid) {
                        TextButton(
                            onClick = {
                                val removeAction = {
                                    scope.launch {
                                        preferencesManager.clearEmailOtpConfig()
                                        recipientEmailInput = ""
                                        emailSetupSession = null
                                        emailSetupCodeInput = ""
                                        Toast.makeText(context, "Email OTP removed", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                if (tamperEnabled) {
                                    requireChallenge("Remove Email OTP") { removeAction() }
                                } else {
                                    removeAction()
                                }
                            }
                        ) {
                            Text("Remove")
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
                            label = { Text("6-Digit Email Code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            enabled = emailSetupCodeInput.length == OtpRules.OTP_LENGTH,
                            onClick = {
                                val (res, updated) = OtpRules.verify(emailSetupCodeInput, emailSetupSession)
                                emailSetupSession = updated
                                when (res) {
                                    OtpVerifyResult.VALID -> {
                                        val verifiedConfig = EmailOtpConfig(recipientEmail = emailSetupTarget, verified = true)
                                        val saveAction = {
                                            scope.launch {
                                                preferencesManager.setEmailOtpConfig(verifiedConfig)
                                                emailSetupCodeInput = ""
                                                emailSetupError = null
                                                Toast.makeText(context, "Email OTP verified & saved!", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        if (tamperEnabled && emailOtpConfig.isValid) {
                                            requireChallenge("Update Email OTP") { saveAction() }
                                        } else {
                                            saveAction()
                                        }
                                    }
                                    OtpVerifyResult.INVALID -> {
                                        emailSetupError = "Incorrect code. Check your email and try again."
                                    }
                                    OtpVerifyResult.EXPIRED -> {
                                        emailSetupError = "Code expired. Tap Send Verification Code again."
                                    }
                                    OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                        emailSetupSession = null
                                        emailSetupError = "Too many wrong attempts. Send a new code."
                                    }
                                    OtpVerifyResult.NOT_SENT -> {
                                        emailSetupError = "Send a verification code first."
                                    }
                                }
                            }
                        ) {
                            Text("Verify & Save")
                        }
                    }
                }
                if (emailSetupError != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = emailSetupError!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                Divider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(12.dp))

                // Zero-Setup Telegram OTP Configuration
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Send, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (telegramOtpConfig.isValid) "Telegram OTP — Connected" else "Telegram OTP",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (telegramOtpConfig.isValid) {
                        "Connected to ${telegramOtpConfig.displayLabel()}. No BotFather or Chat ID setup required."
                    } else {
                        "Tap Connect Telegram to open the SaveGaze bot and press Start, then verify the 6-digit code. No BotFather or Chat ID setup needed."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !startingTelegramPair && !checkingTelegramPair,
                        onClick = {
                            startingTelegramPair = true
                            telegramSetupError = null
                            telegramSetupStatus = "Creating Telegram connect link..."
                            scope.launch {
                                val res = OtpDeliveryClient.startTelegramPairing()
                                startingTelegramPair = false
                                if (res.isFailure) {
                                    telegramSetupStatus = null
                                    telegramSetupError = res.exceptionOrNull()?.message ?: "Could not start Telegram pairing."
                                    return@launch
                                }
                                val pair = res.getOrThrow()
                                pendingPairCode = pair.pairCode
                                pendingInviteUrl = pair.inviteUrl
                                pendingTelegramDraft = null
                                telegramSetupSession = null
                                telegramSetupCodeInput = ""
                                telegramSetupStatus = "Press Start in Telegram (@${pair.botUsername}), then return here and tap Check Connected."
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(pair.inviteUrl))
                                    context.startActivity(intent)
                                } catch (_: Exception) {
                                    clipboard.setText(AnnotatedString(pair.inviteUrl))
                                    Toast.makeText(
                                        context,
                                        "Invite link copied to clipboard — open it in Telegram and press Start.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            when {
                                startingTelegramPair -> "Connecting..."
                                telegramOtpConfig.isValid -> "Reconnect Telegram"
                                else -> "Connect Telegram"
                            }
                        )
                    }
                    if (telegramOtpConfig.isValid) {
                        OutlinedButton(
                            enabled = !testingTelegramOtp,
                            onClick = {
                                testingTelegramOtp = true
                                scope.launch {
                                    val code = OtpRules.generateOtpCode()
                                    val res = OtpDeliveryClient.sendTelegramOtp(
                                        config = telegramOtpConfig,
                                        code = code,
                                        actionTitle = "Test Telegram OTP Setup",
                                        isSetup = true
                                    )
                                    testingTelegramOtp = false
                                    val msg = if (res.isSuccess) {
                                        "Test OTP sent to ${telegramOtpConfig.displayLabel()}!"
                                    } else {
                                        res.exceptionOrNull()?.message ?: "Test Telegram message failed."
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        ) {
                            Text(if (testingTelegramOtp) "Sending..." else "Send Test")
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
                                    Toast.makeText(context, "Telegram OTP disconnected", Toast.LENGTH_SHORT).show()
                                }
                            }
                            if (tamperEnabled) {
                                requireChallenge("Disconnect Telegram OTP") { disconnectAction() }
                            } else {
                                disconnectAction()
                            }
                        }
                    ) {
                        Text("Disconnect Telegram")
                    }
                }

                if (pendingPairCode != null && pendingTelegramDraft == null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !checkingTelegramPair,
                            onClick = { checkTelegramConnected() }
                        ) {
                            Text(if (checkingTelegramPair) "Checking..." else "Check Connected")
                        }
                        if (!pendingInviteUrl.isNullOrBlank()) {
                            OutlinedButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(pendingInviteUrl!!))
                                    Toast.makeText(
                                        context,
                                        "Telegram invite link copied (share with partner or open in Telegram)",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            ) {
                                Text("Copy Link")
                            }
                        }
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
                            label = { Text("6-Digit Telegram Code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            enabled = telegramSetupCodeInput.length == OtpRules.OTP_LENGTH,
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
                                                Toast.makeText(context, "Telegram OTP verified & saved!", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        if (tamperEnabled && telegramOtpConfig.isValid) {
                                            requireChallenge("Update Telegram OTP") { saveAction() }
                                        } else {
                                            saveAction()
                                        }
                                    }
                                    OtpVerifyResult.INVALID -> {
                                        telegramSetupError = "Incorrect code. Check Telegram and try again."
                                    }
                                    OtpVerifyResult.EXPIRED -> {
                                        telegramSetupError = "Code expired. Tap Resend Code below."
                                    }
                                    OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                        telegramSetupSession = null
                                        telegramSetupError = "Too many wrong attempts. Tap Resend Code."
                                    }
                                    OtpVerifyResult.NOT_SENT -> {
                                        telegramSetupError = "Tap Resend Code first."
                                    }
                                }
                            }
                        ) {
                            Text("Verify & Save")
                        }
                    }
                    TextButton(
                        enabled = !checkingTelegramPair,
                        onClick = { pendingTelegramDraft?.let { sendTelegramSetupCode(it) } }
                    ) {
                        Text("Resend Telegram Code")
                    }
                }

                if (telegramSetupStatus != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = telegramSetupStatus!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (telegramSetupError != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = telegramSetupError!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Blocked Severe/Extreme Nudity Movies & Series Cache
        CustomListCard(
            title = "Blocked Severe Nudity Movies/Series (${blockedSevereTitles.size})",
            placeholder = "e.g. Game of Thrones or tt0944947",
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

        Spacer(modifier = Modifier.height(16.dp))

        // Custom Keywords
        CustomListCard(
            title = "Custom Blocked Keywords (${customKeywords.size})",
            placeholder = "e.g. adult keyword",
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

        Spacer(modifier = Modifier.height(16.dp))

        // Custom Websites
        CustomListCard(
            title = "Custom Blocked Websites (${customWebsites.size})",
            placeholder = "e.g. example.com",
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

        Spacer(modifier = Modifier.height(16.dp))

        // Blocked Apps Card
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Blocked Apps (${blockedApps.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Button(onClick = { showAppPicker = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Pick Apps")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (blockedApps.isEmpty()) {
                    Text("No apps blocked yet. Tap 'Pick Apps' to block any installed app.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun CustomListCard(
    title: String,
    placeholder: String,
    inputValue: String,
    onInputChange: (String) -> Unit,
    items: List<String>,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
                Button(onClick = onAdd, enabled = inputValue.isNotBlank()) {
                    Text("Add")
                }
            }
            if (items.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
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
    }
}

@Composable
private fun AppPickerDialog(
    currentlyBlocked: Set<String>,
    onToggleApp: (String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }

    androidx.compose.runtime.LaunchedEffect(Unit) {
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
        title = { Text("Select Apps to Block") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search installed apps") },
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
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(app.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
