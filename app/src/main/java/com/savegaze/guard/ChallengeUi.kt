package com.savegaze.guard

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.UserManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.savegaze.service.SaveGazeAccessibilityService
import com.savegaze.ui.theme.ctaButtonColors
import com.savegaze.ui.theme.saveGazeColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Unlock challenge dialog supporting 3 methods:
 * 1. Master password + 40-second Canvas-rendered confirmation phrase.
 * 2. Email verification code (fail-closed if offline or delivery fails).
 * 3. Telegram verification code (fail-closed if offline or delivery fails).
 */
@Composable
fun BlockPChallengeDialog(
    actionTitle: String,
    storedPasswordHash: String?,
    requireSentenceChallenge: Boolean = true,
    unlockMethod: UnlockMethod = UnlockMethod.PASSWORD_AND_SENTENCE,
    emailOtpConfig: EmailOtpConfig = EmailOtpConfig(),
    telegramOtpConfig: TelegramOtpConfig = TelegramOtpConfig(),
    onSuccess: () -> Unit,
    onDismiss: () -> Unit
) {
    if (unlockMethod == UnlockMethod.EMAIL_OTP || unlockMethod == UnlockMethod.TELEGRAM_OTP) {
        OtpChallengeDialog(
            actionTitle = actionTitle,
            unlockMethod = unlockMethod,
            emailOtpConfig = emailOtpConfig,
            telegramOtpConfig = telegramOtpConfig,
            onSuccess = onSuccess,
            onDismiss = onDismiss
        )
        return
    }

    val ext = MaterialTheme.saveGazeColors
    val hasPassword = !storedPasswordHash.isNullOrBlank()
    var step by remember { mutableIntStateOf(if (hasPassword) 0 else 1) }
    var passwordInput by remember { mutableStateOf("") }
    var passwordError by remember { mutableStateOf<String?>(null) }

    val targetSentence = remember { ContentGuardLists.COMMITMENT_SENTENCES.random() }
    var typedSentence by remember { mutableStateOf("") }
    var pasteNotice by remember { mutableStateOf<String?>(null) }
    var remainingSeconds by remember { mutableIntStateOf(ContentGuardRules.CHALLENGE_SECONDS) }
    val clipboard = LocalClipboardManager.current

    if (step == 1 && requireSentenceChallenge) {
        LaunchedEffect(step) {
            try {
                clipboard.setText(AnnotatedString(""))
            } catch (_: Exception) {
            }
            while (remainingSeconds > 0) {
                delay(1_000L)
                remainingSeconds -= 1
            }
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = ext.cardSurface,
            border = BorderStroke(1.dp, ext.cardBorder)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = if (step == 0) "Master password" else "Confirm change",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (step == 0) {
                        "Enter your master password to continue: $actionTitle."
                    } else {
                        "Type the phrase shown below before the timer ends to continue: $actionTitle. Copy and paste is disabled."
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )

                Spacer(modifier = Modifier.height(14.dp))

                if (step == 0) {
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = {
                            passwordInput = it
                            passwordError = null
                        },
                        label = { Text("Master password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (passwordError != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = passwordError!!,
                            color = ext.destructive,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                if (ContentGuardRules.verifyPassword(passwordInput, storedPasswordHash)) {
                                    if (requireSentenceChallenge) {
                                        step = 1
                                    } else {
                                        onSuccess()
                                    }
                                } else {
                                    passwordError = "Incorrect password"
                                }
                            },
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(if (requireSentenceChallenge) "Next" else "Unlock")
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Time remaining: 0:%02d".format(remainingSeconds),
                            color = if (remainingSeconds <= 10) ext.destructive else ext.warning,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { remainingSeconds / ContentGuardRules.CHALLENGE_SECONDS.toFloat() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                        color = if (remainingSeconds <= 10) ext.destructive else ext.warning,
                        trackColor = ext.subtleSurface
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    CanvasSentenceBox(sentence = targetSentence)

                    Spacer(modifier = Modifier.height(10.dp))

                    val matchPrefixLen = run {
                        var m = 0
                        val n = minOf(typedSentence.length, targetSentence.length)
                        while (m < n && typedSentence[m] == targetSentence[m]) m++
                        m
                    }
                    val perfectMatch = typedSentence == targetSentence

                    OutlinedTextField(
                        value = typedSentence,
                        onValueChange = { incoming ->
                            val delta = incoming.length - typedSentence.length
                            if (delta > 15) {
                                pasteNotice = "Paste is disabled. Type the sentence manually."
                            } else {
                                pasteNotice = null
                                typedSentence = incoming
                            }
                        },
                        label = { Text("Type exact phrase") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when {
                            pasteNotice != null -> pasteNotice!!
                            perfectMatch -> "Sentence matched"
                            else -> "$matchPrefixLen / ${targetSentence.length} characters matched"
                        },
                        color = when {
                            pasteNotice != null -> ext.destructive
                            perfectMatch -> ext.positive
                            matchPrefixLen == typedSentence.length -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> ext.destructive
                        },
                        style = MaterialTheme.typography.labelMedium
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { if (perfectMatch) onSuccess() },
                            enabled = perfectMatch && remainingSeconds > 0,
                            colors = ctaButtonColors(),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Confirm")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CanvasSentenceBox(sentence: String) {
    val textMeasurer = rememberTextMeasurer()
    val ext = MaterialTheme.saveGazeColors
    val textColor = MaterialTheme.colorScheme.onSurface
    val bgColor = ext.subtleSurface
    val borderColor = ext.cardBorder
    val gridColor = ext.cardBorder.copy(alpha = 0.55f)
    val style = remember(textColor) {
        TextStyle(
            color = textColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 19.sp
        )
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(112.dp)
            .background(bgColor, RoundedCornerShape(8.dp))
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .clearAndSetSemantics {}
    ) {
        val step = 22.dp.toPx()
        var x = 0f
        while (x < size.width) {
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
            x += step
        }
        var y = 0f
        while (y < size.height) {
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += step
        }

        val pad = 12.dp.toPx()
        val maxW = (size.width - pad * 2).toInt().coerceAtLeast(100)
        val layout = textMeasurer.measure(
            text = AnnotatedString(sentence),
            style = style,
            constraints = Constraints(maxWidth = maxW)
        )
        val topY = ((size.height - layout.size.height) / 2f).coerceAtLeast(pad / 2f)
        drawText(layout, topLeft = Offset(pad, topY))
    }
}

@Composable
fun OtpChallengeDialog(
    actionTitle: String,
    unlockMethod: UnlockMethod,
    emailOtpConfig: EmailOtpConfig,
    telegramOtpConfig: TelegramOtpConfig,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val ext = MaterialTheme.saveGazeColors
    val isEmail = unlockMethod == UnlockMethod.EMAIL_OTP
    val isConfigured = if (isEmail) emailOtpConfig.isValid else telegramOtpConfig.isValid
    val destinationLabel = if (isEmail) emailOtpConfig.maskedRecipient() else telegramOtpConfig.displayLabel()

    var session by remember { mutableStateOf<OtpSession?>(null) }
    var sending by remember { mutableStateOf(false) }
    var otpInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

    fun sendCode() {
        if (sending) return
        if (!isConfigured) {
            errorMessage = if (isEmail) {
                "No verified email is configured."
            } else {
                "Telegram is not connected."
            }
            return
        }
        val currentNow = System.currentTimeMillis()
        if (!OtpRules.canResend(session, currentNow)) {
            val waitSec = OtpRules.resendCooldownRemainingSec(session, currentNow)
            errorMessage = "Wait ${waitSec}s before requesting another code."
            return
        }
        sending = true
        errorMessage = null
        statusMessage = if (isEmail) "Sending code to $destinationLabel..." else "Sending code to $destinationLabel..."
        val code = OtpRules.generateOtpCode()
        scope.launch {
            val result = if (isEmail) {
                OtpDeliveryClient.sendEmailOtp(
                    recipientEmail = emailOtpConfig.recipientEmail,
                    code = code,
                    actionTitle = actionTitle,
                    isSetup = false
                )
            } else {
                OtpDeliveryClient.sendTelegramOtp(
                    config = telegramOtpConfig,
                    code = code,
                    actionTitle = actionTitle,
                    isSetup = false
                )
            }
            sending = false
            val sentTime = System.currentTimeMillis()
            nowMs = sentTime
            if (result.isSuccess) {
                session = OtpRules.createSession(code, sentTime)
                otpInput = ""
                errorMessage = null
                statusMessage = if (isEmail) {
                    "Code sent to $destinationLabel. Check inbox or spam."
                } else {
                    "Code sent to Telegram ($destinationLabel)."
                }
            } else {
                statusMessage = null
                errorMessage = result.exceptionOrNull()?.message
                    ?: "Could not send code. An internet connection is required."
            }
        }
    }

    LaunchedEffect(Unit) {
        if (isConfigured) {
            sendCode()
        } else {
            errorMessage = if (isEmail) {
                "Email verification is not set up."
            } else {
                "Telegram verification is not set up."
            }
        }
    }

    LaunchedEffect(session) {
        while (session != null) {
            delay(1_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val activeSession = session
    val expirySec = if (activeSession != null) {
        ((activeSession.expiresAtMs - nowMs) / 1000L).coerceAtLeast(0L).toInt()
    } else 0
    val resendCooldownSec = OtpRules.resendCooldownRemainingSec(activeSession, nowMs)
    val attemptsLeft = if (activeSession != null) {
        (OtpRules.MAX_ATTEMPTS - activeSession.attempts).coerceAtLeast(0)
    } else OtpRules.MAX_ATTEMPTS

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = ext.cardSurface,
            border = BorderStroke(1.dp, ext.cardBorder)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = if (isEmail) "Email verification" else "Telegram verification",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Enter the 6-digit code sent to $destinationLabel to continue: $actionTitle.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )

                Spacer(modifier = Modifier.height(12.dp))

                if (sending) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = statusMessage ?: "Sending code...",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                } else if (statusMessage != null) {
                    Text(
                        text = statusMessage!!,
                        color = ext.positive,
                        style = MaterialTheme.typography.labelMedium
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }

                if (activeSession != null) {
                    val mins = expirySec / 60
                    val secs = expirySec % 60
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (expirySec > 0) "Expires in %02d:%02d".format(mins, secs) else "Code expired",
                            color = if (expirySec <= 30) ext.destructive else ext.warning,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = "Attempts left: $attemptsLeft",
                            color = if (attemptsLeft <= 2) ext.destructive else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                OutlinedTextField(
                    value = otpInput,
                    onValueChange = { incoming ->
                        otpInput = incoming.filter { it.isDigit() }.take(OtpRules.OTP_LENGTH)
                        errorMessage = null
                    },
                    label = { Text("6-digit code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                if (errorMessage != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = errorMessage!!,
                        color = ext.destructive,
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = { sendCode() },
                    enabled = !sending && isConfigured && resendCooldownSec == 0,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = when {
                            sending -> "Sending..."
                            resendCooldownSec > 0 -> "Resend code (${resendCooldownSec}s)"
                            activeSession == null -> "Send code"
                            else -> "Resend code"
                        }
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = !sending && activeSession != null && otpInput.length == OtpRules.OTP_LENGTH,
                        colors = ctaButtonColors(),
                        shape = RoundedCornerShape(8.dp),
                        onClick = {
                            val (res, updated) = OtpRules.verify(otpInput, session, System.currentTimeMillis())
                            session = updated
                            when (res) {
                                OtpVerifyResult.VALID -> onSuccess()
                                OtpVerifyResult.INVALID -> {
                                    val left = updated?.let { (OtpRules.MAX_ATTEMPTS - it.attempts).coerceAtLeast(0) } ?: 0
                                    errorMessage = "Incorrect code. $left attempt(s) remaining."
                                }
                                OtpVerifyResult.EXPIRED -> {
                                    errorMessage = "Code expired. Request a new code."
                                }
                                OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                    session = null
                                    errorMessage = "Too many attempts. Request a new code."
                                }
                                OtpVerifyResult.NOT_SENT -> {
                                    errorMessage = "Send a code first."
                                }
                            }
                        }
                    ) {
                        Text("Verify")
                    }
                }
            }
        }
    }
}

@Composable
fun EnableUninstallProtectionDialog(
    unlockMethod: UnlockMethod = UnlockMethod.PASSWORD_AND_SENTENCE,
    emailOtpConfig: EmailOtpConfig = EmailOtpConfig(),
    telegramOtpConfig: TelegramOtpConfig = TelegramOtpConfig(),
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val ext = MaterialTheme.saveGazeColors
    val methodSummary = when (unlockMethod) {
        UnlockMethod.PASSWORD_AND_SENTENCE -> "your master password (if set) and a 40-second typed phrase"
        UnlockMethod.EMAIL_OTP -> "a 6-digit code sent to ${emailOtpConfig.maskedRecipient()}"
        UnlockMethod.TELEGRAM_OTP -> "a 6-digit code sent to ${telegramOtpConfig.displayLabel()}"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ext.cardSurface,
        title = {
            Text(
                text = "Turn on uninstall protection?",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = "Device admin and settings lock will be turned on.\n\n" +
                    "• SaveGaze cannot be uninstalled until this lock is disabled.\n" +
                    "• Turning off filters, changing a selected gender filter, switching unlock methods, or removing blocked items will require $methodSummary.\n" +
                    "• In-app and ADB updates continue to work normally.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = ext.destructive)
            ) {
                Text("Enable")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

object DeviceAdminHelper {
    private const val REQUEST_CODE_ADD_ADMIN = 9042
    const val DEVICE_OWNER_ADB_COMMAND =
        "adb shell dpm set-device-owner com.savegaze/.guard.SaveGazeDeviceAdminReceiver"

    fun isActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return dpm.isAdminActive(SaveGazeDeviceAdminReceiver.componentName(context))
    }

    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    fun syncDeviceOwnerPolicies(
        context: Context,
        tamperEnabled: Boolean,
        blockAdbDebugging: Boolean
    ) {
        if (!isDeviceOwner(context)) return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        val comp = SaveGazeDeviceAdminReceiver.componentName(context)
        val spec = ContentGuardRules.deviceOwnerPoliciesForState(tamperEnabled, blockAdbDebugging)
        runCatching { dpm.setUninstallBlocked(comp, context.packageName, spec.blockUninstall) }
        runCatching {
            if (spec.disallowSafeBoot) {
                dpm.addUserRestriction(comp, UserManager.DISALLOW_SAFE_BOOT)
            } else {
                dpm.clearUserRestriction(comp, UserManager.DISALLOW_SAFE_BOOT)
            }
        }
        runCatching {
            if (spec.disallowDebuggingFeatures) {
                dpm.addUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES)
            } else {
                dpm.clearUserRestriction(comp, UserManager.DISALLOW_DEBUGGING_FEATURES)
            }
        }
    }

    fun clearDeviceOwner(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        syncDeviceOwnerPolicies(context, tamperEnabled = false, blockAdbDebugging = false)
        @Suppress("DEPRECATION")
        return runCatching {
            dpm.clearDeviceOwnerApp(context.packageName)
            true
        }.getOrDefault(false)
    }

    fun requestEnable(context: Context) {
        if (isActive(context)) {
            Toast.makeText(context, "Device admin is already active", Toast.LENGTH_SHORT).show()
            return
        }
        SaveGazeAccessibilityService.clearBlurForSystemPrompt()
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, SaveGazeDeviceAdminReceiver.componentName(context))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Keeps SaveGaze protection active on this device."
            )
        }
        val activity = context.findActivity()
        try {
            if (activity != null) {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, REQUEST_CODE_ADD_ADMIN)
                return
            }
        } catch (_: Exception) {
        }
        try {
            val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            (activity ?: context).startActivity(fallback)
            Toast.makeText(
                context,
                "Open Device admin apps and enable SaveGaze",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Enable SaveGaze under Settings > Security > Device admin apps.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    fun disable(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        if (isDeviceOwner(context)) {
            // Keep Device Owner enrolled so re-enabling Uninstall lock takes 1 tap; just lift restrictions.
            syncDeviceOwnerPolicies(context, tamperEnabled = false, blockAdbDebugging = false)
            return
        }
        val comp = SaveGazeDeviceAdminReceiver.componentName(context)
        if (dpm.isAdminActive(comp)) {
            dpm.removeActiveAdmin(comp)
        }
    }
}
