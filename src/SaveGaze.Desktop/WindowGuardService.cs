using System.Diagnostics;
using System.Windows.Automation;
using Microsoft.Win32;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

/// <summary>
/// OS-level real-time guard (350ms tick):
/// - App killer, regedit/incognito tamper defense, browser extension removal & settings shield
/// - Browser address bar + live search input single-word keyword guard
/// - Caption/subtitle intimate guard ([moaning], (kissing), etc.) & DRM app policy
/// - 5-in-10m cross-block tracking + fullscreen lockout sync
/// </summary>
public sealed class WindowGuardService : IDisposable
{
    private readonly Control _uiInvoker;
    private readonly Func<AppConfig> _getConfig;
    private readonly Action<AppConfig> _updateConfig;
    private readonly OverlayManager _overlay;
    private readonly ContextExitController _exitController;
    private readonly SevereNudityService? _severeNudityService;
    private readonly Action<string, string>? _onBlockedEvent;

    private readonly System.Windows.Forms.Timer _tickTimer;
    private readonly HashSet<string> _drmWarnedSession = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<int, (string FileDesc, string ProductName)> _procMetaCache = new();
    private readonly Dictionary<string, long> _lastSoftwareBlockLogMs = new(StringComparer.OrdinalIgnoreCase);
    private long _lastBlockMs;
    private long _lastCaptionTriggerMs;
    private long _lastPolicySyncMs;

    public WindowGuardService(
        Control uiInvoker,
        Func<AppConfig> getConfig,
        Action<AppConfig> updateConfig,
        OverlayManager overlay,
        ContextExitController exitController,
        SevereNudityService? severeNudityService = null,
        Action<string, string>? onBlockedEvent = null)
    {
        _uiInvoker = uiInvoker;
        _getConfig = getConfig;
        _updateConfig = updateConfig;
        _overlay = overlay;
        _exitController = exitController;
        _severeNudityService = severeNudityService;
        _onBlockedEvent = onBlockedEvent;

        _tickTimer = new System.Windows.Forms.Timer { Interval = 350 };
        _tickTimer.Tick += OnTick;
    }

    public void Start() => _tickTimer.Start();

    private void OnTick(object? sender, EventArgs e)
    {
        if (NativeMethods.IsWorkstationLocked()) return;

        var cfg = _getConfig();
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

        // 1. Sync 5-min Auto-Lockout overlay
        _overlay.SyncLockout(
            cfg.LockoutUntilMs,
            cfg,
            onUnlockedEarly: () =>
            {
                var c = _getConfig();
                c.LockoutUntilMs = 0L;
                c.BlockTimestampsMs.Clear();
                c.Save();
                _updateConfig(c);
            },
            onExpired: () =>
            {
                var c = _getConfig();
                c.LockoutUntilMs = 0L;
                c.BlockTimestampsMs.Clear();
                c.Save();
                _updateConfig(c);
            });

        // 2. Periodically enforce Incognito policies & hosts file integrity (every 30s)
        if (nowMs - _lastPolicySyncMs >= 30_000)
        {
            _lastPolicySyncMs = nowMs;
            if (cfg.BlockIncognito) InstallerEngine.EnforceIncognitoPolicies();
        }

        // 3. Close custom blocked apps/softwares by display name or .exe (never kill SaveGaze or OS system processes)
        if (cfg.AppBlockerEnabled && cfg.CustomApps.Count > 0)
        {
            EnforceBlockedSoftwares(cfg, nowMs);
        }

        // 4. Browser Extension Removal Dialog Defense
        if (cfg.TamperGuardEnabled)
        {
            CheckBrowserExtensionRemoveDialogs(cfg);
        }

        // 5. Inspect Foreground Window
        var (hwnd, procName, title, _) = ContextExitController.CaptureForegroundWindowInfo();
        if (hwnd == IntPtr.Zero || string.IsNullOrEmpty(title)) return;
        if (ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess(procName)) return;

        // 5b. Close matching foreground UWP window (ApplicationFrameHost hosts multiple Store apps under one PID)
        if (cfg.AppBlockerEnabled && cfg.CustomApps.Count > 0 &&
            procName.Equals("applicationframehost", StringComparison.OrdinalIgnoreCase))
        {
            foreach (string entry in cfg.CustomApps)
            {
                if (ContentGuardRules.MatchesBlockedSoftware(entry, procName, title))
                {
                    NativeMethods.PostMessage(hwnd, NativeMethods.WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
                    RecordSoftwareBlockRateLimited(entry, title, nowMs);
                    return;
                }
            }
        }

        // 6. Registry editor & Windows Uninstall/Task Scheduler tamper shield
        if ((cfg.BlockIncognito || cfg.TamperGuardEnabled) && procName == "regedit")
        {
            try
            {
                NativeMethods.GetWindowThreadProcessId(hwnd, out uint pid);
                Process.GetProcessById((int)pid).Kill();
                if (cfg.BlockIncognito) InstallerEngine.EnforceIncognitoPolicies();
                _overlay.ShowBlockBanner("Registry Access Blocked",
                    $"Registry Editor was closed to protect {BrandConfig.AppName} policies.");
            }
            catch { }
            return;
        }
        if (cfg.TamperGuardEnabled && ContentGuardRules.IsWindowsUninstallTamperWindow(procName, title))
        {
            try
            {
                NativeMethods.GetWindowThreadProcessId(hwnd, out uint pid);
                Process.GetProcessById((int)pid).Kill();
                _overlay.ShowBlockBanner("Uninstall Protection Active",
                    $"Closed '{title}' because Uninstall Protection is ON. Turn OFF Uninstall Protection in {BrandConfig.DesktopDisplayName} first.");
            }
            catch { }
            return;
        }

        bool isBrowser = ContentGuardLists.DesktopBrowserProcesses.Contains(procName);
        string urlText = isBrowser ? ContextExitController.TryReadBrowserAddressBar(hwnd) : "";

        // 7. SaveGaze-only extension details protection (never blocks general extensions page or other extensions)
        if (cfg.TamperGuardEnabled && isBrowser &&
            ContentGuardRules.IsSaveGazeExtensionPage(procName, title, urlText, cfg.ExtensionId))
        {
            CloseActiveTab(hwnd);
            _overlay.ShowBlockBanner("SaveGaze Extension Protected",
                $"Turn OFF Uninstall Protection in {BrandConfig.DesktopDisplayName} first to modify the {BrandConfig.AppName} extension.");
            return;
        }

        // 8. DRM App/Site Policy (Warn Only / Auto-Block / Off)
        if (cfg.ProtectionEnabled && cfg.DrmAppPolicy != DrmAppPolicy.Off)
        {
            string? drmHit = IntimateExitRules.DetectDrmTarget(procName, title, urlText);
            if (drmHit != null)
            {
                if (cfg.DrmAppPolicy == DrmAppPolicy.AutoBlock)
                {
                    if (isBrowser) CloseActiveTab(hwnd);
                    else
                    {
                        try
                        {
                            NativeMethods.GetWindowThreadProcessId(hwnd, out uint pid);
                            Process.GetProcessById((int)pid).Kill();
                        }
                        catch { }
                    }
                    RecordBlockAndLockout("DRM Streaming Blocked",
                        $"Blocked {drmHit} (DRM prevents AI scene inspection)");
                    return;
                }
                else if (cfg.DrmAppPolicy == DrmAppPolicy.WarnOnly && _drmWarnedSession.Add(drmHit))
                {
                    _overlay.ShowBlockBanner($"DRM Notice ({drmHit})",
                        "DRM apps/sites may restrict AI inspection. Intimate auto-skip may not apply inside DRM video frames.");
                }
            }
        }

        // 9. URL, Domain, Title & Live Search Input Keyword Blocker
        if ((cfg.WebsiteBlockerEnabled || cfg.KeywordBlockerEnabled) && (isBrowser || procName == "telegram" || procName == "discord"))
        {
            var activeDomains = cfg.WebsiteBlockerEnabled
                ? ContentGuardRules.BuildActiveDomains(cfg.CustomWebsites, cfg.BlockSocialDistractions)
                : new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            // Check address bar URL
            if (!string.IsNullOrWhiteSpace(urlText))
            {
                var urlDecision = ContentGuardRules.CheckUrl(urlText, activeDomains, cfg.CustomKeywords, cfg.KeywordBlockerEnabled);
                if (urlDecision.Blocked)
                {
                    InterceptBrowserViolation(hwnd, urlDecision.Reason, urlDecision.MatchedItem);
                    return;
                }
            }

            // Check live typed search input via UIA FocusedElement (single-word instant guard)
            string focusedText = ContextExitController.TryReadFocusedInputText();
            if (!string.IsNullOrWhiteSpace(focusedText) && focusedText.Length <= 220)
            {
                var searchDecision = ContentGuardRules.CheckSearchOrInputText(
                    focusedText, activeDomains, cfg.CustomKeywords, cfg.KeywordBlockerEnabled);
                if (searchDecision.Blocked)
                {
                    InterceptBrowserViolation(hwnd, $"Search Blocked: {searchDecision.Reason}", searchDecision.MatchedItem);
                    return;
                }
            }

            // Check window title for blocked domain or single custom keyword / adult keyword
            var titleDecision = ContentGuardRules.CheckUrl(title, activeDomains, cfg.CustomKeywords, cfg.KeywordBlockerEnabled);
            if (titleDecision.Blocked && !title.Contains("Settings", StringComparison.OrdinalIgnoreCase))
            {
                InterceptBrowserViolation(hwnd, titleDecision.Reason, titleDecision.MatchedItem);
                return;
            }
        }

        // 9b. Severe / Extreme Nudity Blocker (52 built-in IMDb titles + live api.tiffara.com Parents Guide)
        bool isStreamingProc = SevereNudityRules.IsStreamingOrVideoProcess(procName);
        if (cfg.SevereNudityBlockerEnabled && (isBrowser || isStreamingProc || procName is "telegram" or "discord"))
        {
            string focusedForSevere = isBrowser ? ContextExitController.TryReadFocusedInputText() : "";
            string combined = $"{title} {urlText} {focusedForSevere}";
            bool isMediaContext = isStreamingProc ||
                SevereNudityRules.HasMediaIntent(combined) ||
                IntimateExitRules.ClassifyDesktopContext(procName, title, urlText, false) == MediaAppContext.MovieSeriesPlayer;

            if (SevereNudityRules.DetectSevereNudityInUiText(title))
            {
                InterceptSevereNudityViolation(hwnd, procName, isBrowser, new SevereTitleEntry("severe", title, null, "severe"));
                return;
            }

            var activeSevere = SevereNudityRules.BuildActiveSevereTitles(cfg.SevereNudityTitles);
            var severeHit = SevereNudityRules.MatchesBlockedSevereTitle(combined, activeSevere, isMediaContext);
            if (severeHit != null)
            {
                InterceptSevereNudityViolation(hwnd, procName, isBrowser, severeHit);
                return;
            }

            if (_severeNudityService != null)
            {
                var urls = string.IsNullOrWhiteSpace(urlText) ? Array.Empty<string>() : [urlText];
                var searches = string.IsNullOrWhiteSpace(focusedForSevere) ? Array.Empty<string>() : [focusedForSevere];
                var candidates = SevereNudityRules.ExtractMediaTitleCandidates(procName, urls, searches, [title]);
                foreach (string cand in candidates)
                {
                    var state = _severeNudityService.CheckNonBlocking(cand, confirmed =>
                    {
                        if (_uiInvoker.IsDisposed) return;
                        try
                        {
                            _uiInvoker.BeginInvoke(() =>
                            {
                                var (curHwnd, curProc, curTitle, _) = ContextExitController.CaptureForegroundWindowInfo();
                                if (curHwnd == hwnd && string.Equals(curProc, procName, StringComparison.OrdinalIgnoreCase))
                                {
                                    InterceptSevereNudityViolation(curHwnd, curProc, isBrowser, confirmed);
                                }
                            });
                        }
                        catch { }
                    });
                    if (state is SevereCheckState.Blocked blockedState)
                    {
                        InterceptSevereNudityViolation(hwnd, procName, isBrowser, blockedState.Entry);
                        return;
                    }
                }
            }
        }

        // 10. Subtitle / Caption Intimate Guard ([moaning], (kissing), etc.)
        if (cfg.ProtectionEnabled && cfg.IntimateGuardEnabled && !_exitController.IsActionInProgress &&
            (nowMs - _lastCaptionTriggerMs >= 2500) &&
            (isBrowser || procName is "vlc" or "stremio" or "nuvio" or "mpv" or "kodi"))
        {
            string captionText = ContextExitController.TryReadCaptionCandidates(hwnd);
            string? hit = IntimateCaptionRules.DetectIntimateCaption(captionText);
            if (hit != null)
            {
                _lastCaptionTriggerMs = nowMs;
                _exitController.TriggerIntimateAction(new IntimateSignals(
                    Triggered: true,
                    Instant: true,
                    Reason: $"Intimate Caption ({hit})",
                    Confidence: 0.85f,
                    IsKissOrBedCue: false),
                    urlText);
            }
        }
    }

    private void CheckBrowserExtensionRemoveDialogs(AppConfig cfg)
    {
        try
        {
            foreach (string procName in new[] { "brave", "chrome", "msedge" })
            {
                foreach (var bp in Process.GetProcessesByName(procName))
                {
                    if (bp.MainWindowHandle == IntPtr.Zero) continue;
                    try
                    {
                        var root = AutomationElement.FromHandle(bp.MainWindowHandle);
                        string appName = BrandConfig.AppName;
                        var cond = new OrCondition(
                            new PropertyCondition(AutomationElement.NameProperty, $"Remove \"{appName}\"?"),
                            new PropertyCondition(AutomationElement.NameProperty, $"Remove '{appName}'?"),
                            new PropertyCondition(AutomationElement.NameProperty, $"Remove \"{BrandConfig.LegacyAppName}\"?"));
                        var dlg = root.FindFirst(TreeScope.Descendants, cond);
                        if (dlg != null)
                        {
                            NativeMethods.SendKey(NativeMethods.VK_ESCAPE);
                            _overlay.ShowBlockBanner("SaveGaze Extension Protected",
                                $"{BrandConfig.AppName} extension cannot be removed while Uninstall Protection is ON.");
                            return;
                        }
                    }
                    catch { }
                }
            }
        }
        catch { }
    }

    private void InterceptBrowserViolation(IntPtr hwnd, string reason, string detail)
    {
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (now - _lastBlockMs < 1400) return;
        _lastBlockMs = now;

        CloseActiveTab(hwnd);
        RecordBlockAndLockout(reason, detail);
    }

    private void InterceptSevereNudityViolation(IntPtr hwnd, string procName, bool isBrowser, SevereTitleEntry entry)
    {
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (now - _lastBlockMs < 1400) return;
        _lastBlockMs = now;

        string detail = $"{entry.Title} (IMDb Nudity: {entry.Severity})";
        if (isBrowser)
        {
            CloseActiveTab(hwnd);
        }
        else
        {
            try
            {
                NativeMethods.SendKey(NativeMethods.VK_MEDIA_PLAY_PAUSE, extended: true);
                NativeMethods.GetWindowThreadProcessId(hwnd, out uint pid);
                Process.GetProcessById((int)pid).Kill();
            }
            catch { }
        }
        RecordBlockAndLockout("Severe Nudity Blocked", detail);
    }

    private void EnforceBlockedSoftwares(AppConfig cfg, long nowMs)
    {
        Process[] procs;
        try { procs = Process.GetProcesses(); }
        catch { return; }

        var livePids = new HashSet<int>(procs.Length);
        try
        {
            foreach (var p in procs)
            {
                try
                {
                    int pid = p.Id;
                    livePids.Add(pid);
                    string procName = p.ProcessName;
                    if (ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess(procName)) continue;

                    string winTitle = "";
                    try { winTitle = p.MainWindowTitle ?? ""; } catch { }

                    var (fileDesc, productName) = GetProcessDisplayMeta(p, pid);

                    foreach (string entry in cfg.CustomApps)
                    {
                        if (!ContentGuardRules.MatchesBlockedSoftware(entry, procName, winTitle, fileDesc, productName))
                            continue;

                        if (procName.Equals("applicationframehost", StringComparison.OrdinalIgnoreCase))
                        {
                            if (p.MainWindowHandle != IntPtr.Zero)
                            {
                                NativeMethods.PostMessage(p.MainWindowHandle, NativeMethods.WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
                                RecordSoftwareBlockRateLimited(entry, string.IsNullOrWhiteSpace(winTitle) ? procName : winTitle, nowMs);
                            }
                        }
                        else
                        {
                            p.Kill();
                            RecordSoftwareBlockRateLimited(entry, $"{procName}.exe closed", nowMs);
                        }
                        break;
                    }
                }
                catch { }
            }
        }
        finally
        {
            foreach (var p in procs)
            {
                try { p.Dispose(); } catch { }
            }
        }

        if (_procMetaCache.Count > livePids.Count + 32)
        {
            foreach (int stalePid in _procMetaCache.Keys.Where(id => !livePids.Contains(id)).ToList())
            {
                _procMetaCache.Remove(stalePid);
            }
        }
    }

    private (string FileDesc, string ProductName) GetProcessDisplayMeta(Process p, int pid)
    {
        if (_procMetaCache.TryGetValue(pid, out var cached)) return cached;
        string fileDesc = "";
        string productName = "";
        try
        {
            var info = p.MainModule?.FileVersionInfo;
            if (info != null)
            {
                fileDesc = info.FileDescription?.Trim() ?? "";
                productName = info.ProductName?.Trim() ?? "";
            }
        }
        catch { }

        var meta = (fileDesc, productName);
        _procMetaCache[pid] = meta;
        return meta;
    }

    private void RecordSoftwareBlockRateLimited(string entry, string detail, long nowMs)
    {
        if (_lastSoftwareBlockLogMs.TryGetValue(entry, out long lastMs) && nowMs - lastMs < 3000)
        {
            return;
        }
        _lastSoftwareBlockLogMs[entry] = nowMs;
        RecordBlockAndLockout($"Blocked Software: {entry}", detail);
    }

    public void RecordBlockAndLockout(string reason, string detail)
    {
        var cfg = _getConfig();
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var update = ContentGuardRules.RecordCrossBlockEvent(cfg.BlockTimestampsMs, nowMs, cfg.CrossBlockLockoutEnabled);

        cfg.BlockTimestampsMs = update.Timestamps.ToList();
        cfg.TotalBlockedCount++;
        if (update.TriggeredLockout)
        {
            cfg.LockoutUntilMs = update.LockoutUntilMs;
        }
        cfg.Save();
        _updateConfig(cfg);

        _overlay.ShowBlockBanner(reason, detail);
        _onBlockedEvent?.Invoke(reason, detail);
    }

    private static void CloseActiveTab(IntPtr hwnd)
    {
        try
        {
            NativeMethods.SetForegroundWindow(hwnd);
            NativeMethods.SendKeyCombo(NativeMethods.VK_CONTROL, NativeMethods.VK_W);
        }
        catch { }
    }

    public void Dispose()
    {
        _tickTimer.Stop();
        _tickTimer.Dispose();
    }
}
