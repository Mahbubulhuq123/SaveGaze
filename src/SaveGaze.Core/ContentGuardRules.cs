using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace SaveGaze.Core;

public sealed record BlockDecision(bool Blocked, string Reason = "", string MatchedItem = "");

public sealed record CrossBlockUpdate(
    IReadOnlyList<long> Timestamps,
    long LockoutUntilMs,
    bool TriggeredLockout
);

public static class ContentGuardRules
{
    public const int CrossBlockLimit = 5;
    public const long CrossBlockWindowMs = 10 * 60 * 1000L;
    public const long LockoutDurationMs = 5 * 60 * 1000L;
    public const int ChallengeSeconds = 40;

    public static string NormalizeHost(string rawHostOrUrl)
    {
        if (string.IsNullOrWhiteSpace(rawHostOrUrl)) return "";
        string s = rawHostOrUrl.Trim().ToLowerInvariant();
        if (s.StartsWith("https://")) s = s["https://".Length..];
        else if (s.StartsWith("http://")) s = s["http://".Length..];

        int cut = s.IndexOfAny(['/', '?', '#']);
        if (cut >= 0) s = s[..cut];
        int port = s.IndexOf(':');
        if (port >= 0) s = s[..port];

        if (s.StartsWith("www.")) s = s["www.".Length..];
        return s.TrimEnd('.');
    }

    public static HashSet<string> BuildActiveDomains(
        IEnumerable<string> customWebsites,
        bool blockSocialDistractions = false)
    {
        var result = new HashSet<string>(ContentGuardLists.DefaultAdultDomains, StringComparer.OrdinalIgnoreCase);
        foreach (string g in ContentGuardLists.GamblingDomains) result.Add(g);
        if (blockSocialDistractions)
        {
            foreach (string s in ContentGuardLists.OptionalSocialDomains) result.Add(s);
        }
        foreach (string site in customWebsites)
        {
            string clean = NormalizeHost(site);
            if (!string.IsNullOrEmpty(clean)) result.Add(clean);
        }
        return result;
    }

    public static string? IsDomainBlocked(string hostOrUrl, IReadOnlySet<string> blockedDomains)
    {
        string host = NormalizeHost(hostOrUrl);
        if (string.IsNullOrEmpty(host) || !host.Contains('.')) return null;

        foreach (string domain in blockedDomains)
        {
            string cleanDomain = NormalizeHost(domain);
            if (string.IsNullOrEmpty(cleanDomain)) continue;
            if (host.Equals(cleanDomain, StringComparison.OrdinalIgnoreCase) ||
                host.EndsWith("." + cleanDomain, StringComparison.OrdinalIgnoreCase))
            {
                return cleanDomain;
            }
        }
        return null;
    }

    public static string SafeUrlDecode(string raw)
    {
        try
        {
            return Uri.UnescapeDataString(raw.Replace('+', ' '));
        }
        catch
        {
            return raw;
        }
    }

    public static bool MatchesWholeWordKeyword(string text, string keyword)
    {
        if (string.IsNullOrWhiteSpace(text) || string.IsNullOrWhiteSpace(keyword)) return false;
        string trimmed = keyword.Trim();
        string[] parts = Regex.Split(trimmed, @"[\s+_\-]+")
            .Where(p => p.Length > 0)
            .ToArray();
        if (parts.Length == 0) return false;

        string pattern = "(?<![a-zA-Z0-9])" +
            string.Join(@"[\s+_\-]+", parts.Select(Regex.Escape)) +
            "(?![a-zA-Z0-9])";

        return Regex.IsMatch(text, pattern, RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    }

    public static BlockDecision CheckUrl(
        string rawUrl,
        IReadOnlySet<string> blockedDomains,
        IEnumerable<string> customKeywords,
        bool keywordBlockerEnabled = true)
    {
        if (string.IsNullOrWhiteSpace(rawUrl)) return new BlockDecision(false);
        string decoded = SafeUrlDecode(rawUrl).ToLowerInvariant();

        string? matchedDomain = IsDomainBlocked(decoded, blockedDomains);
        if (matchedDomain != null)
        {
            return new BlockDecision(true, "Blocked Website", matchedDomain);
        }

        if (keywordBlockerEnabled)
        {
            foreach (string kw in customKeywords)
            {
                if (MatchesWholeWordKeyword(decoded, kw))
                {
                    return new BlockDecision(true, "Custom Blocked Keyword", kw);
                }
            }
            foreach (string kw in ContentGuardLists.DefaultKeywords)
            {
                if (MatchesWholeWordKeyword(decoded, kw))
                {
                    return new BlockDecision(true, "Blocked Adult Keyword in URL", kw);
                }
            }
        }

        return new BlockDecision(false);
    }

    public static BlockDecision CheckSearchOrInputText(
        string rawInput,
        IReadOnlySet<string> blockedDomains,
        IEnumerable<string> customKeywords,
        bool keywordBlockerEnabled = true) =>
        CheckUrl(rawInput, blockedDomains, customKeywords, keywordBlockerEnabled);

    public static BlockDecision CheckVisibleScreenText(
        string screenText,
        IEnumerable<string> customKeywords,
        IReadOnlySet<string> blockedDomains,
        int threshold = 3)
    {
        if (string.IsNullOrWhiteSpace(screenText)) return new BlockDecision(false);
        string clipped = screenText.Length > 50_000 ? screenText[..50_000] : screenText;

        foreach (string kw in customKeywords)
        {
            if (MatchesWholeWordKeyword(clipped, kw))
            {
                return new BlockDecision(true, "Custom Keyword Detected", kw);
            }
        }

        foreach (string domain in blockedDomains)
        {
            if (domain.Length >= 5 && MatchesWholeWordKeyword(clipped, domain))
            {
                return new BlockDecision(true, "Blocked Domain on Screen", domain);
            }
        }

        int hitCount = 0;
        string lastHit = "";
        foreach (string kw in ContentGuardLists.DefaultKeywords)
        {
            if (MatchesWholeWordKeyword(clipped, kw))
            {
                hitCount++;
                lastHit = kw;
                if (hitCount >= threshold)
                {
                    return new BlockDecision(true, $"Adult Keywords on Screen ({hitCount} matches)", lastHit);
                }
            }
        }

        return new BlockDecision(false);
    }

    public static CrossBlockUpdate RecordCrossBlockEvent(
        IEnumerable<long> existingTimestamps,
        long nowMs,
        bool lockoutEnabled = true)
    {
        long windowStart = nowMs - CrossBlockWindowMs;
        var recent = existingTimestamps.Where(t => t >= windowStart).ToList();
        recent.Add(nowMs);

        if (lockoutEnabled && recent.Count >= CrossBlockLimit)
        {
            return new CrossBlockUpdate([], nowMs + LockoutDurationMs, true);
        }

        return new CrossBlockUpdate(recent, 0L, false);
    }

    public static string HashPassword(string password)
    {
        byte[] bytes = SHA256.HashData(Encoding.UTF8.GetBytes(BrandConfig.PasswordSaltPrefix + password));
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    public static string HashLegacyUnsalted(string password)
    {
        byte[] bytes = SHA256.HashData(Encoding.UTF8.GetBytes(password));
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    public static bool VerifyPassword(string inputPassword, string? storedHash)
    {
        if (string.IsNullOrWhiteSpace(storedHash)) return true;
        return string.Equals(HashPassword(inputPassword), storedHash, StringComparison.OrdinalIgnoreCase) ||
               string.Equals(HashLegacyUnsalted(inputPassword), storedHash, StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>
    /// Matches ONLY SaveGaze's own extension details page, never the general extensions list or other extensions.
    /// </summary>
    public static bool IsSaveGazeExtensionPage(
        string processName,
        string windowTitle,
        string? urlText,
        string? extensionId = null)
    {
        if (!ContentGuardLists.DesktopBrowserProcesses.Contains(processName)) return false;
        string title = (windowTitle ?? "").ToLowerInvariant();
        string url = (urlText ?? "").ToLowerInvariant();
        bool isExtContext = url.Contains("://extensions") || url.Contains("about:addons") || title.Contains("extensions");
        if (!isExtContext) return false;

        if (url.Contains($"id={BrandConfig.DefaultExtensionId}", StringComparison.OrdinalIgnoreCase)) return true;
        if (!string.IsNullOrWhiteSpace(extensionId) &&
            url.Contains($"id={extensionId.Trim()}", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }
        return title.Contains("extensions - " + BrandConfig.AppName.ToLowerInvariant());
    }

    /// <summary>
    /// Mobile v4.4 parity: when Uninstall Protection (TamperGuardEnabled) is OFF, turning off toggles
    /// or removing items from timestamps/keywords/websites/apps is allowed immediately without challenge.
    /// When ON, turning off toggles, removing items, or turning off Uninstall Protection itself requires challenge.
    /// </summary>
    public static bool RequiresProtectionChallenge(
        bool uninstallProtectionEnabled,
        bool isDisablingUninstallProtection = false) =>
        isDisablingUninstallProtection || uninstallProtectionEnabled;

    public static bool IsBlurProtectionActive(bool tamperEnabled, GenderFilter genderFilter) =>
        tamperEnabled && genderFilter != GenderFilter.None;

    public static bool RequiresChallengeForSensitivityChange() => false;

    public static bool RequiresChallengeForBlurRadiusChange(
        bool tamperEnabled,
        GenderFilter genderFilter,
        int targetRadiusPx) =>
        IsBlurProtectionActive(tamperEnabled, genderFilter) && targetRadiusPx < 5;

    public static bool RequiresChallengeForOpacityChange(
        bool tamperEnabled,
        GenderFilter genderFilter,
        int targetOpacityPercent) =>
        IsBlurProtectionActive(tamperEnabled, genderFilter) && targetOpacityPercent < 50;

    public static bool CanUninstallApp(bool uninstallProtectionEnabled) => !uninstallProtectionEnabled;

    private static readonly HashSet<string> ProtectedSystemProcesses = new(StringComparer.OrdinalIgnoreCase)
    {
        "explorer", "dwm", "csrss", "winlogon", "services", "lsass", "svchost",
        "smss", "wininit", "system", "idle", "taskmgr", "conhost", "sihost",
        "ctfmon", "runtimebroker", "searchhost", "shellexperiencehost",
        "startmenuexperiencehost", "lockapp", "logonui", "dllhost", "fontdrvhost", "audiodg"
    };

    public static bool IsSaveGazeSelfOrUpdaterProcess(string? processName)
    {
        if (string.IsNullOrWhiteSpace(processName)) return false;
        string p = processName.Trim().Replace(".exe", "", StringComparison.OrdinalIgnoreCase);
        return p.Equals(BrandConfig.AppName, StringComparison.OrdinalIgnoreCase) ||
               p.StartsWith("savegaze", StringComparison.OrdinalIgnoreCase);
    }

    public static string NormalizeBlockedSoftwareEntry(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "";
        string cleaned = Regex.Replace(raw.Trim(), @"\s+", " ");
        if (cleaned.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
        {
            cleaned = cleaned[..^4].Trim();
        }
        return cleaned;
    }

    /// <summary>
    /// Matches a user's Blocked Apps/Softwares entry (display name like "VLC media player" or "Discord",
    /// or process name like "vlc" / "discord.exe") against a running process, its FileVersionInfo metadata,
    /// and (for non-browser apps including UWP ApplicationFrameHost) its window title.
    /// Never matches SaveGaze or Windows OS critical system processes.
    /// </summary>
    public static bool MatchesBlockedSoftware(
        string entry,
        string processName,
        string? windowTitle = null,
        string? fileDescription = null,
        string? productName = null)
    {
        string clean = NormalizeBlockedSoftwareEntry(entry);
        if (string.IsNullOrEmpty(clean) || IsSaveGazeSelfOrUpdaterProcess(clean)) return false;

        string proc = (processName ?? "").Trim();
        if (proc.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
        {
            proc = proc[..^4].Trim();
        }
        if (string.IsNullOrEmpty(proc) ||
            IsSaveGazeSelfOrUpdaterProcess(proc) ||
            ProtectedSystemProcesses.Contains(proc))
        {
            return false;
        }

        if (proc.Equals(clean, StringComparison.OrdinalIgnoreCase)) return true;

        if (!string.IsNullOrWhiteSpace(productName) &&
            (productName.Trim().Equals(clean, StringComparison.OrdinalIgnoreCase) ||
             MatchesWholeWordKeyword(productName, clean)))
        {
            return true;
        }

        if (!string.IsNullOrWhiteSpace(fileDescription) &&
            (fileDescription.Trim().Equals(clean, StringComparison.OrdinalIgnoreCase) ||
             MatchesWholeWordKeyword(fileDescription, clean)))
        {
            return true;
        }

        if (!ContentGuardLists.DesktopBrowserProcesses.Contains(proc) &&
            !string.IsNullOrWhiteSpace(windowTitle) &&
            MatchesWholeWordKeyword(windowTitle, clean))
        {
            return true;
        }

        return false;
    }

    /// <summary>
    /// Detects Windows system tools/dialogs attempting to uninstall SaveGaze or delete its scheduled service
    /// while Uninstall Protection is ON. Never flags SaveGaze-Setup update installers.
    /// </summary>
    public static bool IsWindowsUninstallTamperWindow(string? processName, string? windowTitle)
    {
        if (IsSaveGazeSelfOrUpdaterProcess(processName)) return false;
        string proc = (processName ?? "").Trim().ToLowerInvariant();
        string title = (windowTitle ?? "").Trim().ToLowerInvariant();
        if (proc == "mmc" && title.Contains("task scheduler")) return true;
        if ((proc is "systemsettings" or "applicationframehost" or "control" or "msiexec") &&
            title.Contains(BrandConfig.AppName.ToLowerInvariant()) &&
            (title.Contains("uninstall") || title.Contains("remove")))
        {
            return true;
        }
        return false;
    }
}
