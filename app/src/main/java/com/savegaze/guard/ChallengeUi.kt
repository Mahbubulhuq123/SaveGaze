package com.savegaze.guard

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import com.savegaze.service.SaveGazeAccessibilityService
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
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * FocusGuard / BlockP-grade protection challenge modal supporting 3 unlock methods:
 * 1. Master Password + 40-second Canvas-rendered commitment sentence (default).
 * 2. Zero-setup Email OTP via SaveGaze Cloudflare Relay (fail-closed if offline or delivery fails).
 * 3. Zero-setup Telegram OTP via SaveGaze Cloudflare Relay (fail-closed if offline or delivery fails).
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
            // Clear clipboard to discourage pasting the commitment sentence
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
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF0F172A),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = if (step == 0) "Master Password Required" else "40s Commitment Challenge",
                    color = Color(0xFFF43F5E),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (step == 0) {
                        "Enter your Master Password to authorize: $actionTitle"
                    } else {
                        "Type the entire sentence shown in the image box below before 40s expires to authorize: $actionTitle. Copy/paste is blocked."
                    },
                    color = Color(0xFFCBD5E1),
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
                        label = { Text("Master Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (passwordError != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = passwordError!!,
                            color = Color(0xFFF43F5E),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel", color = Color(0xFF94A3B8))
                        }
                        Button(
                            onClick = {
                                if (ContentGuardRules.verifyPassword(passwordInput, storedPasswordHash)) {
                                    if (requireSentenceChallenge) {
                                        step = 1
                                    } else {
                                        onSuccess()
                                    }
                                } else {
                                    passwordError = "Incorrect password."
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
                        ) {
                            Text(if (requireSentenceChallenge) "Next" else "Unlock")
                        }
                    }
                } else {
                    // Countdown header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Time Remaining: 0:%02d".format(remainingSeconds),
                            color = if (remainingSeconds <= 10) Color(0xFFEF4444) else Color(0xFFFACC15),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { remainingSeconds / ContentGuardRules.CHALLENGE_SECONDS.toFloat() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                        color = if (remainingSeconds <= 10) Color(0xFFEF4444) else Color(0xFFFACC15)
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Non-selectable Canvas sentence box (blocks text selection & accessibility scraping)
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
                            // Reject bulk paste while allowing mobile keyboard single-word autocomplete
                            val delta = incoming.length - typedSentence.length
                            if (delta > 15) {
                                pasteNotice = "Paste is strictly blocked! Type manually."
                            } else {
                                pasteNotice = null
                                typedSentence = incoming
                            }
                        },
                        label = { Text("Type exact sentence above") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when {
                            pasteNotice != null -> pasteNotice!!
                            perfectMatch -> "Sentence matched perfectly!"
                            else -> "$matchPrefixLen / ${targetSentence.length} characters matched"
                        },
                        color = when {
                            pasteNotice != null -> Color(0xFFF43F5E)
                            perfectMatch -> Color(0xFF4ADE80)
                            matchPrefixLen == typedSentence.length -> Color(0xFF94A3B8)
                            else -> Color(0xFFF43F5E)
                        },
                        style = MaterialTheme.typography.labelMedium
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel", color = Color(0xFF94A3B8))
                        }
                        Button(
                            onClick = { if (perfectMatch) onSuccess() },
                            enabled = perfectMatch && remainingSeconds > 0,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
                        ) {
                            Text("Verify & Proceed")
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
    val style = remember {
        TextStyle(
            color = Color(0xFFF8FAFC),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 19.sp
        )
    }

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(112.dp)
            .background(Color(0xFF1E293B), RoundedCornerShape(12.dp))
            .border(1.dp, Color(0xFF334155), RoundedCornerShape(12.dp))
            .clearAndSetSemantics {}
    ) {
        val gridColor = Color(0xFF283246)
        val step = 22.dp.toPx()
        var x = 0f
        while (x < size.width) {
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5f)
            x += step
        }
        var y = 0f
        while (y < size.height) {
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5f)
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
private fun OtpChallengeDialog(
    actionTitle: String,
    unlockMethod: UnlockMethod,
    emailOtpConfig: EmailOtpConfig,
    telegramOtpConfig: TelegramOtpConfig,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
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
                "Email OTP is not verified yet. Cannot bypass protection."
            } else {
                "Telegram OTP is not connected yet. Cannot bypass protection."
            }
            return
        }
        val currentNow = System.currentTimeMillis()
        if (!OtpRules.canResend(session, currentNow)) {
            val waitSec = OtpRules.resendCooldownRemainingSec(session, currentNow)
            errorMessage = "Please wait ${waitSec}s before requesting another code."
            return
        }
        sending = true
        errorMessage = null
        statusMessage = if (isEmail) "Sending OTP to $destinationLabel..." else "Sending OTP to Telegram ($destinationLabel)..."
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
                    "6-digit OTP sent to $destinationLabel. Check inbox/spam."
                } else {
                    "6-digit OTP sent to Telegram ($destinationLabel)."
                }
            } else {
                statusMessage = null
                errorMessage = result.exceptionOrNull()?.message
                    ?: "Delivery failed. Internet connection is required to unlock."
            }
        }
    }

    LaunchedEffect(Unit) {
        if (isConfigured) {
            sendCode()
        } else {
            errorMessage = if (isEmail) {
                "Email OTP is selected but not configured."
            } else {
                "Telegram OTP is selected but not configured."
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
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF0F172A),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Text(
                    text = if (isEmail) "Email OTP Required" else "Telegram OTP Required",
                    color = Color(0xFFF43F5E),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Enter the 6-digit verification code sent to $destinationLabel to authorize: $actionTitle",
                    color = Color(0xFFCBD5E1),
                    style = MaterialTheme.typography.bodySmall
                )

                Spacer(modifier = Modifier.height(12.dp))

                if (sending) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFFFACC15)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = statusMessage ?: "Sending OTP...",
                            color = Color(0xFFFACC15),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                } else if (statusMessage != null) {
                    Text(
                        text = statusMessage!!,
                        color = Color(0xFF4ADE80),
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
                            color = if (expirySec <= 30) Color(0xFFEF4444) else Color(0xFFFACC15),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Attempts left: $attemptsLeft",
                            color = if (attemptsLeft <= 2) Color(0xFFF43F5E) else Color(0xFF94A3B8),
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
                    label = { Text("6-Digit OTP Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                if (errorMessage != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = errorMessage!!,
                        color = Color(0xFFF43F5E),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = { sendCode() },
                    enabled = !sending && isConfigured && resendCooldownSec == 0,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = when {
                            sending -> "Sending..."
                            resendCooldownSec > 0 -> "Resend OTP (${resendCooldownSec}s)"
                            activeSession == null -> "Send OTP"
                            else -> "Resend New OTP"
                        }
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel", color = Color(0xFF94A3B8))
                    }
                    Button(
                        enabled = !sending && activeSession != null && otpInput.length == OtpRules.OTP_LENGTH,
                        onClick = {
                            val (res, updated) = OtpRules.verify(otpInput, session, System.currentTimeMillis())
                            session = updated
                            when (res) {
                                OtpVerifyResult.VALID -> onSuccess()
                                OtpVerifyResult.INVALID -> {
                                    val left = updated?.let { (OtpRules.MAX_ATTEMPTS - it.attempts).coerceAtLeast(0) } ?: 0
                                    errorMessage = "Incorrect OTP code ($left attempt(s) remaining)."
                                }
                                OtpVerifyResult.EXPIRED -> {
                                    errorMessage = "OTP expired. Tap 'Send OTP' to get a new code."
                                }
                                OtpVerifyResult.TOO_MANY_ATTEMPTS -> {
                                    session = null
                                    errorMessage = "Too many wrong attempts. Request a new OTP code."
                                }
                                OtpVerifyResult.NOT_SENT -> {
                                    errorMessage = "Send an OTP code first."
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
                    ) {
                        Text("Verify & Proceed")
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
    val methodSummary = when (unlockMethod) {
        UnlockMethod.PASSWORD_AND_SENTENCE -> "your Master Password (if set) + the 40-second Commitment Challenge"
        UnlockMethod.EMAIL_OTP -> "a 6-digit Email OTP sent to ${emailOtpConfig.maskedRecipient()}"
        UnlockMethod.TELEGRAM_OTP -> "a 6-digit Telegram OTP sent to ${telegramOtpConfig.displayLabel()}"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Are you sure?") },
        text = {
            Text(
                "Turning ON Uninstall Protection activates Device Admin lock and Settings Tamper Shield.\n\n" +
                    "• SaveGaze cannot be uninstalled until you disable this protection.\n" +
                    "• Turning OFF any protection toggle, switching unlock method, or removing custom timestamps, severe-nudity blocks, keywords, websites, or apps will require $methodSummary.\n" +
                    "• In-app and ADB updates will still work normally.\n\n" +
                    "Are you sure you want to enable Uninstall Protection?"
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
            ) {
                Text("Yes, Enable")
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

    fun isActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return dpm.isAdminActive(SaveGazeDeviceAdminReceiver.componentName(context))
    }

    fun requestEnable(context: Context) {
        if (isActive(context)) {
            Toast.makeText(context, "Device Admin is already active", Toast.LENGTH_SHORT).show()
            return
        }
        SaveGazeAccessibilityService.clearBlurForSystemPrompt()
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, SaveGazeDeviceAdminReceiver.componentName(context))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Keeps SaveGaze content protection active on this device."
            )
        }
        val activity = context.findActivity()
        try {
            if (activity != null) {
                // DeviceAdminAdd immediately calls finish() if FLAG_ACTIVITY_NEW_TASK is set and verifies callingPackage.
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
                "Open Device admin apps and enable SaveGaze (allow Restricted Settings in App Info if greyed out)",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Could not open Device Admin screen. Enable SaveGaze in Settings > Security > Device admin apps.",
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
        val comp = SaveGazeDeviceAdminReceiver.componentName(context)
        if (dpm.isAdminActive(comp)) {
            dpm.removeActiveAdmin(comp)
        }
    }
}

