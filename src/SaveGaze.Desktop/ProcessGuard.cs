using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

/// <summary>
/// Uninstall Protection process hardening (active ONLY while TamperGuardEnabled == true):
/// 1. Denies PROCESS_TERMINATE in our own process DACL so standard Task Manager "End task" gets Access Denied
///    (while Task Manager continues to work normally for every other app).
/// 2. Runs a hidden companion watchdog (`SaveGaze.exe --watchdog`) that relaunches SaveGaze within ~1s
///    if forcibly terminated (e.g. via elevated Admin Task Manager / taskkill).
/// 3. Releases the deny DACL and stops the watchdog cleanly on legitimate updates, uninstalls, Windows shutdown,
///    or when Uninstall Protection is turned OFF via Commitment Challenge.
/// shortcut: an elevated Admin killing both processes in the exact same millisecond (SeDebugPrivilege) can still stop both;
/// upgrade to a protected Windows Service only if kernel-signed drivers are ever added.
/// </summary>
public static class ProcessGuard
{
    private const uint DACL_SECURITY_INFORMATION = 0x4;
    private const int PROCESS_TERMINATE = 0x0001;
    private const string WatchdogMutexName = @"Local\SaveGaze_Watchdog_v1";

    private static byte[]? _originalDacl;
    private static bool _denyApplied;
    private static Mutex? _watchdogMutexHeld;

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool GetKernelObjectSecurity(IntPtr h, uint info, byte[]? sd, uint len, out uint needed);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetKernelObjectSecurity(IntPtr h, uint info, byte[] sd);

    public static string ExitMarkerPath
    {
        get
        {
            string cfgDir = Path.GetDirectoryName(AppConfig.GetDefaultConfigPath()) ?? AppContext.BaseDirectory;
            return Path.Combine(cfgDir, ".savegaze-exit.ok");
        }
    }

    public static void MarkGracefulExit()
    {
        try
        {
            string? dir = Path.GetDirectoryName(ExitMarkerPath);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            File.WriteAllText(ExitMarkerPath, DateTime.UtcNow.ToString("O"));
        }
        catch { }
    }

    public static void ClearGracefulExitMarker()
    {
        try { if (File.Exists(ExitMarkerPath)) File.Delete(ExitMarkerPath); } catch { }
    }

    /// <summary>
    /// Called immediately before launching an in-app or external verified update (or legitimate shutdown/uninstall)
    /// so both the main process and watchdog release locks and exit cleanly within ~200ms.
    /// </summary>
    public static void PrepareForGracefulExit()
    {
        MarkGracefulExit();
        SetTerminateDeny(false);
    }

    /// <summary>Idempotent: call on UI startup/refresh tick to keep DACL and companion watchdog synced.</summary>
    public static void Apply(bool tamperEnabled)
    {
        if (tamperEnabled && File.Exists(ExitMarkerPath)) return;
        SetTerminateDeny(tamperEnabled);
        if (tamperEnabled) EnsureWatchdogRunning();
    }

    /// <summary>Pure helper (unit-tested): prepends a WorldSid AccessDenied ACE for PROCESS_TERMINATE.</summary>
    public static byte[] BuildTerminateDenyDacl(byte[] originalDacl)
    {
        var sd = new RawSecurityDescriptor(originalDacl, 0);
        sd.DiscretionaryAcl ??= new RawAcl(2, 1);
        sd.DiscretionaryAcl.InsertAce(0, new CommonAce(
            AceFlags.None, AceQualifier.AccessDenied, PROCESS_TERMINATE,
            new SecurityIdentifier(WellKnownSidType.WorldSid, null), false, null));
        byte[] target = new byte[sd.BinaryLength];
        sd.GetBinaryForm(target, 0);
        return target;
    }

    /// <summary>Pure helper (unit-tested): strips WorldSid AccessDenied PROCESS_TERMINATE ACEs while preserving all other ACEs.</summary>
    public static byte[] RemoveTerminateDenyDacl(byte[] daclBytes)
    {
        var sd = new RawSecurityDescriptor(daclBytes, 0);
        if (sd.DiscretionaryAcl == null) return daclBytes;
        var worldSid = new SecurityIdentifier(WellKnownSidType.WorldSid, null);
        for (int i = sd.DiscretionaryAcl.Count - 1; i >= 0; i--)
        {
            if (sd.DiscretionaryAcl[i] is CommonAce ca &&
                ca.AceQualifier == AceQualifier.AccessDenied &&
                ca.AccessMask == PROCESS_TERMINATE &&
                ca.SecurityIdentifier.Equals(worldSid))
            {
                sd.DiscretionaryAcl.RemoveAce(i);
            }
        }
        byte[] target = new byte[sd.BinaryLength];
        sd.GetBinaryForm(target, 0);
        return target;
    }

    private static void SetTerminateDeny(bool deny)
    {
        if (deny == _denyApplied) return;
        try
        {
            // Pseudo-handle (-1) always has READ_CONTROL | WRITE_DAC without calling OpenProcess(PROCESS_ALL_ACCESS)
            IntPtr h = GetCurrentProcess();
            if (_originalDacl == null)
            {
                GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, null, 0, out uint need);
                if (need == 0) return;
                var buf = new byte[need];
                if (!GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, buf, need, out _)) return;
                _originalDacl = RemoveTerminateDenyDacl(buf);
            }

            byte[] target = deny ? BuildTerminateDenyDacl(_originalDacl) : _originalDacl;
            if (SetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, target))
            {
                _denyApplied = deny;
            }
        }
        catch { }
    }

    private static void EnsureWatchdogRunning()
    {
        try
        {
            if (File.Exists(ExitMarkerPath)) return;
            if (Mutex.TryOpenExisting(WatchdogMutexName, out var existing))
            {
                existing.Dispose();
                return;
            }
            string exePath = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "SaveGaze.exe");
            if (!File.Exists(exePath)) return;
            Process.Start(new ProcessStartInfo
            {
                FileName = exePath,
                Arguments = "--watchdog",
                UseShellExecute = false,
                CreateNoWindow = true,
                WorkingDirectory = AppContext.BaseDirectory
            });
        }
        catch { }
    }

    /// <summary>
    /// Hidden companion watchdog (`SaveGaze.exe --watchdog`).
    /// Exits cleanly within ~200ms when Uninstall Protection is turned OFF or a graceful exit/update starts.
    /// </summary>
    public static int RunWatchdog()
    {
        _watchdogMutexHeld = new Mutex(true, WatchdogMutexName, out bool created);
        if (!created) return 0;

        try
        {
            string cfgPath = AppConfig.GetDefaultConfigPath();
            DateTime lastCfgWrite = File.Exists(cfgPath) ? File.GetLastWriteTimeUtc(cfgPath) : DateTime.MinValue;
            bool tamperEnabled = AppConfig.Load(cfgPath).TamperGuardEnabled;
            if (!tamperEnabled || File.Exists(ExitMarkerPath)) return 0;

            SetTerminateDeny(true);

            while (true)
            {
                if (!SleepCheckCancel(600)) break;

                try
                {
                    DateTime mtime = File.Exists(cfgPath) ? File.GetLastWriteTimeUtc(cfgPath) : DateTime.MinValue;
                    if (mtime != lastCfgWrite)
                    {
                        lastCfgWrite = mtime;
                        tamperEnabled = AppConfig.Load(cfgPath).TamperGuardEnabled;
                    }
                }
                catch { }

                if (!tamperEnabled) break;

                if (Mutex.TryOpenExisting(BrandConfig.MutexName, out var mainAlive))
                {
                    mainAlive.Dispose();
                    continue;
                }

                // Double-check after 400ms to avoid racing a graceful shutdown or update
                if (!SleepCheckCancel(400)) break;
                if (Mutex.TryOpenExisting(BrandConfig.MutexName, out var again))
                {
                    again.Dispose();
                    continue;
                }

                try
                {
                    string exePath = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "SaveGaze.exe");
                    if (File.Exists(exePath))
                    {
                        Process.Start(new ProcessStartInfo
                        {
                            FileName = exePath,
                            Arguments = "--minimized --tamper-restarted",
                            UseShellExecute = false,
                            WorkingDirectory = AppContext.BaseDirectory
                        });
                    }
                }
                catch { }

                if (!SleepCheckCancel(3000)) break;
            }
            return 0;
        }
        finally
        {
            SetTerminateDeny(false);
            try { _watchdogMutexHeld?.Dispose(); } catch { }
        }
    }

    private static bool SleepCheckCancel(int totalMs)
    {
        for (int elapsed = 0; elapsed < totalMs; elapsed += 200)
        {
            if (File.Exists(ExitMarkerPath)) return false;
            Thread.Sleep(Math.Min(200, totalMs - elapsed));
        }
        return !File.Exists(ExitMarkerPath);
    }
}
