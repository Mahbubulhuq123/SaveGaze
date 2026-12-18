using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace SaveGaze.Core;

public enum UnlockMethod
{
    PasswordAndSentence,
    EmailOtp,
    TelegramOtp
}

public sealed record EmailOtpConfig(
    string RecipientEmail = "",
    bool Verified = false)
{
    public bool IsValid => OtpRules.IsValidEmailConfig(this);
    public string MaskedRecipient() => OtpRules.MaskEmail(RecipientEmail);
}

public sealed record TelegramOtpConfig(
    string ChatId = "",
    string PartnerToken = "",
    string DisplayName = "",
    string Username = "")
{
    public bool IsValid => OtpRules.IsValidTelegramConfig(this);
    public string MaskedChatId() => OtpRules.MaskChatId(ChatId);

    public string DisplayLabel()
    {
        if (!string.IsNullOrWhiteSpace(Username)) return Username.StartsWith('@') ? Username : "@" + Username;
        if (!string.IsNullOrWhiteSpace(DisplayName)) return $"{DisplayName} ({MaskedChatId()})";
        return $"Chat {MaskedChatId()}";
    }
}

public sealed record TelegramPairStartResult(
    string PairCode,
    string BotUsername,
    string InviteUrl
);

public sealed record TelegramPairStatusResult(
    bool Paired,
    string ChatId = "",
    string PartnerToken = "",
    string DisplayName = "",
    string Username = ""
);

public enum OtpVerifyResult
{
    Valid,
    Invalid,
    Expired,
    TooManyAttempts,
    NotSent
}

public sealed record OtpSession(
    string CodeHash,
    long ExpiresAtMs,
    long SentAtMs,
    int Attempts = 0
);

/// <summary>
/// Pure rules for 6-digit OTP generation, constant-time verification, resend cooldowns,
/// destination validation/masking, and Cloudflare Worker relay JSON payloads.
/// </summary>
public static partial class OtpRules
{
    public const string DefaultOtpRelayUrl = "https://savegaze-otp-relay.focusguard-app.workers.dev";
    public const int OtpLength = 6;
    public const long OtpTtlMs = 5L * 60_000L;
    public const long ResendCooldownMs = 30_000L;
    public const int MaxAttempts = 5;
    private const string OtpSalt = "savegaze_otp_v1:";

    [GeneratedRegex(@"^[^\s@<>]+@[^\s@<>]+\.[^\s@<>]{2,}$", RegexOptions.CultureInvariant)]
    private static partial Regex EmailRegex();

    [GeneratedRegex(@"^-?\d{5,20}$", RegexOptions.CultureInvariant)]
    private static partial Regex ChatIdRegex();

    public static string GenerateOtpCode() =>
        RandomNumberGenerator.GetInt32(100_000, 1_000_000).ToString();

    public static string HashOtp(string code)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(OtpSalt + (code ?? "").Trim());
        byte[] hash = SHA256.HashData(bytes);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static OtpSession CreateSession(string code, long? nowMs = null)
    {
        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return new OtpSession(
            CodeHash: HashOtp(code),
            ExpiresAtMs: now + OtpTtlMs,
            SentAtMs: now,
            Attempts: 0);
    }

    public static (OtpVerifyResult Result, OtpSession? UpdatedSession) Verify(
        string input,
        OtpSession? session,
        long? nowMs = null)
    {
        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (session == null) return (OtpVerifyResult.NotSent, null);
        if (now > session.ExpiresAtMs) return (OtpVerifyResult.Expired, null);
        if (session.Attempts >= MaxAttempts) return (OtpVerifyResult.TooManyAttempts, session);

        string cleaned = (input ?? "").Trim();
        byte[] expectedBytes = Encoding.UTF8.GetBytes(session.CodeHash);
        byte[] actualBytes = Encoding.UTF8.GetBytes(HashOtp(cleaned));
        if (cleaned.Length == OtpLength && CryptographicOperations.FixedTimeEquals(expectedBytes, actualBytes))
        {
            return (OtpVerifyResult.Valid, null);
        }

        var updated = session with { Attempts = session.Attempts + 1 };
        return updated.Attempts >= MaxAttempts
            ? (OtpVerifyResult.TooManyAttempts, updated)
            : (OtpVerifyResult.Invalid, updated);
    }

    public static bool CanResend(OtpSession? session, long? nowMs = null)
    {
        if (session == null) return true;
        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return (now - session.SentAtMs) >= ResendCooldownMs;
    }

    public static int ResendCooldownRemainingSec(OtpSession? session, long? nowMs = null)
    {
        if (session == null) return 0;
        long now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        long remMs = (session.SentAtMs + ResendCooldownMs) - now;
        return remMs <= 0L ? 0 : (int)((remMs + 999L) / 1000L);
    }

    public static bool IsValidEmail(string? email)
    {
        string trimmed = (email ?? "").Trim();
        return trimmed.Length <= 254 && EmailRegex().IsMatch(trimmed);
    }

    public static bool IsValidEmailConfig(EmailOtpConfig config) =>
        config.Verified && IsValidEmail(config.RecipientEmail);

    public static bool IsValidTelegramConfig(TelegramOtpConfig config)
    {
        string chatId = (config.ChatId ?? "").Trim();
        string token = (config.PartnerToken ?? "").Trim();
        int dotIdx = token.IndexOf('.');
        return ChatIdRegex().IsMatch(chatId) &&
               token.Length >= 24 &&
               dotIdx > 0 &&
               dotIdx < token.Length - 8 &&
               !token.Any(char.IsWhiteSpace);
    }

    /// <summary>
    /// Changing OR removing an already-verified email ALWAYS requires verifying a 6-digit code
    /// sent to the current verified email first (even when Uninstall Protection is OFF).
    /// </summary>
    public static bool RequiresCurrentEmailVerification(EmailOtpConfig current, string newEmail)
    {
        if (!current.IsValid) return false;
        string target = (newEmail ?? "").Trim();
        return !string.Equals(target, current.RecipientEmail.Trim(), StringComparison.OrdinalIgnoreCase);
    }

    public static string MapActionToRelayKey(string actionTitle)
    {
        string t = (actionTitle ?? "").ToLowerInvariant();
        if (t.Contains("uninstall") || t.Contains("admin") || t.Contains("tamper")) return "uninstall";
        if (t.Contains("disable") || t.Contains("stop") || t.Contains("remove") || t.Contains("unblock") || t.Contains("disconnect") || t.Contains("pause"))
            return "disable_protection";
        if (t.Contains("test") || t.Contains("setup") || t.Contains("verify")) return "setup";
        if (t.Contains("switch") || t.Contains("change") || t.Contains("update")) return "change_settings";
        if (t.Contains("unlock") || t.Contains("settings")) return "unlock";
        return "change_settings";
    }

    public static string BuildRelayOtpSendJson(
        string provider,
        string kind,
        string action,
        string code,
        string target,
        string? partnerToken = null)
    {
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WriteString("provider", provider);
            writer.WriteString("kind", kind);
            writer.WriteString("action", action);
            writer.WriteString("code", (code ?? "").Trim());
            writer.WriteString("target", (target ?? "").Trim());
            if (!string.IsNullOrWhiteSpace(partnerToken))
            {
                writer.WriteString("partnerToken", partnerToken.Trim());
            }
            writer.WriteEndObject();
        }
        return Encoding.UTF8.GetString(ms.ToArray());
    }

    public static string MaskEmail(string? email)
    {
        string trimmed = (email ?? "").Trim();
        int at = trimmed.IndexOf('@');
        if (at <= 1) return trimmed;
        string prefix = trimmed[..Math.Min(2, at)];
        return $"{prefix}***{trimmed[at..]}";
    }

    public static string MaskChatId(string? chatId)
    {
        string trimmed = (chatId ?? "").Trim();
        if (trimmed.Length <= 4) return trimmed;
        return $"{trimmed[..2]}***{trimmed[^2..]}";
    }
}
