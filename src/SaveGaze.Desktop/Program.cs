using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Reflection;
using System.Security.AccessControl;
using System.Security.Principal;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        if (args.Any(a => a.Equals("--native-host", StringComparison.OrdinalIgnoreCase)) ||
            args.Any(a => a.StartsWith("chrome-extension://", StringComparison.OrdinalIgnoreCase)))
        {
            return NativeMessagingHost.RunLoop();
        }

        if (args.Any(a => a.Equals("--watchdog", StringComparison.OrdinalIgnoreCase)))
        {
            return ProcessGuard.RunWatchdog();
        }

        if (args.Any(a => a.Equals("--verify", StringComparison.OrdinalIgnoreCase)))
        {
            int idx = Array.FindIndex(args, a => a.Equals("--verify", StringComparison.OrdinalIgnoreCase));
            string action = idx >= 0 && idx + 1 < args.Length ? args[idx + 1] : "Protection Feature";
            var cfg = AppConfig.Load();
            bool passed = VerificationDialogForm.VerifyProtectionChange(action, cfg, null, requireSentence: true);
            return passed ? 0 : 1;
        }

        if (args.Any(a => a.Equals("--install", StringComparison.OrdinalIgnoreCase)))
        {
            string? extId = GetArgValue(args, "--extension-id");
            string? pw = GetArgValue(args, "--password");
            var (ok, _) = InstallerEngine.Install(AppContext.BaseDirectory, extId, pw);
            return ok ? 0 : 1;
        }

        if (args.Any(a => a.Equals("--uninstall", StringComparison.OrdinalIgnoreCase)))
        {
            var cfg = AppConfig.Load();
            if (!ContentGuardRules.CanUninstallApp(cfg.TamperGuardEnabled))
            {
                MessageBox.Show(
                    $"Uninstall Protection is ON. {BrandConfig.DesktopDisplayName} cannot be uninstalled while Uninstall Protection is active.\n\nTurn OFF 'Uninstall Protection' inside {BrandConfig.DesktopDisplayName} first (requires Commitment Challenge).",
                    BrandConfig.DesktopDisplayName,
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Warning);
                return 1;
            }
            var (ok, log) = InstallerEngine.Uninstall(AppContext.BaseDirectory);
            MessageBox.Show(log, BrandConfig.DesktopDisplayName, MessageBoxButtons.OK,
                ok ? MessageBoxIcon.Information : MessageBoxIcon.Warning);
            return ok ? 0 : 1;
        }

        using var singleInstance = new Mutex(initiallyOwned: true, BrandConfig.MutexName, out bool createdNew);
        if (!createdNew)
        {
            NativeMessagingHost.NotifyDesktopService("show_ui");
            return 0;
        }

        ProcessGuard.ClearGracefulExitMarker();
        try
        {
            string trashDir = Path.Combine(AppContext.BaseDirectory, ".update-trash");
            if (Directory.Exists(trashDir)) Directory.Delete(trashDir, true);
        }
        catch { }
        bool minimized = args.Any(a => a.Equals("--minimized", StringComparison.OrdinalIgnoreCase));
        bool tamperRestarted = args.Any(a => a.Equals("--tamper-restarted", StringComparison.OrdinalIgnoreCase));
        var form = new MainForm(startMinimized: minimized, tamperRestarted: tamperRestarted);
        StartPipeListener(form);
        StartScanPipeListener(form);
        Application.Run(form);
        return 0;
    }

    private static string? GetArgValue(string[] args, string flag)
    {
        int idx = Array.FindIndex(args, a => a.Equals(flag, StringComparison.OrdinalIgnoreCase));
        return idx >= 0 && idx + 1 < args.Length ? args[idx + 1] : null;
    }

    private static NamedPipeServerStream CreateUserAccessiblePipe()
    {
        var security = new PipeSecurity();
        var user = WindowsIdentity.GetCurrent().User;
        if (user != null)
        {
            security.AddAccessRule(new PipeAccessRule(user, PipeAccessRights.FullControl, AccessControlType.Allow));
        }
        return NamedPipeServerStreamAcl.Create(
            BrandConfig.PipeName,
            PipeDirection.In,
            1,
            PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous,
            0,
            0,
            security);
    }

    private static bool IsVerifiedSaveGazeInstaller(string path)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(path) || !path.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) return false;
            var fi = new FileInfo(path);
            if (!fi.Exists || fi.Length < 5L * 1024 * 1024) return false;
            var an = AssemblyName.GetAssemblyName(path);
            if (!string.Equals(an.Name, "SaveGaze-Setup", StringComparison.OrdinalIgnoreCase)) return false;
            var vi = FileVersionInfo.GetVersionInfo(path);
            return string.Equals(vi.ProductName, "SaveGaze-Setup", StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    private static void StartPipeListener(MainForm form)
    {
        Task.Run(async () =>
        {
            while (!form.IsDisposed)
            {
                try
                {
                    using var server = CreateUserAccessiblePipe();
                    await server.WaitForConnectionAsync();
                    using var reader = new StreamReader(server);
                    string? line = await reader.ReadLineAsync();
                    if (string.IsNullOrWhiteSpace(line)) continue;

                    if (line == "reload_config")
                    {
                        form.ReloadConfigFromDisk();
                    }
                    else if (line == "ext_heartbeat")
                    {
                        form.NoteExtensionHeartbeat();
                    }
                    else if (line.StartsWith("apply_update:", StringComparison.Ordinal))
                    {
                        // Verify installer identity before exiting so external updates work even while elevated + Uninstall Protection ON,
                        // without allowing arbitrary processes to terminate SaveGaze.
                        string installerPath = line["apply_update:".Length..].Trim();
                        if (IsVerifiedSaveGazeInstaller(installerPath))
                        {
                            ProcessGuard.PrepareForGracefulExit();
                            string installDir = AppContext.BaseDirectory.TrimEnd('\\', '/');
                            Process.Start(new ProcessStartInfo
                            {
                                FileName = installerPath,
                                Arguments = $"--silent --from-host --dir \"{installDir}\"",
                                UseShellExecute = true
                            });
                            form.ExitForUpdate();
                        }
                    }
                    else if (line == "show_ui")
                    {
                        form.BeginInvoke(() =>
                        {
                            form.ShowInTaskbar = true;
                            form.Show();
                            form.WindowState = FormWindowState.Normal;
                            form.BringToFront();
                        });
                    }
                    else if (line.StartsWith("intimate_caption:", StringComparison.Ordinal))
                    {
                        form.HandleRemoteIntimateCaption(line["intimate_caption:".Length..]);
                    }
                }
                catch
                {
                    await Task.Delay(400);
                }
            }
        });
    }

    private static NamedPipeServerStream CreateUserAccessibleScanPipe()
    {
        var security = new PipeSecurity();
        var user = WindowsIdentity.GetCurrent().User;
        if (user != null)
        {
            // FullControl includes CreateNewInstance so multi-instance listening never throws UnauthorizedAccessException
            security.AddAccessRule(new PipeAccessRule(user, PipeAccessRights.FullControl, AccessControlType.Allow));
        }
        return NamedPipeServerStreamAcl.Create(
            BrandConfig.ScanPipeName,
            PipeDirection.InOut,
            NamedPipeServerStream.MaxAllowedServerInstances,
            PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous,
            0,
            0,
            security);
    }

    private static void StartScanPipeListener(MainForm form)
    {
        Task.Run(async () =>
        {
            long lastPipeErrMs = 0;
            while (!form.IsDisposed)
            {
                NamedPipeServerStream? server = null;
                try
                {
                    server = CreateUserAccessibleScanPipe();
                    await server.WaitForConnectionAsync();
                    var connected = server;
                    server = null;
                    _ = Task.Run(async () =>
                    {
                        using (connected)
                        using (var reader = new StreamReader(connected, System.Text.Encoding.UTF8, false, 65536, leaveOpen: true))
                        using (var writer = new StreamWriter(connected, new System.Text.UTF8Encoding(false), 4096, leaveOpen: true) { AutoFlush = true })
                        {
                            try
                            {
                                while (!form.IsDisposed && connected.IsConnected)
                                {
                                    string? line = await reader.ReadLineAsync();
                                    if (line == null) break;
                                    if (line.Length == 0) continue;
                                    if (line == "__ping__")
                                    {
                                        form.NoteExtensionHeartbeat();
                                        await writer.WriteLineAsync("""{"status":"ok"}""");
                                        continue;
                                    }
                                    string reply = form.ScanImageFromPipe(line) ?? """{"status":"ok","blur":false,"boxes":[]}""";
                                    await writer.WriteLineAsync(reply);
                                }
                            }
                            catch { }
                        }
                    });
                }
                catch (Exception ex)
                {
                    server?.Dispose();
                    long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    if (now - lastPipeErrMs >= 10_000)
                    {
                        lastPipeErrMs = now;
                        DiagLog.Write($"SCAN PIPE ERROR: {ex.GetType().Name}: {ex.Message}");
                    }
                    await Task.Delay(200);
                }
            }
        });
    }
}
