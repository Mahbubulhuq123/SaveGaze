using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using SaveGaze.Core;

namespace SaveGaze.Setup;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        bool silent = args.Any(a => a.Equals("--silent", StringComparison.OrdinalIgnoreCase));
        bool fromHost = args.Any(a => a.Equals("--from-host", StringComparison.OrdinalIgnoreCase));
        bool isElevatedRetry = args.Any(a => a.Equals("--elevated", StringComparison.OrdinalIgnoreCase));
        string? customDir = null;
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i].Equals("--dir", StringComparison.OrdinalIgnoreCase) && !string.IsNullOrWhiteSpace(args[i + 1]))
            {
                customDir = args[i + 1].Trim().Trim('"');
                break;
            }
        }
        if (silent)
        {
            string dir = !string.IsNullOrWhiteSpace(customDir) ? customDir! : SetupEngine.ResolveDefaultInstallDir();
            string lastMsg = "";
            bool ok = SetupEngine.InstallFromEmbeddedPayload(dir, null, null, launchAfter: true, msg => lastMsg = msg, fromHost: fromHost, isElevatedRetry: isElevatedRetry);
            if (!ok)
            {
                MessageBox.Show(
                    $"Automatic update failed:\n\n{lastMsg}\n\nPlease run the installer manually.",
                    $"{BrandConfig.DesktopDisplayName} Updater",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Error);
            }
            return ok ? 0 : 1;
        }

        Application.Run(new SetupForm());
        return 0;
    }
}

internal static class SetupEngine
{
    private const uint READ_CONTROL = 0x00020000;
    private const uint WRITE_DAC = 0x00040000;
    private const uint DACL_SECURITY_INFORMATION = 0x4;
    private const int PROCESS_TERMINATE = 0x0001;

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, int dwProcessId);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool GetKernelObjectSecurity(IntPtr h, uint info, byte[]? sd, uint len, out uint needed);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetKernelObjectSecurity(IntPtr h, uint info, byte[] sd);

    private static void WriteGracefulExitMarkers(string installDir)
    {
        string[] dirs =
        {
            installDir,
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), BrandConfig.AppName)
        };
        string stamp = DateTime.UtcNow.ToString("O");
        foreach (string d in dirs)
        {
            try
            {
                if (string.IsNullOrWhiteSpace(d)) continue;
                Directory.CreateDirectory(d);
                File.WriteAllText(Path.Combine(d, ".savegaze-exit.ok"), stamp);
            }
            catch { }
        }
    }

    /// <summary>
    /// Clears a stuck WorldSid PROCESS_TERMINATE deny ACE left behind by v1.3.0's ProcessGuard bug
    /// so legitimate SaveGaze-Setup updates succeed without manual intervention.
    /// </summary>
    private static bool TryClearStuckDenyDacl(int pid)
    {
        IntPtr h = OpenProcess(READ_CONTROL | WRITE_DAC, false, pid);
        if (h == IntPtr.Zero) return false;
        try
        {
            GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, null, 0, out uint need);
            if (need == 0) return false;
            var buf = new byte[need];
            if (!GetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, buf, need, out _)) return false;

            var sd = new RawSecurityDescriptor(buf, 0);
            if (sd.DiscretionaryAcl == null) return false;
            var worldSid = new SecurityIdentifier(WellKnownSidType.WorldSid, null);
            bool removed = false;
            for (int i = sd.DiscretionaryAcl.Count - 1; i >= 0; i--)
            {
                if (sd.DiscretionaryAcl[i] is CommonAce ca &&
                    ca.AceQualifier == AceQualifier.AccessDenied &&
                    ca.AccessMask == PROCESS_TERMINATE &&
                    ca.SecurityIdentifier.Equals(worldSid))
                {
                    sd.DiscretionaryAcl.RemoveAce(i);
                    removed = true;
                }
            }
            if (!removed) return false;
            var cleaned = new byte[sd.BinaryLength];
            sd.GetBinaryForm(cleaned, 0);
            return SetKernelObjectSecurity(h, DACL_SECURITY_INFORMATION, cleaned);
        }
        catch
        {
            return false;
        }
        finally
        {
            CloseHandle(h);
        }
    }

    public static string ResolveDefaultInstallDir()
    {
        try
        {
            using var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(
                $@"Software\Google\Chrome\NativeMessagingHosts\{BrandConfig.NativeHostName}");
            string? manifestPath = key?.GetValue("") as string;
            if (!string.IsNullOrWhiteSpace(manifestPath))
            {
                string? dir = Path.GetDirectoryName(manifestPath);
                if (!string.IsNullOrWhiteSpace(dir)) return dir;
            }
        }
        catch { }

        return Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            BrandConfig.AppName);
    }

    private static bool StopRunningSaveGazeProcesses(int selfPid)
    {
        bool anyProtectedProcessSurvived = false;
        foreach (string procName in new[] { BrandConfig.AppName, "SaveGaze", "ContentGuard" }.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            foreach (var p in Process.GetProcessesByName(procName))
            {
                if (p.Id == selfPid) continue;
                try
                {
                    if (p.HasExited) continue;
                    p.Kill();
                    p.WaitForExit(3000);
                }
                catch
                {
                    bool cleared = procName.Equals(BrandConfig.AppName, StringComparison.OrdinalIgnoreCase) &&
                                   TryClearStuckDenyDacl(p.Id);
                    if (cleared)
                    {
                        try
                        {
                            p.Kill();
                            p.WaitForExit(3000);
                            continue;
                        }
                        catch { }
                    }
                    try
                    {
                        if (!p.HasExited) anyProtectedProcessSurvived = true;
                    }
                    catch
                    {
                        anyProtectedProcessSurvived = true;
                    }
                }
            }
        }
        return anyProtectedProcessSurvived;
    }

    public static bool InstallFromEmbeddedPayload(
        string installDir,
        string? password,
        string? extensionId,
        bool launchAfter,
        Action<string>? onProgress = null,
        bool fromHost = false,
        bool isElevatedRetry = false)
    {
        try
        {
            int selfPid = Process.GetCurrentProcess().Id;
            string selfExe = Assembly.GetExecutingAssembly().Location;

            // If SaveGaze is already running (possibly elevated with Uninstall Protection ON) and no custom
            // password/extensionId was entered, hand off the verified installer over the user-accessible pipe.
            if (!fromHost && string.IsNullOrWhiteSpace(password) && string.IsNullOrWhiteSpace(extensionId) &&
                File.Exists(selfExe))
            {
                var runningIds = Process.GetProcessesByName(BrandConfig.AppName)
                    .Where(p => p.Id != selfPid)
                    .Select(p => p.Id)
                    .ToList();
                if (runningIds.Count > 0 &&
                    string.Equals(
                        Path.GetFullPath(installDir).TrimEnd('\\', '/'),
                        Path.GetFullPath(ResolveDefaultInstallDir()).TrimEnd('\\', '/'),
                        StringComparison.OrdinalIgnoreCase))
                {
                    onProgress?.Invoke("Handing off update to running SaveGaze service...");
                    try
                    {
                        using (var pipe = new System.IO.Pipes.NamedPipeClientStream(".", BrandConfig.PipeName, System.IO.Pipes.PipeDirection.Out))
                        {
                            pipe.Connect(800);
                            byte[] bytes = System.Text.Encoding.UTF8.GetBytes($"apply_update:{selfExe}\n");
                            pipe.Write(bytes, 0, bytes.Length);
                            pipe.Flush();
                        }
                        for (int i = 0; i < 16; i++)
                        {
                            Thread.Sleep(250);
                            bool anyOldAlive = runningIds.Any(id =>
                            {
                                try { return !Process.GetProcessById(id).HasExited; } catch { return false; }
                            });
                            if (!anyOldAlive)
                            {
                                onProgress?.Invoke("Update handed off cleanly! Completing in background...");
                                return true;
                            }
                        }
                    }
                    catch { }
                }
            }

            Directory.CreateDirectory(installDir);
            string updatingMarker = Path.Combine(installDir, ".updating");
            string nativeCmdPath = Path.Combine(installDir, "savegaze-native-host.cmd");
            string trashDir = Path.Combine(installDir, ".update-trash");
            string exePath = Path.Combine(installDir, "SaveGaze.exe");
            string? origNativeCmd = null;
            bool nativeHostRestored = false;
            var utf8NoBom = new System.Text.UTF8Encoding(false);

            try { if (Directory.Exists(trashDir)) Directory.Delete(trashDir, true); } catch { }

            try
            {
                try { File.WriteAllText(updatingMarker, DateTime.UtcNow.ToString("O")); } catch { }
                // Pause the native-host shim immediately so Brave cannot respawn SaveGaze.exe mid-extraction
                try
                {
                    if (File.Exists(nativeCmdPath))
                    {
                        origNativeCmd = File.ReadAllText(nativeCmdPath);
                        File.WriteAllText(nativeCmdPath, "@echo off\r\nexit /b 0\r\n", utf8NoBom);
                    }
                }
                catch { }

                onProgress?.Invoke("Stopping existing SaveGaze / ContentGuard processes...");
                WriteGracefulExitMarkers(installDir);

                // Give v1.4.1+ host / watchdog processes a clean window to exit on their own first
                if (fromHost)
                {
                    for (int w = 0; w < 17; w++)
                    {
                        bool anyRunning = Process.GetProcessesByName(BrandConfig.AppName).Any(p => p.Id != selfPid);
                        if (!anyRunning) break;
                        Thread.Sleep(150);
                    }
                }
                else
                {
                    Thread.Sleep(350);
                }

                StopRunningSaveGazeProcesses(selfPid);
                Thread.Sleep(250);
                bool anyProtectedProcessSurvived = StopRunningSaveGazeProcesses(selfPid);

                // Fallback for elevated SaveGaze processes: re-launch installer elevated once cleanly
                if (anyProtectedProcessSurvived && !isElevatedRetry && File.Exists(selfExe))
                {
                    onProgress?.Invoke("Requesting administrator permission to update elevated SaveGaze...");
                    using var elev = Process.Start(new ProcessStartInfo
                    {
                        FileName = selfExe,
                        Arguments = $"--silent --from-host --elevated --dir \"{installDir.TrimEnd('\\', '/')}\"",
                        Verb = "runas",
                        UseShellExecute = true
                    });
                    elev?.WaitForExit();
                    bool elevOk = elev != null && elev.ExitCode == 0;
                    if (elevOk) nativeHostRestored = true;
                    return elevOk;
                }

                using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("SaveGaze.Setup.payload.zip");
                if (stream == null)
                {
                    onProgress?.Invoke("Error: Embedded payload not found in installer.");
                    return false;
                }

                onProgress?.Invoke($"Extracting {BrandConfig.DesktopDisplayName} files to {installDir}...");
                string fullRoot = Path.GetFullPath(installDir);
                if (!fullRoot.EndsWith(Path.DirectorySeparatorChar.ToString())) fullRoot += Path.DirectorySeparatorChar;
                using (var archive = new ZipArchive(stream, ZipArchiveMode.Read))
                {
                    foreach (var entry in archive.Entries)
                    {
                        if (string.IsNullOrEmpty(entry.Name)) continue;
                        string destPath = Path.GetFullPath(Path.Combine(fullRoot, entry.FullName));
                        if (!destPath.StartsWith(fullRoot, StringComparison.OrdinalIgnoreCase)) continue;
                        string? parent = Path.GetDirectoryName(destPath);
                        if (!string.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
                        for (int attempt = 1; ; attempt++)
                        {
                            try
                            {
                                entry.ExtractToFile(destPath, overwrite: true);
                                break;
                            }
                            catch (Exception ex) when ((ex is IOException or UnauthorizedAccessException) && attempt < 8)
                            {
                                StopRunningSaveGazeProcesses(selfPid);
                                if (attempt >= 2 && File.Exists(destPath))
                                {
                                    // NTFS allows renaming image-mapped DLLs (e.g. clrjit.dll) even while held open
                                    try
                                    {
                                        Directory.CreateDirectory(trashDir);
                                        File.Move(destPath, Path.Combine(trashDir, Path.GetFileName(destPath) + "." + Guid.NewGuid().ToString("N")));
                                    }
                                    catch { }
                                }
                                Thread.Sleep(150 * attempt);
                            }
                        }
                    }
                }

                onProgress?.Invoke("Configuring Windows integration, Native Messaging, and Incognito shield...");
                var argList = new List<string> { "--install" };
                if (!string.IsNullOrWhiteSpace(password))
                {
                    argList.Add("--password");
                    argList.Add($"\"{password!.Replace("\"", "\\\"")}\"");
                }
                if (!string.IsNullOrWhiteSpace(extensionId))
                {
                    argList.Add("--extension-id");
                    argList.Add($"\"{extensionId!.Replace("\"", "")}\"");
                }

                using (var proc = Process.Start(new ProcessStartInfo
                {
                    FileName = exePath,
                    Arguments = string.Join(" ", argList),
                    WorkingDirectory = installDir,
                    CreateNoWindow = true,
                    UseShellExecute = false
                }))
                {
                    bool exited = proc != null && proc.WaitForExit(20000);
                    if (exited && proc!.ExitCode == 0) nativeHostRestored = true;
                }

                CreateShortcut(
                    Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), $"{BrandConfig.DesktopDisplayName}.lnk"),
                    exePath, installDir);
                CreateShortcut(
                    Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), $"{BrandConfig.DesktopDisplayName}.lnk"),
                    exePath, installDir);
            }
            finally
            {
                try { if (File.Exists(updatingMarker)) File.Delete(updatingMarker); } catch { }
                if (!nativeHostRestored && origNativeCmd != null)
                {
                    try { File.WriteAllText(nativeCmdPath, origNativeCmd, utf8NoBom); } catch { }
                }
                try { if (Directory.Exists(trashDir)) Directory.Delete(trashDir, true); } catch { }
            }

            onProgress?.Invoke("Installation complete!");
            if (launchAfter && File.Exists(exePath))
            {
                Process.Start(new ProcessStartInfo { FileName = exePath, WorkingDirectory = installDir, UseShellExecute = true });
            }
            return true;
        }
        catch (Exception ex)
        {
            onProgress?.Invoke("Install failed: " + ex.Message);
            return false;
        }
    }

    private static void CreateShortcut(string lnkPath, string targetExe, string workDir)
    {
        try
        {
            string ps = $"$ws = New-Object -ComObject WScript.Shell; " +
                        $"$sc = $ws.CreateShortcut('{lnkPath.Replace("'", "''")}'); " +
                        $"$sc.TargetPath = '{targetExe.Replace("'", "''")}'; " +
                        $"$sc.WorkingDirectory = '{workDir.Replace("'", "''")}'; " +
                        $"$sc.Save()";
            using var p = Process.Start(new ProcessStartInfo
            {
                FileName = "powershell",
                Arguments = $"-NoProfile -Command \"{ps}\"",
                CreateNoWindow = true,
                UseShellExecute = false
            });
            p?.WaitForExit(5000);
        }
        catch { }
    }
}

public sealed class SetupForm : Form
{
    private readonly TextBox _txtPath;
    private readonly TextBox _txtPassword;
    private readonly TextBox _txtExtId;
    private readonly Label _lblStatus;
    private readonly Button _btnInstall;

    public SetupForm()
    {
        Text = $"{BrandConfig.DesktopDisplayName} v{BrandConfig.AppVersion} — Setup";
        Size = new Size(560, 404);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        BackColor = Color.FromArgb(20, 20, 21);
        ForeColor = Color.FromArgb(237, 237, 237);
        Font = new Font("Segoe UI", 9.5f);

        Controls.Add(new Label
        {
            Text = $"Install {BrandConfig.DesktopDisplayName} ({BrandConfig.ArabicTag})",
            Font = new Font("Segoe UI", 13.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            Location = new Point(24, 16),
            AutoSize = true
        });
        Controls.Add(new Label
        {
            Text = "Includes on-device ONNX screen blur, WASAPI audio guard, and browser extension.",
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 48),
            Size = new Size(500, 22)
        });

        string defaultDir = SetupEngine.ResolveDefaultInstallDir();
        Controls.Add(new Label { Text = "Install directory", ForeColor = Color.FromArgb(161, 161, 166), Location = new Point(24, 88), AutoSize = true });
        _txtPath = new TextBox { Text = defaultDir, Location = new Point(24, 112), Size = new Size(412, 26), BackColor = Color.FromArgb(35, 35, 37), ForeColor = Color.FromArgb(237, 237, 237), BorderStyle = BorderStyle.FixedSingle };
        var btnBrowse = new Button { Text = "Browse...", Location = new Point(444, 111), Size = new Size(80, 28), BackColor = Color.FromArgb(35, 35, 37), ForeColor = Color.FromArgb(237, 237, 237), FlatStyle = FlatStyle.Flat, Cursor = Cursors.Hand };
        btnBrowse.FlatAppearance.BorderSize = 1;
        btnBrowse.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        btnBrowse.Click += (_, _) =>
        {
            using var dlg = new FolderBrowserDialog { SelectedPath = _txtPath.Text };
            if (dlg.ShowDialog(this) == DialogResult.OK) _txtPath.Text = dlg.SelectedPath;
        };
        Controls.Add(_txtPath);
        Controls.Add(btnBrowse);

        Controls.Add(new Label { Text = "Master password (optional if already set)", ForeColor = Color.FromArgb(161, 161, 166), Location = new Point(24, 152), AutoSize = true });
        _txtPassword = new TextBox { PasswordChar = '*', Location = new Point(24, 176), Size = new Size(500, 26), BackColor = Color.FromArgb(35, 35, 37), ForeColor = Color.FromArgb(237, 237, 237), BorderStyle = BorderStyle.FixedSingle };
        Controls.Add(_txtPassword);

        Controls.Add(new Label { Text = "Chrome or Brave extension ID (optional)", ForeColor = Color.FromArgb(161, 161, 166), Location = new Point(24, 214), AutoSize = true });
        _txtExtId = new TextBox { Location = new Point(24, 238), Size = new Size(500, 26), BackColor = Color.FromArgb(35, 35, 37), ForeColor = Color.FromArgb(237, 237, 237), BorderStyle = BorderStyle.FixedSingle };
        Controls.Add(_txtExtId);

        _lblStatus = new Label { Text = "Ready to install.", Location = new Point(24, 276), Size = new Size(500, 32), ForeColor = Color.FromArgb(63, 185, 132) };
        Controls.Add(_lblStatus);

        _btnInstall = new Button
        {
            Text = $"Install and launch {BrandConfig.AppName}",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            BackColor = Color.FromArgb(237, 237, 237),
            ForeColor = Color.FromArgb(20, 20, 21),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(284, 316),
            Size = new Size(240, 36),
            Cursor = Cursors.Hand
        };
        _btnInstall.FlatAppearance.BorderSize = 0;
        _btnInstall.Click += async (_, _) => await RunInstallAsync();
        Controls.Add(_btnInstall);
    }

    private async Task RunInstallAsync()
    {
        _btnInstall.Enabled = false;
        string dir = _txtPath.Text.Trim();
        string pw = _txtPassword.Text;
        string ext = _txtExtId.Text.Trim();

        bool ok = await Task.Run(() => SetupEngine.InstallFromEmbeddedPayload(
            dir, pw, ext, launchAfter: true,
            msg => BeginInvoke(() => _lblStatus.Text = msg)));

        if (ok)
        {
            Close();
        }
        else
        {
            _btnInstall.Enabled = true;
            _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
        }
    }
}
