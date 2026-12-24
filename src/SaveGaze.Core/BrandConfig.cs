namespace SaveGaze.Core;

/// <summary>
/// Centralized branding, identifiers, and repository constants.
/// Rename the application everywhere on Windows by editing this single file (and extension/brand.js).
/// </summary>
public static class BrandConfig
{
    public const string AppName = "SaveGaze";
    public const string DesktopDisplayName = "SaveGaze PC";
    public const string Subtitle = "On-device screen shield and content guard";
    public const string ArabicTag = "حفظ البصر";

    public const string AppVersion = "1.6.2";
    public const int AppVersionCode = 10602;

    // GitHub repository & PC release feed (isolated from Android v* releases via pc-v* tag prefix)
    public const string GitHubOwner = "Mahbubulhuq123";
    public const string GitHubRepo = "SaveGaze";
    public const string PcReleaseTagPrefix = "pc-v";
    public const string PcBranch = "pc-version";
    public const string GitHubReleasesApiUrl = $"https://api.github.com/repos/{GitHubOwner}/{GitHubRepo}/releases?per_page=50";
    public const string FallbackVersionUrl = $"https://raw.githubusercontent.com/{GitHubOwner}/{GitHubRepo}/{PcBranch}/pc-version.json";

    // Windows OS identifiers
    public const string NativeHostName = "com.savegaze.host";
    public const string DefaultExtensionId = "fmaficaffkacmlcbhhjkhhkhfibhomnj";
    public const string ScheduledTaskName = "SaveGazeService";
    public const string RunRegistryValueName = "SaveGaze";
    public const string MutexName = @"Local\SaveGaze_PC_SingleInstance_v1";
    public const string PipeName = "SaveGazeIpcPipe_v1";
    public const string ScanPipeName = "SaveGazeScanPipe_v1";

    // Legacy ContentGuard identifiers (migrated/disabled cleanly without altering C:\Users\user\ContentGuard files)
    public const string LegacyAppName = "ContentGuard";
    public const string LegacyNativeHostName = "com.contentguard.host";
    public const string LegacyScheduledTaskName = "ContentGuardService";
    public const string LegacyRunRegistryValueName = "ContentGuard";
    public const string LegacyHostsMarkerBegin = "# >>> ContentGuard Block List – DO NOT EDIT <<<";
    public const string LegacyHostsMarkerEnd = "# >>> ContentGuard Block List END <<<";

    // Hosts file markers
    public const string HostsMarkerBegin = "# >>> SaveGaze Block List – DO NOT EDIT <<<";
    public const string HostsMarkerEnd = "# >>> SaveGaze Block List END <<<";

    // Crypto salt shared with SaveGaze Android & Extension
    public const string PasswordSaltPrefix = "contentguard_salt_2024:";
    public const string ExtensionPasswordSaltSuffix = "contentguard_salt_2024";

    // Theme colors (R, G, B) — Graphite optical-shutter ramp
    public static readonly (byte R, byte G, byte B) BgDark = (20, 20, 21);          // #141415
    public static readonly (byte R, byte G, byte B) HeaderDark = (15, 15, 16);      // #0f0f10
    public static readonly (byte R, byte G, byte B) CardDark = (25, 25, 27);        // #19191b
    public static readonly (byte R, byte G, byte B) RaisedDark = (35, 35, 37);      // #232325
    public static readonly (byte R, byte G, byte B) BorderDark = (45, 45, 49);      // #2d2d31
    public static readonly (byte R, byte G, byte B) TextPrimary = (237, 237, 237);  // #ededed
    public static readonly (byte R, byte G, byte B) TextSecondary = (161, 161, 166);// #a1a1a6
    public static readonly (byte R, byte G, byte B) TextMuted = (133, 133, 139);    // #85858b
    public static readonly (byte R, byte G, byte B) AccentEmerald = (63, 185, 132); // #3fb984
    public static readonly (byte R, byte G, byte B) AccentCrimson = (217, 72, 84);  // #d94854
    public static readonly (byte R, byte G, byte B) AccentAmber = (212, 160, 83);   // #d4a053

    // Compatibility aliases kept for callers expecting the original tuple names
    public static readonly (byte R, byte G, byte B) AccentPurple = AccentEmerald;
    public static readonly (byte R, byte G, byte B) AccentRose = AccentCrimson;
    public static readonly (byte R, byte G, byte B) AccentCyan = TextSecondary;
    public static readonly (byte R, byte G, byte B) AccentGreen = AccentEmerald;
}
