package com.savegaze.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpAuthRulesTest {

    @Test
    fun generatesSixDigitOtpAndVerifiesSessionWithExpiryAndAttemptLockout() {
        val code = OtpRules.generateOtpCode()
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })

        val t0 = 1_700_000_000_000L
        var session: OtpSession? = OtpRules.createSession(code, t0)
        assertNotNull(session)

        // Wrong code increments attempt count
        val (bad1, s1) = OtpRules.verify("000000", session, t0 + 10_000L)
        assertEquals(OtpVerifyResult.INVALID, bad1)
        assertEquals(1, s1?.attempts)

        // Valid code succeeds before expiry
        val (good, sGood) = OtpRules.verify(code, s1, t0 + 20_000L)
        assertEquals(OtpVerifyResult.VALID, good)
        assertNull(sGood)

        // Expired session fails cleanly
        val (expired, _) = OtpRules.verify(code, session, t0 + OtpRules.OTP_TTL_MS + 1L)
        assertEquals(OtpVerifyResult.EXPIRED, expired)

        // 5 consecutive wrong attempts lock out session
        session = OtpRules.createSession("654321", t0)
        for (i in 1..4) {
            val (res, updated) = OtpRules.verify("111111", session, t0 + i * 1_000L)
            assertEquals(OtpVerifyResult.INVALID, res)
            session = updated
        }
        val (fifth, _) = OtpRules.verify("111111", session, t0 + 6_000L)
        assertEquals(OtpVerifyResult.TOO_MANY_ATTEMPTS, fifth)
    }

    @Test
    fun enforcesResendCooldownAndValidatesZeroSetupEmailAndTelegramConfigs() {
        val t0 = 1_700_000_000_000L
        val session = OtpRules.createSession("123456", t0)
        assertFalse(OtpRules.canResend(session, t0 + 10_000L))
        assertEquals(20, OtpRules.resendCooldownRemainingSec(session, t0 + 10_000L))
        assertTrue(OtpRules.canResend(session, t0 + OtpRules.RESEND_COOLDOWN_MS))

        val unverifiedEmail = EmailOtpConfig(recipientEmail = "partner@example.com", verified = false)
        assertFalse("Unverified email must not be selectable for unlock", unverifiedEmail.isValid)

        val validEmail = unverifiedEmail.copy(verified = true)
        assertTrue(validEmail.isValid)
        assertEquals("pa***@example.com", validEmail.maskedRecipient())

        assertFalse(EmailOtpConfig(recipientEmail = "not-an-email", verified = true).isValid)

        val validTg = TelegramOtpConfig(
            chatId = "987654321",
            partnerToken = "c2ctdGc6OTg3NjU0MzIx.abcdef0123456789abcdef0123456789",
            displayName = "Ali",
            username = "@ali_sg"
        )
        assertTrue(validTg.isValid)
        assertEquals("98***21", validTg.maskedChatId())
        assertEquals("@ali_sg", validTg.displayLabel())
        assertEquals("Ali (98***21)", validTg.copy(username = "").displayLabel())

        assertFalse(TelegramOtpConfig(chatId = "987654321", partnerToken = "missing-dot").isValid)
        assertFalse(TelegramOtpConfig(chatId = "abc", partnerToken = validTg.partnerToken).isValid)
    }

    @Test
    fun mapsActionTitlesAndBuildsAndParsesRelayJsonPayloads() {
        assertEquals("uninstall", OtpRules.mapActionToRelayKey("Deactivate Device Admin"))
        assertEquals("uninstall", OtpRules.mapActionToRelayKey("Disable Uninstall & Tamper Shield"))
        assertEquals("disable_protection", OtpRules.mapActionToRelayKey("Disable Website Blocker"))
        assertEquals("unlock", OtpRules.mapActionToRelayKey("Unlock Android Settings (60s)"))
        assertEquals("setup", OtpRules.mapActionToRelayKey("Test Telegram OTP Setup"))
        assertEquals("change_settings", OtpRules.mapActionToRelayKey("Switch Unlock Method"))

        val emailJson = OtpRules.buildRelayOtpSendJson(
            provider = "email",
            kind = "setup_otp",
            action = "setup",
            code = "482910",
            target = "user@example.com"
        )
        assertEquals(
            """{"provider":"email","kind":"setup_otp","action":"setup","code":"482910","target":"user@example.com"}""",
            emailJson
        )

        val tgJson = OtpRules.buildRelayOtpSendJson(
            provider = "telegram",
            kind = "approval_otp",
            action = "uninstall",
            code = "123456",
            target = "987654321",
            partnerToken = "payload.sig123456789"
        )
        assertTrue(tgJson.contains(""""partnerToken":"payload.sig123456789""""))

        val pairStatusResp = """{"ok":true,"paired":true,"chatId":"987654321","name":"Ali \"SG\"","username":"@ali_sg","partnerToken":"abc.1234567890"}"""
        assertEquals(true, OtpRules.extractJsonBoolean(pairStatusResp, "ok"))
        assertEquals(true, OtpRules.extractJsonBoolean(pairStatusResp, "paired"))
        assertEquals("987654321", OtpRules.extractJsonString(pairStatusResp, "chatId"))
        assertEquals("""Ali "SG"""", OtpRules.extractJsonString(pairStatusResp, "name"))
        assertEquals("@ali_sg", OtpRules.extractJsonString(pairStatusResp, "username"))
        assertEquals("abc.1234567890", OtpRules.extractJsonString(pairStatusResp, "partnerToken"))

        val errorResp = """{"error":"Invite link expired.\nGenerate a new one."}"""
        assertEquals("Invite link expired.\nGenerate a new one.", OtpRules.extractJsonString(errorResp, "error"))
    }

    @Test
    fun requiresCurrentEmailVerificationOnlyWhenReplacingVerifiedEmail() {
        val unverified = EmailOtpConfig(recipientEmail = "old@example.com", verified = false)
        assertFalse(OtpRules.requiresCurrentEmailVerification(unverified, "new@example.com"))

        val empty = EmailOtpConfig()
        assertFalse(OtpRules.requiresCurrentEmailVerification(empty, "new@example.com"))

        val verified = EmailOtpConfig(recipientEmail = "old@example.com", verified = true)
        assertTrue(OtpRules.requiresCurrentEmailVerification(verified, "new@example.com"))
        assertFalse(OtpRules.requiresCurrentEmailVerification(verified, " OLD@EXAMPLE.COM "))
        assertFalse(OtpRules.requiresCurrentEmailVerification(verified, "   "))
    }
}
