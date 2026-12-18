using System.Net.Http.Headers;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

/// <summary>
/// Windows DPAPI encryption (CryptProtectData / CryptUnprotectData, CurrentUser scope) with zero external NuGet packages.
/// Protects signed Telegram partnerToken at rest inside config.json.
/// </summary>
public static class DpapiCrypto
{
    private const string Prefix = "dpapi1:";
    private const int CryptProtectUiForbidden = 0x1;
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("savegaze_dpapi_v1");

    [StructLayout(LayoutKind.Sequential)]
    private struct DataBlob
    {
        public int CbData;
        public IntPtr PbData;
    }

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptProtectData(
        ref DataBlob pDataIn,
        string? szDataDescr,
        ref DataBlob pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        int dwFlags,
        out DataBlob pDataOut);

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptUnprotectData(
        ref DataBlob pDataIn,
        IntPtr ppszDataDescr,
        ref DataBlob pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        int dwFlags,
        out DataBlob pDataOut);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr LocalFree(IntPtr hMem);

    public static string Encrypt(string plainText)
    {
        if (string.IsNullOrEmpty(plainText)) return "";
        byte[] plainBytes = Encoding.UTF8.GetBytes(plainText);
        var inBlob = default(DataBlob);
        var entBlob = default(DataBlob);
        var outBlob = default(DataBlob);
        try
        {
            inBlob = AllocBlob(plainBytes);
            entBlob = AllocBlob(Entropy);
            if (!CryptProtectData(ref inBlob, "SaveGazeOTP", ref entBlob, IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, out outBlob))
            {
                throw new InvalidOperationException($"DPAPI CryptProtectData failed (Win32={Marshal.GetLastWin32Error()}).");
            }
            byte[] encrypted = new byte[outBlob.CbData];
            Marshal.Copy(outBlob.PbData, encrypted, 0, outBlob.CbData);
            return Prefix + Convert.ToBase64String(encrypted);
        }
        finally
        {
            if (inBlob.PbData != IntPtr.Zero) Marshal.FreeHGlobal(inBlob.PbData);
            if (entBlob.PbData != IntPtr.Zero) Marshal.FreeHGlobal(entBlob.PbData);
            if (outBlob.PbData != IntPtr.Zero) LocalFree(outBlob.PbData);
        }
    }

    public static string Decrypt(string? stored)
    {
        if (string.IsNullOrWhiteSpace(stored)) return "";
        if (!stored.StartsWith(Prefix, StringComparison.Ordinal)) return stored;

        var inBlob = default(DataBlob);
        var entBlob = default(DataBlob);
        var outBlob = default(DataBlob);
        try
        {
            byte[] cipherBytes = Convert.FromBase64String(stored[Prefix.Length..]);
            if (cipherBytes.Length == 0) return "";
            inBlob = AllocBlob(cipherBytes);
            entBlob = AllocBlob(Entropy);
            if (!CryptUnprotectData(ref inBlob, IntPtr.Zero, ref entBlob, IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, out outBlob))
            {
                return "";
            }
            byte[] plain = new byte[outBlob.CbData];
            Marshal.Copy(outBlob.PbData, plain, 0, outBlob.CbData);
            return Encoding.UTF8.GetString(plain);
        }
        catch
        {
            return "";
        }
        finally
        {
            if (inBlob.PbData != IntPtr.Zero) Marshal.FreeHGlobal(inBlob.PbData);
            if (entBlob.PbData != IntPtr.Zero) Marshal.FreeHGlobal(entBlob.PbData);
            if (outBlob.PbData != IntPtr.Zero) LocalFree(outBlob.PbData);
        }
    }

    private static DataBlob AllocBlob(byte[] bytes)
    {
        IntPtr ptr = Marshal.AllocHGlobal(bytes.Length);
        Marshal.Copy(bytes, 0, ptr, bytes.Length);
        return new DataBlob { CbData = bytes.Length, PbData = ptr };
    }
}

/// <summary>
/// Zero-setup HTTPS client for SaveGaze's shared Cloudflare Worker OTP relay (`savegaze-otp-relay`).
/// Strictly fail-closed on network errors, timeouts, non-2xx responses, or ok != true.
/// </summary>
public static class OtpDeliveryClient
{
    private static readonly HttpClient Http = CreateClient();

    private static HttpClient CreateClient()
    {
        var c = new HttpClient { Timeout = TimeSpan.FromSeconds(12) };
        c.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
        c.DefaultRequestHeaders.UserAgent.ParseAdd($"SaveGazePC/{BrandConfig.AppVersion}");
        return c;
    }

    public static TelegramOtpConfig GetTelegramConfig(AppConfig cfg) =>
        new(
            ChatId: cfg.TelegramChatId,
            PartnerToken: DpapiCrypto.Decrypt(cfg.TelegramPartnerTokenEncrypted),
            DisplayName: cfg.TelegramDisplayName,
            Username: cfg.TelegramUsername);

    public static async Task<(bool Ok, TelegramPairStartResult? Data, string Error)> StartTelegramPairingAsync(
        string baseUrl = OtpRules.DefaultOtpRelayUrl)
    {
        var (ok, body, err) = await RequestJsonAsync(HttpMethod.Post, $"{baseUrl.TrimEnd('/')}/v1/telegram/pair-start", "{}");
        if (!ok) return (false, null, err);

        try
        {
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            bool respOk = root.TryGetProperty("ok", out var okEl) && okEl.ValueKind == JsonValueKind.True;
            string pairCode = GetString(root, "pairCode");
            string botUsername = GetString(root, "botUsername");
            string inviteUrl = GetString(root, "inviteUrl");
            if (!respOk || string.IsNullOrWhiteSpace(pairCode) || string.IsNullOrWhiteSpace(inviteUrl))
            {
                string apiErr = GetString(root, "error");
                return (false, null, string.IsNullOrWhiteSpace(apiErr) ? "Could not create Telegram invite link." : apiErr);
            }
            return (true, new TelegramPairStartResult(pairCode, botUsername, inviteUrl), "");
        }
        catch (Exception ex)
        {
            return (false, null, $"Invalid relay response: {ex.Message}");
        }
    }

    public static async Task<(bool Ok, TelegramPairStatusResult? Data, string Error)> CheckTelegramPairStatusAsync(
        string pairCode,
        string baseUrl = OtpRules.DefaultOtpRelayUrl)
    {
        string encoded = Uri.EscapeDataString((pairCode ?? "").Trim());
        var (ok, body, err) = await RequestJsonAsync(HttpMethod.Get, $"{baseUrl.TrimEnd('/')}/v1/telegram/pair-status?code={encoded}", null);
        if (!ok) return (false, null, err);

        try
        {
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            bool paired = root.TryGetProperty("paired", out var pEl) && pEl.ValueKind == JsonValueKind.True;
            if (!paired) return (true, new TelegramPairStatusResult(false), "");

            string chatId = GetString(root, "chatId");
            string partnerToken = GetString(root, "partnerToken");
            string displayName = GetString(root, "name");
            string username = GetString(root, "username");
            if (string.IsNullOrWhiteSpace(chatId) || string.IsNullOrWhiteSpace(partnerToken))
            {
                return (false, null, "Telegram pairing response was incomplete.");
            }
            return (true, new TelegramPairStatusResult(true, chatId, partnerToken, displayName, username), "");
        }
        catch (Exception ex)
        {
            return (false, null, $"Invalid relay response: {ex.Message}");
        }
    }

    public static async Task<(bool Ok, string Error)> SendEmailOtpAsync(
        string recipientEmail,
        string code,
        string actionTitle,
        bool isSetup = false,
        string baseUrl = OtpRules.DefaultOtpRelayUrl)
    {
        string cleanEmail = (recipientEmail ?? "").Trim();
        if (!OtpRules.IsValidEmail(cleanEmail))
        {
            return (false, "Enter a valid email address.");
        }

        string payload = OtpRules.BuildRelayOtpSendJson(
            provider: "email",
            kind: isSetup ? "setup_otp" : "approval_otp",
            action: isSetup ? "setup" : OtpRules.MapActionToRelayKey(actionTitle),
            code: code,
            target: cleanEmail);

        var (ok, body, err) = await RequestJsonAsync(HttpMethod.Post, $"{baseUrl.TrimEnd('/')}/v1/otp/send", payload);
        if (!ok) return (false, err);

        try
        {
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("ok", out var okEl) && okEl.ValueKind == JsonValueKind.True)
            {
                return (true, "");
            }
            string apiErr = GetString(doc.RootElement, "error");
            return (false, string.IsNullOrWhiteSpace(apiErr) ? "Could not send Email OTP." : apiErr);
        }
        catch
        {
            return (false, "Unexpected response from OTP relay.");
        }
    }

    public static async Task<(bool Ok, string Error)> SendTelegramOtpAsync(
        TelegramOtpConfig config,
        string code,
        string actionTitle,
        bool isSetup = false,
        string baseUrl = OtpRules.DefaultOtpRelayUrl)
    {
        if (!config.IsValid)
        {
            return (false, "Telegram OTP is not connected yet.");
        }

        string payload = OtpRules.BuildRelayOtpSendJson(
            provider: "telegram",
            kind: isSetup ? "setup_otp" : "approval_otp",
            action: isSetup ? "setup" : OtpRules.MapActionToRelayKey(actionTitle),
            code: code,
            target: config.ChatId,
            partnerToken: config.PartnerToken);

        var (ok, body, err) = await RequestJsonAsync(HttpMethod.Post, $"{baseUrl.TrimEnd('/')}/v1/otp/send", payload);
        if (!ok) return (false, err);

        try
        {
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("ok", out var okEl) && okEl.ValueKind == JsonValueKind.True)
            {
                return (true, "");
            }
            string apiErr = GetString(doc.RootElement, "error");
            return (false, string.IsNullOrWhiteSpace(apiErr) ? "Could not send Telegram OTP." : apiErr);
        }
        catch
        {
            return (false, "Unexpected response from OTP relay.");
        }
    }

    private static async Task<(bool Ok, string Body, string Error)> RequestJsonAsync(
        HttpMethod method,
        string url,
        string? jsonBody)
    {
        try
        {
            using var req = new HttpRequestMessage(method, url);
            if (jsonBody != null)
            {
                req.Content = new StringContent(jsonBody, Encoding.UTF8, "application/json");
            }
            using var resp = await Http.SendAsync(req);
            string body = await resp.Content.ReadAsStringAsync();
            if (resp.IsSuccessStatusCode)
            {
                return (true, body, "");
            }
            string apiErr = "";
            try
            {
                using var doc = JsonDocument.Parse(body);
                apiErr = GetString(doc.RootElement, "error");
            }
            catch { }
            return (false, body, string.IsNullOrWhiteSpace(apiErr) ? $"OTP relay request failed (HTTP {(int)resp.StatusCode})." : apiErr);
        }
        catch (Exception ex)
        {
            return (false, "", $"Could not reach SaveGaze OTP relay: {ex.Message}");
        }
    }

    private static string GetString(JsonElement root, string key) =>
        root.TryGetProperty(key, out var el) && el.ValueKind == JsonValueKind.String ? (el.GetString() ?? "") : "";
}
