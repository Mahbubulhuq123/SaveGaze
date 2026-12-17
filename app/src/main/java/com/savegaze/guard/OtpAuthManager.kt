package com.savegaze.guard

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

const val DEFAULT_OTP_RELAY_URL = "https://savegaze-otp-relay.focusguard-app.workers.dev"

enum class UnlockMethod(val displayName: String, val description: String) {
    PASSWORD_AND_SENTENCE(
        "Password & phrase",
        "Master password and a 40-second typed confirmation phrase."
    ),
    EMAIL_OTP(
        "Email code",
        "6-digit code sent to your verified email address."
    ),
    TELEGRAM_OTP(
        "Telegram code",
        "6-digit code sent via @SaveGaze_Bot."
    )
}

data class EmailOtpConfig(
    val recipientEmail: String = "",
    val verified: Boolean = false
) {
    val isValid: Boolean
        get() = OtpRules.isValidEmailConfig(this)

    fun maskedRecipient(): String = OtpRules.maskEmail(recipientEmail)
}

data class TelegramOtpConfig(
    val chatId: String = "",
    val partnerToken: String = "",
    val displayName: String = "",
    val username: String = ""
) {
    val isValid: Boolean
        get() = OtpRules.isValidTelegramConfig(this)

    fun maskedChatId(): String = OtpRules.maskChatId(chatId)

    fun displayLabel(): String = when {
        username.isNotBlank() -> username
        displayName.isNotBlank() -> "$displayName (${maskedChatId()})"
        else -> "Chat ${maskedChatId()}"
    }
}

data class TelegramPairStartResult(
    val pairCode: String,
    val botUsername: String,
    val inviteUrl: String
)

data class TelegramPairStatusResult(
    val paired: Boolean,
    val chatId: String = "",
    val partnerToken: String = "",
    val displayName: String = "",
    val username: String = ""
)

enum class OtpVerifyResult {
    VALID,
    INVALID,
    EXPIRED,
    TOO_MANY_ATTEMPTS,
    NOT_SENT
}

data class OtpSession(
    val codeHash: String,
    val expiresAtMs: Long,
    val sentAtMs: Long,
    val attempts: Int = 0
)

/**
 * Pure JVM-testable rules for OTP generation, verification, rate-limiting,
 * relay payload formatting/parsing, and destination validation/masking.
 */
object OtpRules {
    const val OTP_LENGTH = 6
    const val OTP_TTL_MS = 5 * 60_000L
    const val RESEND_COOLDOWN_MS = 30_000L
    const val MAX_ATTEMPTS = 5
    private const val OTP_SALT = "savegaze_otp_v1:"

    private val EMAIL_REGEX = Regex("""^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]{2,}$""")
    private val CHAT_ID_REGEX = Regex("""^-?\d{5,20}$""")

    private val secureRandom = SecureRandom()

    fun generateOtpCode(): String = (100_000 + secureRandom.nextInt(900_000)).toString()

    fun hashOtp(code: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((OTP_SALT + code.trim()).toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun createSession(code: String, nowMs: Long = System.currentTimeMillis()): OtpSession {
        return OtpSession(
            codeHash = hashOtp(code),
            expiresAtMs = nowMs + OTP_TTL_MS,
            sentAtMs = nowMs,
            attempts = 0
        )
    }

    fun verify(
        input: String,
        session: OtpSession?,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<OtpVerifyResult, OtpSession?> {
        if (session == null) return OtpVerifyResult.NOT_SENT to null
        if (nowMs > session.expiresAtMs) return OtpVerifyResult.EXPIRED to null
        if (session.attempts >= MAX_ATTEMPTS) return OtpVerifyResult.TOO_MANY_ATTEMPTS to session

        val cleaned = input.trim()
        val expectedBytes = session.codeHash.toByteArray(StandardCharsets.UTF_8)
        val actualBytes = hashOtp(cleaned).toByteArray(StandardCharsets.UTF_8)
        if (cleaned.length == OTP_LENGTH && MessageDigest.isEqual(expectedBytes, actualBytes)) {
            return OtpVerifyResult.VALID to null
        }

        val updated = session.copy(attempts = session.attempts + 1)
        return if (updated.attempts >= MAX_ATTEMPTS) {
            OtpVerifyResult.TOO_MANY_ATTEMPTS to updated
        } else {
            OtpVerifyResult.INVALID to updated
        }
    }

    fun canResend(session: OtpSession?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (session == null) return true
        return (nowMs - session.sentAtMs) >= RESEND_COOLDOWN_MS
    }

    fun resendCooldownRemainingSec(session: OtpSession?, nowMs: Long = System.currentTimeMillis()): Int {
        if (session == null) return 0
        val remMs = (session.sentAtMs + RESEND_COOLDOWN_MS) - nowMs
        return if (remMs <= 0L) 0 else ((remMs + 999L) / 1000L).toInt()
    }

    fun isValidEmail(email: String): Boolean {
        val trimmed = email.trim()
        return trimmed.length <= 254 && EMAIL_REGEX.matches(trimmed)
    }

    fun isValidEmailConfig(config: EmailOtpConfig): Boolean =
        config.verified && isValidEmail(config.recipientEmail)

    fun isValidTelegramConfig(config: TelegramOtpConfig): Boolean {
        val chatId = config.chatId.trim()
        val token = config.partnerToken.trim()
        val dotIdx = token.indexOf('.')
        return CHAT_ID_REGEX.matches(chatId) &&
            token.length >= 24 &&
            dotIdx > 0 &&
            dotIdx < token.length - 8 &&
            !token.any { it.isWhitespace() }
    }

    fun requiresCurrentEmailVerification(current: EmailOtpConfig, newEmail: String): Boolean {
        if (!current.isValid) return false
        val target = newEmail.trim()
        return target.isNotEmpty() && !target.equals(current.recipientEmail.trim(), ignoreCase = true)
    }

    fun mapActionToRelayKey(actionTitle: String): String {
        val t = actionTitle.lowercase(Locale.US)
        return when {
            "uninstall" in t || "admin" in t || "tamper" in t -> "uninstall"
            "disable" in t || "stop" in t || "remove" in t || "unblock" in t || "disconnect" in t -> "disable_protection"
            "test" in t || "setup" in t || "verify" in t -> "setup"
            "switch" in t || "change" in t || "update" in t -> "change_settings"
            "unlock" in t || "settings" in t -> "unlock"
            else -> "change_settings"
        }
    }

    fun buildRelayOtpSendJson(
        provider: String,
        kind: String,
        action: String,
        code: String,
        target: String,
        partnerToken: String? = null
    ): String {
        val sb = StringBuilder(192)
        sb.append('{')
        sb.append("\"provider\":\"").append(escapeJson(provider)).append("\",")
        sb.append("\"kind\":\"").append(escapeJson(kind)).append("\",")
        sb.append("\"action\":\"").append(escapeJson(action)).append("\",")
        sb.append("\"code\":\"").append(escapeJson(code.trim())).append("\",")
        sb.append("\"target\":\"").append(escapeJson(target.trim())).append('"')
        if (!partnerToken.isNullOrBlank()) {
            sb.append(",\"partnerToken\":\"").append(escapeJson(partnerToken.trim())).append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    /**
     * Pure-Kotlin JSON string value extractor (avoids org.json in local JVM unit tests).
     */
    fun extractJsonString(json: String, key: String): String? {
        val keyPattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"")
        val match = keyPattern.find(json) ?: return null
        var i = match.range.last + 1
        val sb = StringBuilder()
        while (i < json.length) {
            val ch = json[i]
            if (ch == '"') return sb.toString()
            if (ch == '\\' && i + 1 < json.length) {
                i++
                when (val esc = json[i]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 4 < json.length) {
                            val hex = json.substring(i + 1, i + 5)
                            val cp = hex.toIntOrNull(16)
                            if (cp != null) {
                                sb.append(cp.toChar())
                                i += 4
                            }
                        }
                    }
                    else -> sb.append(esc)
                }
            } else {
                sb.append(ch)
            }
            i++
        }
        return null
    }

    fun extractJsonBoolean(json: String, key: String): Boolean? {
        val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(true|false)\\b")
        return when (pattern.find(json)?.groupValues?.getOrNull(1)) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    fun maskEmail(email: String): String {
        val trimmed = email.trim()
        val at = trimmed.indexOf('@')
        if (at <= 1) return trimmed
        val user = trimmed.substring(0, at)
        val domain = trimmed.substring(at)
        val prefix = user.take(2)
        return "$prefix***$domain"
    }

    fun maskChatId(chatId: String): String {
        val trimmed = chatId.trim()
        if (trimmed.length <= 4) return trimmed
        return "${trimmed.take(2)}***${trimmed.takeLast(2)}"
    }

    private fun escapeJson(s: String): String = buildString(s.length + 12) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}

/**
 * Encrypts sensitive OTP tokens (signed Telegram partnerToken) using Android Keystore AES-256-GCM.
 */
object CredentialCrypto {
    private const val KEY_ALIAS = "savegaze_otp_creds_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREFIX = "enc1:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            plainText
        }
    }

    fun decrypt(stored: String?): String {
        if (stored.isNullOrEmpty()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        return try {
            val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= IV_LEN) return ""
            val iv = raw.copyOfRange(0, IV_LEN)
            val cipherBytes = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}

/**
 * Zero-dependency HTTPS client for SaveGaze's Cloudflare Worker OTP relay (`savegaze-otp-relay`).
 */
object OtpDeliveryClient {
    private const val TIMEOUT_MS = 12_000

    suspend fun startTelegramPairing(
        baseUrl: String = DEFAULT_OTP_RELAY_URL
    ): Result<TelegramPairStartResult> = withContext(Dispatchers.IO) {
        requestJson(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/telegram/pair-start",
            jsonBody = "{}"
        ).mapCatching { body ->
            val ok = OtpRules.extractJsonBoolean(body, "ok") == true
            val pairCode = OtpRules.extractJsonString(body, "pairCode").orEmpty()
            val botUsername = OtpRules.extractJsonString(body, "botUsername").orEmpty()
            val inviteUrl = OtpRules.extractJsonString(body, "inviteUrl").orEmpty()
            if (!ok || pairCode.isBlank() || inviteUrl.isBlank()) {
                val err = OtpRules.extractJsonString(body, "error")
                throw IllegalStateException(err ?: "Could not create Telegram invite link.")
            }
            TelegramPairStartResult(
                pairCode = pairCode,
                botUsername = botUsername,
                inviteUrl = inviteUrl
            )
        }
    }

    suspend fun checkTelegramPairStatus(
        pairCode: String,
        baseUrl: String = DEFAULT_OTP_RELAY_URL
    ): Result<TelegramPairStatusResult> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(pairCode.trim(), "UTF-8")
        requestJson(
            method = "GET",
            urlStr = "${baseUrl.trimEnd('/')}/v1/telegram/pair-status?code=$encoded",
            jsonBody = null
        ).mapCatching { body ->
            val paired = OtpRules.extractJsonBoolean(body, "paired") == true
            if (!paired) {
                TelegramPairStatusResult(paired = false)
            } else {
                val chatId = OtpRules.extractJsonString(body, "chatId").orEmpty()
                val partnerToken = OtpRules.extractJsonString(body, "partnerToken").orEmpty()
                val displayName = OtpRules.extractJsonString(body, "name").orEmpty()
                val username = OtpRules.extractJsonString(body, "username").orEmpty()
                if (chatId.isBlank() || partnerToken.isBlank()) {
                    throw IllegalStateException("Telegram pairing response was incomplete.")
                }
                TelegramPairStatusResult(
                    paired = true,
                    chatId = chatId,
                    partnerToken = partnerToken,
                    displayName = displayName,
                    username = username
                )
            }
        }
    }

    suspend fun sendEmailOtp(
        recipientEmail: String,
        code: String,
        actionTitle: String,
        isSetup: Boolean = false,
        baseUrl: String = DEFAULT_OTP_RELAY_URL
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanEmail = recipientEmail.trim()
        if (!OtpRules.isValidEmail(cleanEmail)) {
            return@withContext Result.failure(IllegalStateException("Enter a valid email address."))
        }
        val payload = OtpRules.buildRelayOtpSendJson(
            provider = "email",
            kind = if (isSetup) "setup_otp" else "approval_otp",
            action = if (isSetup) "setup" else OtpRules.mapActionToRelayKey(actionTitle),
            code = code,
            target = cleanEmail
        )
        requestJson(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/otp/send",
            jsonBody = payload
        ).mapCatching { body ->
            if (OtpRules.extractJsonBoolean(body, "ok") != true) {
                val err = OtpRules.extractJsonString(body, "error")
                throw IllegalStateException(err ?: "Could not send Email OTP.")
            }
        }
    }

    suspend fun sendTelegramOtp(
        config: TelegramOtpConfig,
        code: String,
        actionTitle: String,
        isSetup: Boolean = false,
        baseUrl: String = DEFAULT_OTP_RELAY_URL
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!config.isValid) {
            return@withContext Result.failure(IllegalStateException("Telegram OTP is not connected yet."))
        }
        val payload = OtpRules.buildRelayOtpSendJson(
            provider = "telegram",
            kind = if (isSetup) "setup_otp" else "approval_otp",
            action = if (isSetup) "setup" else OtpRules.mapActionToRelayKey(actionTitle),
            code = code,
            target = config.chatId,
            partnerToken = config.partnerToken
        )
        requestJson(
            method = "POST",
            urlStr = "${baseUrl.trimEnd('/')}/v1/otp/send",
            jsonBody = payload
        ).mapCatching { body ->
            if (OtpRules.extractJsonBoolean(body, "ok") != true) {
                val err = OtpRules.extractJsonString(body, "error")
                throw IllegalStateException(err ?: "Could not send Telegram OTP.")
            }
        }
    }

    private fun requestJson(
        method: String,
        urlStr: String,
        jsonBody: String?
    ): Result<String> {
        var conn: HttpsURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(StandardCharsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status in 200..299) {
                Result.success(resp)
            } else {
                val err = OtpRules.extractJsonString(resp, "error")
                Result.failure(
                    IllegalStateException(err ?: "OTP relay request failed (HTTP $status).")
                )
            }
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException("Could not reach SaveGaze OTP relay: ${e.message ?: "check internet connection"}")
            )
        } finally {
            conn?.disconnect()
        }
    }
}
