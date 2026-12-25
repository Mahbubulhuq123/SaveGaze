using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

internal static class DiagLog
{
    private static readonly object Sync = new();
    private static readonly string LogPath = Path.Combine(AppContext.BaseDirectory, "savegaze-diag.log");

    public static void Write(string message)
    {
        try
        {
            lock (Sync)
            {
                if (File.Exists(LogPath) && new FileInfo(LogPath).Length > 262_144)
                {
                    File.WriteAllText(LogPath, "");
                }
                File.AppendAllText(LogPath, $"{DateTime.Now:HH:mm:ss.fff} {message}{Environment.NewLine}");
            }
        }
        catch { }
    }
}

public sealed class ProtectionHealthSnapshot
{
    public bool DetectorReady { get; init; }
    public bool OverlayActive { get; init; }
    public bool AudioActive { get; init; }
    public bool ClipActive { get; init; }
    public string AudioStatus { get; init; } = "Idle";
    public string? ActiveSkipMatchInfo { get; init; }
    public long LastFrameAtMs { get; init; }
    public string LastError { get; init; } = "";
    public int ActiveBlurBoxCount { get; init; }
}

/// <summary>
/// Continuous low-CPU system-wide screen scanner:
/// - Skips scanning when workstation is locked
/// - Hybrid Community/Custom Timestamp Skip via Windows GSMSC + CleanStream
/// - Concurrent NudeNet + PordaV4x3 + SwiftFormer + async MobileCLIP2-S0 + WASAPI YAMNet audio
/// </summary>
public sealed class ScreenScannerService : IDisposable
{
    private readonly Func<AppConfig> _getConfig;
    private readonly OverlayManager _overlay;
    private readonly NudeNetOnnxDetector _nudeDetector;
    private readonly GenderPersonOnnxDetector _genderDetector;
    private readonly IntimateSceneOnnxDetector _sceneDetector;
    private readonly MobileClipIntimateOnnxDetector? _clipDetector;
    private readonly WasapiAudioMonitor _audioMonitor;
    private readonly ContextExitController _exitController;
    private readonly CommunitySkipRepository _skipRepo = new();

    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    private int[]? _lastSignature;
    private long _lastFullInferenceMs;
    private int _changedFrameCounter;
    private bool _lastScreenIsStatic;
    private GenderFilter? _lastGenderFilter;
    private IReadOnlyList<BoundingBox> _activeBlurBoxes = [];
    private int _consecutiveIntimateHits;
    private int _consecutiveAudioHits;
    private int _cleanFramesSinceSkip;
    private long _lastAudioScoredMs;
    private AudioIntimateResult _lastAudioResult = new(0f, "", 0f, false);
    private string _lastForegroundProc = "";
    private string _lastForegroundTitle = "";
    private int _scanGeneration;
    private bool _settledTilePassDone;
    private volatile bool _staticCleanConfirmed;

    private SceneSafetyScores? _lastSceneSafety;
    private ClipIntimateScore? _lastClipScore;
    private long _lastClipScoredMs;
    private long _lastEvaluatedClipMs;
    private long _lastClipLaunchMs;
    private volatile bool _staticClipEvaluated;
    private int _clipInferenceInFlight;
    private int _clipGeneration;
    private int _clipSweepIndex;
    private float? _stickyClipBias;
    private int _blackOverlayHits;
    private readonly HashSet<string> _warnedPlayerOverlayProcs = new(StringComparer.OrdinalIgnoreCase);

    private readonly object _evalLock = new();
    private IReadOnlyList<Detection> _lastDetections = [];
    private IReadOnlyList<PersonGenderBox> _lastPersonBoxes = [];
    private IReadOnlyList<BoundingBox> _lastFocusBoxes = [];
    private int _lastFrameW = 1366;
    private int _lastFrameH = 768;

    private long _lastCommunityJumpMs;
    private string _lastSkippedSegmentKey = "";
    private string? _lastPublishedSkipInfo;
    private volatile bool _hasTimestampMatchActive;
    private volatile bool _lastBrowserHasActiveMedia;
    private int _lastLoggedBlurCount = -1;
    private string _lastLoggedErr = "";
    private long _lastLoggedErrMs;
    private long _lastExtensionActivityMs;
    private long _lastExtensionScanMs;
    private int _activeExtensionScans;

    public void NoteExtensionActivity() =>
        Volatile.Write(ref _lastExtensionActivityMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());

    private readonly List<TrackedBoxState> _trackedBoxes = [];

    public ProtectionHealthSnapshot Health { get; private set; } = new();
    public event Action<ProtectionHealthSnapshot>? HealthUpdated;

    public ScreenScannerService(
        Func<AppConfig> getConfig,
        OverlayManager overlay,
        NudeNetOnnxDetector nudeDetector,
        GenderPersonOnnxDetector genderDetector,
        IntimateSceneOnnxDetector sceneDetector,
        WasapiAudioMonitor audioMonitor,
        ContextExitController exitController,
        MobileClipIntimateOnnxDetector? clipDetector = null)
    {
        _getConfig = getConfig;
        _overlay = overlay;
        _nudeDetector = nudeDetector;
        _genderDetector = genderDetector;
        _sceneDetector = sceneDetector;
        _clipDetector = clipDetector;
        _audioMonitor = audioMonitor;
        _exitController = exitController;

        _skipRepo.UpdateCustomEntries(getConfig().CustomSkipEntries);
        _audioMonitor.ResultScored += OnAudioResult;
    }

    public void Start()
    {
        if (_loopTask != null) return;
        _cts = new CancellationTokenSource();
        var cfg = _getConfig();
        if (cfg.ProtectionEnabled && cfg.IntimateGuardEnabled && (cfg.IntimateAudioEnabled || cfg.AutoMovieAudioEnabled))
        {
            _audioMonitor.Start();
        }
        _loopTask = Task.Run(() => ScanLoopAsync(_cts.Token));
    }

    /// <summary>
    /// Scans an encoded image (from the SaveGaze browser extension) using the already-loaded
    /// NudeNet + PordaV4x3 detectors and returns normalized blur boxes as compact JSON.
    /// </summary>
    public string ScanEncodedImageJson(string base64OrDataUrl)
    {
        long scanStartMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        Volatile.Write(ref _lastExtensionScanMs, scanStartMs);
        NoteExtensionActivity();
        var cfg = _getConfig();
        if (!cfg.ProtectionEnabled || cfg.GenderFilter == GenderFilter.None)
        {
            return System.Text.Json.JsonSerializer.Serialize(new
            {
                status = "ok",
                blur = false,
                style = cfg.BlurStyle.ToString(),
                opacity = cfg.BlurOpacity,
                radius = cfg.BlurRadius,
                boxes = Array.Empty<object>(),
                protectedFaces = Array.Empty<object>()
            });
        }

        if (string.IsNullOrWhiteSpace(base64OrDataUrl))
        {
            return """{"status":"error","error":"empty image"}""";
        }

        string b64 = base64OrDataUrl.Trim();
        int comma = b64.IndexOf(',');
        if (b64.StartsWith("data:", StringComparison.OrdinalIgnoreCase) && comma >= 0)
        {
            b64 = b64[(comma + 1)..];
        }

        byte[] bytes;
        try { bytes = Convert.FromBase64String(b64); }
        catch { return """{"status":"error","error":"invalid base64"}"""; }

        if (bytes.Length < 64 || bytes.Length > 2 * 1024 * 1024)
        {
            return """{"status":"ok","blur":false,"boxes":[],"protectedFaces":[]}""";
        }

        using var ms = new MemoryStream(bytes);
        Image loaded;
        try
        {
            loaded = Image.FromStream(ms, useEmbeddedColorManagement: false, validateImageData: false);
        }
        catch (Exception ex) when (ex is ArgumentException or OutOfMemoryException)
        {
            return """{"status":"error","blur":false,"boxes":[],"protectedFaces":[],"error":"unsupported image format"}""";
        }
        using var _ = loaded;
        using var bmp = new Bitmap(loaded.Width, loaded.Height, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(bmp))
        {
            g.DrawImage(loaded, 0, 0, bmp.Width, bmp.Height);
        }

        if (bmp.Width < 48 || bmp.Height < 48)
        {
            return """{"status":"ok","blur":false,"boxes":[],"protectedFaces":[]}""";
        }

        // Upscale tiny cropped thumbnails so NudeNet (320x320) and Porda (544x320) see crisp facial/chest features
        Bitmap? upscaled = null;
        Bitmap workBmp = bmp;
        if (bmp.Width < 220 || bmp.Height < 220)
        {
            float scaleUp = Math.Min(256f / Math.Max(1, Math.Min(bmp.Width, bmp.Height)), 512f / Math.Max(1, Math.Max(bmp.Width, bmp.Height)));
            if (scaleUp > 1.05f)
            {
                int targetW = Math.Clamp((int)Math.Round(bmp.Width * scaleUp), 1, 512);
                int targetH = Math.Clamp((int)Math.Round(bmp.Height * scaleUp), 1, 512);
                upscaled = ModelPathLocator.ResizeBitmap(bmp, targetW, targetH);
                workBmp = upscaled;
            }
        }

        Interlocked.Increment(ref _activeExtensionScans);
        try
        {
            using var _u = upscaled;
            var sampler = ModelPathLocator.CaptureSampler(workBmp);
            _nudeDetector.ConfidenceThreshold = cfg.Sensitivity;
            _genderDetector.ConfidenceThreshold = Math.Clamp(cfg.Sensitivity + 0.02f, 0.22f, 0.45f);

            List<Detection> detections;
            List<PersonGenderBox> personBoxes;
            if (Environment.ProcessorCount <= 2)
            {
                detections = _nudeDetector.Detect(workBmp, sampler, includeQuadrants: false);
                personBoxes = _genderDetector.Detect(workBmp, includeTiles: false, sampler: sampler);
            }
            else
            {
                using var genderBmp = new Bitmap(workBmp);
                var nudeTask = Task.Run(() => _nudeDetector.Detect(workBmp, sampler, includeQuadrants: false));
                var genderTask = Task.Run(() => _genderDetector.Detect(genderBmp, includeTiles: false, sampler: sampler));
                Task.WaitAll(nudeTask, genderTask);
                detections = nudeTask.Result;
                personBoxes = genderTask.Result;
            }

            var filtered = NudeNetFilterEngine.FilterDetectionsPure(
                detections, personBoxes, cfg.GenderFilter, cfg.BlurFaces, sampler, isStandaloneWebImage: true);

            float invW = 1f / workBmp.Width;
            float invH = 1f / workBmp.Height;
            var normBoxes = filtered.MergedBlurBoxes
                .Select(b => new
                {
                    x1 = Math.Clamp(b.X1 * invW, 0f, 1f),
                    y1 = Math.Clamp(b.Y1 * invH, 0f, 1f),
                    x2 = Math.Clamp(b.X2 * invW, 0f, 1f),
                    y2 = Math.Clamp(b.Y2 * invH, 0f, 1f)
                })
                .ToArray();
            var normProtectedFaces = filtered.ProtectedFaces
                .Select(b => new
                {
                    x1 = Math.Clamp(b.X1 * invW, 0f, 1f),
                    y1 = Math.Clamp(b.Y1 * invH, 0f, 1f),
                    x2 = Math.Clamp(b.X2 * invW, 0f, 1f),
                    y2 = Math.Clamp(b.Y2 * invH, 0f, 1f)
                })
                .ToArray();

            if (normBoxes.Length > 0)
            {
                DiagLog.Write($"EXT SCAN BLUR boxes={normBoxes.Length} dets={detections.Count} persons={personBoxes.Count} size={bmp.Width}x{bmp.Height}");
            }

            return System.Text.Json.JsonSerializer.Serialize(new
            {
                status = "ok",
                blur = normBoxes.Length > 0,
                style = cfg.BlurStyle.ToString(),
                opacity = cfg.BlurOpacity,
                radius = cfg.BlurRadius,
                boxes = normBoxes,
                protectedFaces = normProtectedFaces
            });
        }
        finally
        {
            Interlocked.Decrement(ref _activeExtensionScans);
            Volatile.Write(ref _lastExtensionScanMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            NoteExtensionActivity();
        }
    }

    public void SyncConfig()
    {
        var cfg = _getConfig();
        _overlay.SetStyleAndOpacity(cfg.BlurStyle, cfg.BlurOpacity, cfg.BlurRadius);
        _skipRepo.UpdateCustomEntries(cfg.CustomSkipEntries);

        if (!cfg.CommunitySkipEnabled)
        {
            PublishSkipInfo(null, activeMatch: false);
        }

        if (!cfg.ProtectionEnabled)
        {
            Interlocked.Increment(ref _scanGeneration);
            _settledTilePassDone = false;
            _staticCleanConfirmed = false;
            _trackedBoxes.Clear();
            _activeBlurBoxes = [];
            _lastSignature = null;
            _overlay.ClearBlurRegions();
            _audioMonitor.Stop();
            PublishSkipInfo(null, activeMatch: false);
            return;
        }

        if (cfg.IntimateGuardEnabled && (cfg.IntimateAudioEnabled || cfg.AutoMovieAudioEnabled))
        {
            if (!_audioMonitor.IsCapturing) _audioMonitor.Start();
        }
        else
        {
            _audioMonitor.Stop();
        }
    }

    private void OnAudioResult(AudioIntimateResult result)
    {
        _lastAudioResult = result;
        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        _lastAudioScoredMs = now;

        var cfg = _getConfig();
        if (!cfg.ProtectionEnabled || !cfg.IntimateGuardEnabled || (!cfg.IntimateAudioEnabled && !cfg.AutoMovieAudioEnabled))
            return;
        if (_exitController.IsActionInProgress || NativeMethods.IsWorkstationLocked())
            return;
        if (IsSelfOrIgnoredProcess(_lastForegroundProc))
            return;

        // Visual-first audio policy: audio cannot trigger on a clearly safe scene
        var freshClip = Volatile.Read(ref _lastClipScoredMs) is long cs && now - cs < 2500 ? Volatile.Read(ref _lastClipScore) : null;
        var freshSafety = now - _lastFullInferenceMs < 2500 ? _lastSceneSafety : null;
        bool hasFreshVisual = freshClip != null || freshSafety != null;
        bool visualUnclear = IntimateSceneRules.IsVisualUnclearForAudio(
            sceneSafety: freshSafety,
            hasSemiNude: _activeBlurBoxes.Count > 0,
            kissOrBedCue: false,
            clipKissProb: freshClip?.IntimateProb ?? 0f,
            clipMargin: freshClip?.Margin ?? 0f,
            hasFreshVisual: hasFreshVisual);
        if (!visualUnclear)
        {
            _consecutiveAudioHits = 0;
            return;
        }

        bool postSkipWindow = _exitController.ConsecutiveSkipsOnSameVideo is >= 1 and <= 11 &&
            now - _exitController.LastActionMs <= 7500;
        int requiredAudioHits = postSkipWindow ? 2 : 3;

        if (result.Score >= 0.55f && !string.IsNullOrWhiteSpace(result.TopLabel))
        {
            _consecutiveAudioHits++;
            if (_consecutiveAudioHits >= requiredAudioHits)
            {
                _consecutiveAudioHits = 0;
                _exitController.TriggerIntimateAction(
                    new IntimateSignals(
                        Triggered: true,
                        Instant: true,
                        Reason: $"Intimate Audio ({result.TopLabel})",
                        Confidence: result.Score,
                        IsKissOrBedCue: false),
                    onResetAfterAction: ResetPostActionWindows,
                    hasActiveBrowserMedia: _lastBrowserHasActiveMedia);
            }
        }
        else
        {
            _consecutiveAudioHits = 0;
        }
    }

    private void ResetPostActionWindows()
    {
        Interlocked.Increment(ref _scanGeneration);
        _settledTilePassDone = false;
        _staticCleanConfirmed = false;
        _audioMonitor.ResetWindow();
        lock (_evalLock)
        {
            _lastDetections = [];
            _lastPersonBoxes = [];
            _lastFocusBoxes = [];
            _lastSceneSafety = null;
            _lastEvaluatedClipMs = 0L;
            _consecutiveIntimateHits = 0;
            _cleanFramesSinceSkip = 0;
        }
        _trackedBoxes.Clear();
        _activeBlurBoxes = [];
        _lastSignature = null;
        _staticClipEvaluated = false;
        Interlocked.Increment(ref _clipGeneration);
        Volatile.Write(ref _lastClipScore, null);
        Volatile.Write(ref _lastClipScoredMs, 0L);
        _lastClipLaunchMs = 0L;
        _lastAudioScoredMs = 0L;
        _consecutiveAudioHits = 0;
        _stickyClipBias = null;
        _blackOverlayHits = 0;
    }

    private async Task ScanLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var cfg = _getConfig();
                if (NativeMethods.IsWorkstationLocked())
                {
                    if (_activeBlurBoxes.Count > 0)
                    {
                        _trackedBoxes.Clear();
                        _activeBlurBoxes = [];
                        _overlay.ClearBlurRegions();
                    }
                    PublishHealth(0);
                    await Task.Delay(1500, ct);
                    continue;
                }

                if (!cfg.ProtectionEnabled)
                {
                    if (_activeBlurBoxes.Count > 0)
                    {
                        _trackedBoxes.Clear();
                        _activeBlurBoxes = [];
                        _overlay.ClearBlurRegions();
                    }
                    PublishHealth(0);
                    await Task.Delay(900, ct);
                    continue;
                }

                var (hwnd, fgProc, fgTitle, isFullscreen) = ContextExitController.CaptureForegroundWindowInfo();
                bool procChanged = !string.IsNullOrEmpty(fgProc) && !string.Equals(fgProc, _lastForegroundProc, StringComparison.OrdinalIgnoreCase);
                bool titleChanged = !procChanged &&
                    !string.IsNullOrEmpty(_lastForegroundTitle) &&
                    !string.IsNullOrEmpty(fgTitle) &&
                    !string.Equals(fgTitle, _lastForegroundTitle, StringComparison.Ordinal) &&
                    IntimateExitRules.ClassifyDesktopContext(fgProc, fgTitle, null, isFullscreen) != MediaAppContext.MovieSeriesPlayer;

                if (procChanged)
                {
                    if (!string.IsNullOrEmpty(_lastForegroundProc))
                    {
                        ResetPostActionWindows();
                        _exitController.ResetVideoSkipStreak();
                        _overlay.ClearBlurRegions();
                    }
                    _lastForegroundProc = fgProc;
                    _lastForegroundTitle = fgTitle;
                }
                else if (titleChanged)
                {
                    // Intra-app tab/page/dialog switch: increment scanGeneration & clear stale blurs immediately
                    Interlocked.Increment(ref _scanGeneration);
                    _settledTilePassDone = false;
                    _staticCleanConfirmed = false;
                    _trackedBoxes.Clear();
                    _activeBlurBoxes = [];
                    _lastSignature = null;
                    _overlay.ClearBlurRegions();
                    _lastForegroundTitle = fgTitle;
                }
                else if (!string.IsNullOrEmpty(fgTitle))
                {
                    _lastForegroundTitle = fgTitle;
                }

                if (IsSelfOrIgnoredProcess(fgProc) || _exitController.IsActionInProgress)
                {
                    if (_activeBlurBoxes.Count > 0 && !_exitController.IsActionInProgress)
                    {
                        Interlocked.Increment(ref _scanGeneration);
                        _settledTilePassDone = false;
                        _staticCleanConfirmed = false;
                        _trackedBoxes.Clear();
                        _activeBlurBoxes = [];
                        _overlay.ClearBlurRegions();
                    }
                    PublishHealth(_activeBlurBoxes.Count);
                    await Task.Delay(700, ct);
                    continue;
                }

                // Yield immediately to in-flight browser-extension image scans to prevent 2-core ONNX lock contention
                if (Volatile.Read(ref _activeExtensionScans) > 0)
                {
                    await Task.Delay(180, ct);
                    continue;
                }

                PlaybackSnapshot? browserMediaSnap = ContentGuardLists.DesktopBrowserProcesses.Contains(fgProc)
                    ? await GetMediaSnapshotWithTimeoutAsync(fgProc, fgTitle)
                    : null;
                bool hasActiveBrowserMedia = browserMediaSnap is { FromMediaSession: true, MatchesProcess: true, IsPlaying: true } &&
                    (browserMediaSnap.DurationMs == 0L || browserMediaSnap.DurationMs >= 60_000L);
                _lastBrowserHasActiveMedia = hasActiveBrowserMedia;

                // When the browser extension is actively protecting a normal non-video browser tab, let DOM blur own it
                long nowLoopMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                bool extActiveOnNormalBrowserTab =
                    ContentGuardLists.DesktopBrowserProcesses.Contains(fgProc) &&
                    !isFullscreen &&
                    !hasActiveBrowserMedia &&
                    IntimateExitRules.ClassifyDesktopContext(fgProc, fgTitle, null, isFullscreen, hasActiveBrowserMedia) == MediaAppContext.BrowserOrGeneral &&
                    (nowLoopMs - Volatile.Read(ref _lastExtensionScanMs)) < 15_000;
                if (extActiveOnNormalBrowserTab)
                {
                    if (_activeBlurBoxes.Count > 0)
                    {
                        _trackedBoxes.Clear();
                        _activeBlurBoxes = [];
                        _overlay.ClearBlurRegions();
                    }
                    PublishHealth(0);
                    await Task.Delay(500, ct);
                    continue;
                }

                bool jumpedByTimestamp = await TryHandleCommunityTimestampSkipAsync(
                    cfg, hwnd, fgProc, fgTitle, isFullscreen, browserMediaSnap, hasActiveBrowserMedia);
                if (!jumpedByTimestamp)
                {
                    await PerformScanPassAsync(cfg, hwnd, fgProc, fgTitle, isFullscreen, hasActiveBrowserMedia);
                }

                long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                bool verifyingPostSkip = _exitController.ConsecutiveSkipsOnSameVideo is >= 1 and <= 11 &&
                    nowMs - _exitController.LastActionMs <= 7500;
                int delayMs = verifyingPostSkip
                    ? 140
                    : _hasTimestampMatchActive
                        ? Math.Clamp(cfg.ScanIntervalMs, 220, 300)
                        : _lastScreenIsStatic
                            ? 850
                            : _activeBlurBoxes.Count > 0
                                ? Math.Clamp(cfg.ScanIntervalMs, 220, 320)
                                : Math.Clamp(cfg.ScanIntervalMs, 260, 400);
                await Task.Delay(delayMs, ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                long errNow = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                if (!string.Equals(ex.Message, _lastLoggedErr, StringComparison.Ordinal) || errNow - _lastLoggedErrMs >= 5000)
                {
                    _lastLoggedErr = ex.Message;
                    _lastLoggedErrMs = errNow;
                    DiagLog.Write($"SCAN ERROR proc={_lastForegroundProc}: {ex.GetType().Name}: {ex.Message}");
                }
                PublishHealth(_activeBlurBoxes.Count, ex.Message);
                await Task.Delay(500, ct);
            }
        }
    }

    private static async Task<PlaybackSnapshot?> GetMediaSnapshotWithTimeoutAsync(string fgProc, string fgTitle)
    {
        try
        {
            var task = WindowsMediaSessionBridge.GetActivePlaybackSnapshotAsync(fgProc, fgTitle);
            var completed = await Task.WhenAny(task, Task.Delay(1500));
            return completed == task ? await task : null;
        }
        catch
        {
            return null;
        }
    }

    private async Task<bool> TryHandleCommunityTimestampSkipAsync(
        AppConfig cfg,
        IntPtr hwnd,
        string procName,
        string windowTitle,
        bool isFullscreen,
        PlaybackSnapshot? preloadedSnap = null,
        bool hasActiveBrowserMedia = false)
    {
        if (!cfg.ProtectionEnabled || !cfg.IntimateGuardEnabled || !cfg.CommunitySkipEnabled)
        {
            PublishSkipInfo(null, activeMatch: false);
            return false;
        }
        if (string.IsNullOrWhiteSpace(procName) || IsSelfOrIgnoredProcess(procName))
        {
            PublishSkipInfo(null, activeMatch: false);
            return false;
        }

        var mediaCtx = IntimateExitRules.ClassifyDesktopContext(procName, windowTitle, null, isFullscreen, hasActiveBrowserMedia);
        if (mediaCtx != MediaAppContext.MovieSeriesPlayer &&
            IntimateExitRules.DetectDrmTarget(procName, windowTitle, null) == null)
        {
            PublishSkipInfo(null, activeMatch: false);
            return false;
        }

        var snap = preloadedSnap ?? await WindowsMediaSessionBridge.GetActivePlaybackSnapshotAsync(procName, windowTitle);
        if (snap == null || string.IsNullOrWhiteSpace(snap.Title))
        {
            PublishSkipInfo(null, activeMatch: false);
            return false;
        }

        var lookup = _skipRepo.ResolveNonBlocking(snap.Title, snap.Subtitle);
        switch (lookup)
        {
            case SkipLookupState.Found found:
                PublishSkipInfo($"{found.SourceLabel}: {found.DisplayTitle} ({found.Segments.Count} skips)", activeMatch: true);
                if (snap.PositionMs < 0L || _exitController.IsActionInProgress) return false;

                var match = CommunitySkipRules.FindActiveSkipWindow(snap.PositionMs, found.Segments);
                if (match == null) return false;

                string segKey = $"{found.CacheKey}:{match.Segment.StartMs}:{match.Segment.EndMs}";
                long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                bool sameSegCooldown = segKey == _lastSkippedSegmentKey && now - _lastCommunityJumpMs < 8000;
                if (sameSegCooldown || now - _lastCommunityJumpMs < 2500 || now - _exitController.LastActionMs < 1400)
                {
                    return false;
                }

                if (_exitController.TryTriggerTimestampSkip(snap, found, match, hwnd, procName, windowTitle, ResetPostActionWindows))
                {
                    _lastSkippedSegmentKey = segKey;
                    _lastCommunityJumpMs = now;
                    return true;
                }
                return false;

            case SkipLookupState.Loading loading:
                PublishSkipInfo($"Checking timestamps: {loading.NormalizedTitle}...", activeMatch: false);
                return false;

            case SkipLookupState.NotFound nf:
                PublishSkipInfo($"AI Fallback: {nf.NormalizedTitle}", activeMatch: false);
                return false;

            default:
                PublishSkipInfo(null, activeMatch: false);
                return false;
        }
    }

    private void PublishSkipInfo(string? info, bool activeMatch)
    {
        _hasTimestampMatchActive = activeMatch;
        _lastPublishedSkipInfo = info;
    }

    private async Task PerformScanPassAsync(AppConfig cfg, IntPtr hwnd, string fgProc, string fgTitle, bool isFullscreen, bool hasActiveBrowserMedia = false)
    {
        int myScanGen = Volatile.Read(ref _scanGeneration);
        var vs = SystemInformation.VirtualScreen;
        if (vs.Width <= 0 || vs.Height <= 0) return;

        using var bmp = new Bitmap(vs.Width, vs.Height, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(bmp))
        {
            g.CopyFromScreen(vs.Left, vs.Top, 0, 0, vs.Size, CopyPixelOperation.SourceCopy);
        }

        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var sampler = ModelPathLocator.CaptureSampler(bmp);

        // Screen-diff hash excluding active blur boxes (converted to local 0..W, 0..H coordinates)
        var localExcluded = _activeBlurBoxes
            .Select(b => new BoundingBox(b.X1 - vs.Left, b.Y1 - vs.Top, b.X2 - vs.Left, b.Y2 - vs.Top))
            .Concat(_trackedBoxes.Select(t => new BoundingBox(t.Box.X1 - vs.Left, t.Box.Y1 - vs.Top, t.Box.X2 - vs.Left, t.Box.Y2 - vs.Top)))
            .ToList();

        int[] sig = ComputeScreenSignature(sampler, localExcluded);
        var screenChange = BlurTrackerRules.AnalyzeScreenChange(_lastSignature, sig);
        bool isStatic = screenChange.IsStatic;
        bool isSceneCut = screenChange.IsSceneCut;
        var activeContext = IntimateExitRules.ClassifyDesktopContext(fgProc, fgTitle, null, isFullscreen, hasActiveBrowserMedia);
        bool isActiveVideoPlayback = activeContext == MediaAppContext.MovieSeriesPlayer;
        _lastScreenIsStatic = isStatic;
        if (!isStatic || isSceneCut)
        {
            _staticClipEvaluated = false;
            _settledTilePassDone = false;
            _staticCleanConfirmed = false;
        }

        bool canSkipStaticPass = isStatic && _settledTilePassDone && !isActiveVideoPlayback &&
            (_overlay.IsCleanCapture
                ? (now - _lastFullInferenceMs < 6000)
                : (_staticCleanConfirmed && now - _lastFullInferenceMs < 2500));
        if (canSkipStaticPass)
        {
            PublishHealth(_activeBlurBoxes.Count);
            return;
        }
        _lastFullInferenceMs = now;

        _nudeDetector.ConfidenceThreshold = cfg.Sensitivity;
        _genderDetector.ConfidenceThreshold = Math.Clamp(cfg.Sensitivity + 0.02f, 0.22f, 0.45f);

        var fgLocalBounds = ContextExitController.TryGetForegroundLocalBounds(hwnd, vs, isFullscreen);
        var darkCheckArea = fgLocalBounds ?? new Rectangle(0, 0, bmp.Width, bmp.Height);
        if (isActiveVideoPlayback &&
            sampler.IsRegionMostlyDark(darkCheckArea.Left, darkCheckArea.Top, darkCheckArea.Width, darkCheckArea.Height) &&
            _lastAudioResult.Rms >= AudioIntimateRules.SilenceRmsGate)
        {
            _blackOverlayHits++;
            if (_blackOverlayHits >= 4 && _warnedPlayerOverlayProcs.Add(fgProc))
            {
                DiagLog.Write($"Black capture detected while audio plays in {fgProc} (check VLC DirectDraw / hardware overlay)");
                _overlay.ShowBlockBanner(
                    "Player Video Capture Blocked",
                    $"'{fgProc}' video appears solid black during audio. In VLC set Video Output to Direct3D11 or Automatic.");
            }
        }
        else
        {
            _blackOverlayHits = 0;
        }

        bool verifyingPostSkip = _exitController.ConsecutiveSkipsOnSameVideo is >= 1 and <= 11 &&
            now - _exitController.LastActionMs <= 7500;
        int tileCadence = 3;
        bool needSettledTilePass = isStatic && !_settledTilePassDone;
        bool runTiles = !verifyingPostSkip && (isSceneCut || needSettledTilePass || (_changedFrameCounter++ % tileCadence == 0));
        bool recentAudioActive = (now - _lastAudioScoredMs < 2000) && _lastAudioResult.Score >= 0.25f;
        bool canEvaluateIntimate = IntimateExitRules.ShouldEvaluateDesktopIntimateExit(
            fgProc, activeContext, isFullscreen, hasActiveBrowserMedia);
        bool runSceneClassifier = cfg.IntimateGuardEnabled && canEvaluateIntimate &&
            (!isStatic || isActiveVideoPlayback || recentAudioActive);

        bool isSocialFeedBrowse = IntimateExitRules.IsSocialFeedBrowse(fgProc, fgTitle, null, isFullscreen);
        var cropArea = fgLocalBounds ?? new Rectangle(0, 0, bmp.Width, bmp.Height);
        if (cfg.IntimateGuardEnabled &&
            canEvaluateIntimate &&
            _clipDetector != null &&
            !IsSelfOrIgnoredProcess(fgProc) &&
            !_exitController.IsActionInProgress &&
            (!isStatic || (isActiveVideoPlayback && !_staticClipEvaluated)) &&
            !isSocialFeedBrowse &&
            (activeContext != MediaAppContext.BrowserOrGeneral || isFullscreen) &&
            now - _lastClipLaunchMs >= 300 &&
            Interlocked.CompareExchange(ref _clipInferenceInFlight, 1, 0) == 0)
        {
            if (isStatic) _staticClipEvaluated = true;
            _lastClipLaunchMs = now;
            int launchGen = Volatile.Read(ref _clipGeneration);
            IReadOnlyList<BoundingBox> focusBoxes;
            lock (_evalLock) focusBoxes = _lastFocusBoxes;
            bool hasLocalFocus = focusBoxes.Any(b =>
                b.CenterX >= cropArea.Left && b.CenterX <= cropArea.Right &&
                b.CenterY >= cropArea.Top && b.CenterY <= cropArea.Bottom);
            float clipBias = hasLocalFocus
                ? 0.5f
                : _stickyClipBias is { } sb
                    ? sb
                    : (cropArea.Width >= cropArea.Height * 1.45f)
                        ? ((_clipSweepIndex++ % 3) switch { 1 => 0.30f, 2 => 0.70f, _ => 0.50f })
                        : 0.5f;

            var clipCrop = ModelPathLocator.CreateCenterSquareClipCrop(bmp, focusBoxes, fgLocalBounds, clipBias);
            if (clipCrop != null)
            {
                int capW = bmp.Width;
                int capH = bmp.Height;
                _ = Task.Run(() =>
                {
                    try
                    {
                        var score = _clipDetector.Classify(clipCrop);
                        if (score != null && Volatile.Read(ref _clipGeneration) == launchGen)
                        {
                            _stickyClipBias = score.IntimateProb >= 0.65f ? clipBias : null;
                            Volatile.Write(ref _lastClipScore, score);
                            Volatile.Write(ref _lastClipScoredMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                            if (score.IntimateProb >= 0.45f)
                            {
                                DiagLog.Write($"MobileCLIP prob={score.IntimateProb:F3} margin={score.Margin:F4} pos={score.MaxPosSim:F3} neg={score.MaxNegSim:F3} bias={clipBias:F2} proc={fgProc}");
                            }
                            EvaluateAndTrigger(cfg, fgProc, isStatic, isActiveVideoPlayback, isSocialFeedBrowse, activeContext == MediaAppContext.ReelsShort, capW, capH, sceneSafetyFromPass: null);
                        }
                    }
                    catch (Exception ex)
                    {
                        DiagLog.Write($"MobileCLIP error: {ex.Message}");
                    }
                    finally
                    {
                        clipCrop.Dispose();
                        Volatile.Write(ref _clipInferenceInFlight, 0);
                    }
                });
            }
            else
            {
                Volatile.Write(ref _clipInferenceInFlight, 0);
            }
        }

        // GDI+ Bitmap is not thread-safe: give each concurrent ONNX task its own Bitmap handle to avoid InvalidOperationException
        using var genderBmp = new Bitmap(bmp);
        using var sceneBmp = runSceneClassifier ? new Bitmap(bmp) : null;

        var nudeTask = Task.Run(() => _nudeDetector.Detect(bmp, sampler, includeQuadrants: runTiles));
        var genderTask = Task.Run(() => _genderDetector.Detect(genderBmp, includeTiles: runTiles, sampler: sampler));
        var sceneTask = Task.Run(() => sceneBmp != null ? _sceneDetector.Classify(sceneBmp, fgLocalBounds) : null);
        await Task.WhenAll(nudeTask, genderTask, sceneTask);

        var detections = nudeTask.Result;
        var personBoxes = genderTask.Result;
        var sceneSafety = sceneTask.Result;

        // Collage zoom-crop re-scan for small multi-portrait cards (SaveGaze v5.7 / v5.11)
        if (runTiles && cfg.GenderFilter != GenderFilter.None && personBoxes.Count > 0 &&
            Volatile.Read(ref _scanGeneration) == myScanGen)
        {
            var zoomRegions = BlurTrackerRules.SelectCollageZoomRegions(
                personBoxes, detections, cfg.GenderFilter, bmp.Width, bmp.Height);
            if (zoomRegions.Count > 0)
            {
                detections = _nudeDetector.DetectInRegions(
                    bmp, sampler, zoomRegions, detections, minCoveredConfidence: 0.39f);
            }
        }

        // Abort stale in-flight scan results if window/tab/generation changed mid-inference
        if (Volatile.Read(ref _scanGeneration) != myScanGen)
        {
            return;
        }

        if (sceneSafety != null && sceneSafety.Nsfw >= 0.25f)
        {
            DiagLog.Write($"SwiftFormer nsfw={sceneSafety.Nsfw:F3} nsfl={sceneSafety.Nsfl:F3} proc={fgProc}");
        }

        if (_lastGenderFilter != null && _lastGenderFilter != cfg.GenderFilter)
        {
            _trackedBoxes.Clear();
            _activeBlurBoxes = [];
            _overlay.ClearBlurRegions();
        }
        _lastGenderFilter = cfg.GenderFilter;

        var filtered = NudeNetFilterEngine.FilterDetectionsPure(
            detections, personBoxes, cfg.GenderFilter, cfg.BlurFaces, sampler);

        // Pre-filter 2D/3D CGI synthetic bodies before intimate-scene evaluation (SaveGaze v5.4 / v5.6)
        bool hasConfidentRealFace = detections.Any(d => d.Label.IsFace() && d.Confidence >= 0.45f);
        var realDetections = new List<Detection>(detections.Count);
        int nonFaceTotal = 0;
        int syntheticBodyCount = 0;
        foreach (var d in detections)
        {
            if (d.Label.IsFace())
            {
                realDetections.Add(d);
            }
            else
            {
                nonFaceTotal++;
                if (sampler.IsLikelySyntheticOrAnimation(d.Box, hasConfidentRealFace))
                {
                    syntheticBodyCount++;
                }
                else
                {
                    realDetections.Add(d);
                }
            }
        }
        bool onlySyntheticBodies = !hasConfidentRealFace && nonFaceTotal > 0 && syntheticBodyCount == nonFaceTotal;

        lock (_evalLock)
        {
            _lastDetections = realDetections;
            _lastPersonBoxes = personBoxes;
            _lastFocusBoxes = filtered.Faces.Count > 0
                ? filtered.Faces.Select(f => f.Box).ToList()
                : personBoxes.Select(p => p.Box).ToList();
            _lastFrameW = bmp.Width;
            _lastFrameH = bmp.Height;
            if (sceneSafety != null) _lastSceneSafety = sceneSafety;
        }

        if (Volatile.Read(ref _scanGeneration) != myScanGen)
        {
            return;
        }

        // Offset local bitmap boxes back into virtual-screen coordinates
        var screenCandidateBoxes = filtered.MergedBlurBoxes
            .Select(b => new BoundingBox(b.X1 + vs.Left, b.Y1 + vs.Top, b.X2 + vs.Left, b.Y2 + vs.Top))
            .ToList();
        var screenProtectedFaces = filtered.ProtectedFaces
            .Select(b => new BoundingBox(b.X1 + vs.Left, b.Y1 + vs.Top, b.X2 + vs.Left, b.Y2 + vs.Top))
            .ToList();

        var oppositeFaces = cfg.GenderFilter switch
        {
            GenderFilter.FemaleOnly => filtered.Faces.Where(f => f.Label.IsFemale() == false).ToList(),
            GenderFilter.MaleOnly => filtered.Faces.Where(f => f.Label.IsFemale() == true).ToList(),
            _ => []
        };
        var matchingFaces = cfg.GenderFilter switch
        {
            GenderFilter.FemaleOnly => filtered.Faces.Where(f => f.Label.IsFemale() == true).ToList(),
            GenderFilter.MaleOnly => filtered.Faces.Where(f => f.Label.IsFemale() == false).ToList(),
            _ => filtered.Faces.ToList()
        };
        var screenMatchingPersons = personBoxes
            .Where(pb => BlurTrackerRules.MatchesTrackingFilter(pb, cfg.GenderFilter))
            .Select(pb => pb with { Box = new BoundingBox(pb.Box.X1 + vs.Left, pb.Box.Y1 + vs.Top, pb.Box.X2 + vs.Left, pb.Box.Y2 + vs.Top) })
            .ToList();

        var screenOppositeFaces = oppositeFaces
            .Select(f => f with { Box = new BoundingBox(f.Box.X1 + vs.Left, f.Box.Y1 + vs.Top, f.Box.X2 + vs.Left, f.Box.Y2 + vs.Top) })
            .ToList();
        var screenMatchingFaces = matchingFaces
            .Select(f => f with { Box = new BoundingBox(f.Box.X1 + vs.Left, f.Box.Y1 + vs.Top, f.Box.X2 + vs.Left, f.Box.Y2 + vs.Top) })
            .ToList();

        var boxesToApply = BlurTrackerRules.UpdateTrackedBoxes(
            _trackedBoxes,
            screenCandidateBoxes,
            screenMatchingFaces,
            screenOppositeFaces,
            screenMatchingPersons,
            vs.Left, vs.Top, vs.Right, vs.Bottom,
            now,
            isStatic,
            isSceneCut,
            didScroll: false,
            isCleanCapture: _overlay.IsCleanCapture);

        if (Volatile.Read(ref _scanGeneration) != myScanGen)
        {
            return;
        }

        if (isStatic && runTiles)
        {
            _settledTilePassDone = true;
            _staticCleanConfirmed = boxesToApply.Count == 0;
        }

        if (boxesToApply.Count != _lastLoggedBlurCount)
        {
            _lastLoggedBlurCount = boxesToApply.Count;
            DiagLog.Write($"BLUR count={boxesToApply.Count} raw={filtered.MergedBlurBoxes.Count} dets={detections.Count} persons={personBoxes.Count} proc={fgProc} static={isStatic} cut={isSceneCut} cleanCap={_overlay.IsCleanCapture}");
        }

        if (boxesToApply.Count > 0)
        {
            _activeBlurBoxes = boxesToApply;
            if (sig.Count(v => v != -1) >= 8) _lastSignature = sig;
            _overlay.UpdateBlurRegions(boxesToApply, screenProtectedFaces);
        }
        else
        {
            _activeBlurBoxes = [];
            _lastSignature = sig;
            _overlay.ClearBlurRegions();
        }

        if (onlySyntheticBodies)
        {
            lock (_evalLock) _consecutiveIntimateHits = 0;
        }
        else if (cfg.IntimateGuardEnabled && canEvaluateIntimate &&
                 !IsSelfOrIgnoredProcess(fgProc) && !_exitController.IsActionInProgress)
        {
            EvaluateAndTrigger(cfg, fgProc, isStatic, isActiveVideoPlayback, isSocialFeedBrowse, activeContext == MediaAppContext.ReelsShort, bmp.Width, bmp.Height, sceneSafety);
        }

        PublishHealth(_activeBlurBoxes.Count);
    }

    private void EvaluateAndTrigger(
        AppConfig cfg,
        string fgProc,
        bool isStatic,
        bool isActiveVideoPlayback,
        bool isSocialFeedBrowse,
        bool isSocialReel,
        int screenW,
        int screenH,
        SceneSafetyScores? sceneSafetyFromPass)
    {
        if (!cfg.ProtectionEnabled || !cfg.IntimateGuardEnabled || IsSelfOrIgnoredProcess(fgProc) || _exitController.IsActionInProgress)
        {
            return;
        }

        lock (_evalLock)
        {
            if (_exitController.IsActionInProgress) return;
            long evalNow = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            bool audioActive = cfg.IntimateAudioEnabled || (cfg.AutoMovieAudioEnabled && _audioMonitor.IsCapturing);
            float audioScore = (evalNow - _lastAudioScoredMs < 2000 && audioActive) ? _lastAudioResult.Score : 0f;
            string audioLabel = (evalNow - _lastAudioScoredMs < 2000 && audioActive) ? _lastAudioResult.TopLabel : "";
            var evalSafety = sceneSafetyFromPass ?? ((!isStatic && !isActiveVideoPlayback) ? null : _lastSceneSafety);
            long clipScoredAt = Volatile.Read(ref _lastClipScoredMs);
            var freshClip = !isSocialFeedBrowse && evalNow - clipScoredAt < 3500 ? Volatile.Read(ref _lastClipScore) : null;
            bool hasFreshVisual = evalSafety != null || freshClip != null;
            bool continuingIntimateScene = isActiveVideoPlayback &&
                _exitController.ConsecutiveSkipsOnSameVideo is >= 1 and <= 11 &&
                (evalNow - _exitController.LastActionMs <= 7500);

            var rawSignals = IntimateSceneRules.Evaluate(
                detections: _lastDetections,
                personBoxes: _lastPersonBoxes,
                sceneSafety: evalSafety,
                audioScore: audioScore,
                audioLabel: audioLabel,
                screenW: screenW > 0 ? screenW : _lastFrameW,
                screenH: screenH > 0 ? screenH : _lastFrameH,
                sensitivity: cfg.Sensitivity,
                clipKissProb: freshClip?.IntimateProb ?? 0f,
                clipMargin: freshClip?.Margin ?? 0f,
                allowDarkClipFallback: isActiveVideoPlayback,
                continuingIntimateScene: continuingIntimateScene,
                hasFreshVisualOverride: hasFreshVisual,
                isSocialReel: isSocialReel,
                clipNakedCoupleSim: freshClip?.NakedCoupleSim ?? 0f,
                clipNakedCoupleMargin: freshClip?.NakedCoupleMargin ?? -1f);

            var signals = isSocialFeedBrowse && rawSignals.Triggered &&
                !rawSignals.Reason.Contains("Explicit", StringComparison.OrdinalIgnoreCase)
                ? rawSignals with { Triggered = false, Instant = false }
                : rawSignals;

            if (signals.Triggered)
            {
                bool isClipTrigger = signals.Reason.Contains("CLIP", StringComparison.Ordinal);
                bool isDuplicateClipSample = !signals.Instant && isClipTrigger && freshClip != null && clipScoredAt == _lastEvaluatedClipMs;
                if (!isDuplicateClipSample)
                {
                    if (isClipTrigger && freshClip != null) _lastEvaluatedClipMs = clipScoredAt;
                    _consecutiveIntimateHits++;
                    int needed = signals.Instant ? 1 : 2;
                    if (_consecutiveIntimateHits >= needed && evalNow - _exitController.LastActionMs >= 1400)
                    {
                        DiagLog.Write($"TRIGGER {signals.Reason} conf={signals.Confidence:F3} instant={signals.Instant} proc={fgProc}");
                        _consecutiveIntimateHits = 0;
                        _cleanFramesSinceSkip = 0;
                        _exitController.TriggerIntimateAction(
                            signals,
                            onResetAfterAction: ResetPostActionWindows,
                            hasActiveBrowserMedia: _lastBrowserHasActiveMedia);
                    }
                }
            }
            else
            {
                _consecutiveIntimateHits = Math.Max(0, _consecutiveIntimateHits - 1);
                if (_exitController.ConsecutiveSkipsOnSameVideo > 0 &&
                    (freshClip != null || (!isActiveVideoPlayback && sceneSafetyFromPass != null)))
                {
                    _cleanFramesSinceSkip++;
                }
                if ((_cleanFramesSinceSkip >= 2 && evalNow - _exitController.LastActionMs >= 1800) ||
                    evalNow - _exitController.LastActionMs >= 8000)
                {
                    _exitController.ResetVideoSkipStreak();
                    _cleanFramesSinceSkip = 0;
                }
            }
        }
    }

    private static int[] ComputeScreenSignature(ISkinImageSampler frame, List<BoundingBox> excludeBoxes)
    {
        var sig = new int[196];
        int idx = 0;
        for (int row = 1; row <= 14; row++)
        {
            for (int col = 1; col <= 14; col++)
            {
                int x = Math.Clamp(frame.Width * col / 15, 0, frame.Width - 1);
                int y = Math.Clamp(frame.Height * row / 15, 0, frame.Height - 1);
                bool inside = excludeBoxes.Any(b =>
                    x >= b.X1 - 6f && x <= b.X2 + 6f && y >= b.Y1 - 6f && y <= b.Y2 + 6f);
                if (inside)
                {
                    sig[idx++] = -1;
                }
                else
                {
                    var (r, g, b) = frame.GetRgb(x, y);
                    sig[idx++] = (r << 16) | (g << 8) | b;
                }
            }
        }
        return sig;
    }

    private static bool IsSelfOrIgnoredProcess(string proc)
    {
        if (string.IsNullOrEmpty(proc)) return false;
        return ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess(proc) ||
               proc is "lockapp" or "logonui" or "searchhost" or "shellexperiencehost" or "startmenuexperiencehost";
    }

    private void PublishHealth(int activeBoxes, string err = "")
    {
        var snap = new ProtectionHealthSnapshot
        {
            DetectorReady = true,
            OverlayActive = _overlay.IsOverlayActive,
            AudioActive = _audioMonitor.IsCapturing,
            ClipActive = _clipDetector != null,
            AudioStatus = _audioMonitor.StatusMessage,
            ActiveSkipMatchInfo = _lastPublishedSkipInfo,
            LastFrameAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            LastError = err,
            ActiveBlurBoxCount = activeBoxes
        };
        Health = snap;
        HealthUpdated?.Invoke(snap);
    }

    public void Dispose()
    {
        _audioMonitor.ResultScored -= OnAudioResult;
        _cts?.Cancel();
        try { _loopTask?.Wait(1000); } catch { }
        _cts?.Dispose();
    }
}
