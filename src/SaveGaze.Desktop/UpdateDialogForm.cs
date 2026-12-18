using System.Diagnostics;
using System.Drawing;
using System.Net.Http.Headers;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

public sealed class UpdateDialogForm : Form
{
    private readonly PcUpdateInfo _info;
    private readonly AppConfig _config;
    private readonly ProgressBar _progressBar;
    private readonly Label _lblStatus;
    private readonly Button _btnUpdate;
    private readonly Button _btnLater;
    private readonly Button _btnSkip;
    private CancellationTokenSource? _dlCts;
    private readonly Action? _exitForUpdate;

    public UpdateDialogForm(PcUpdateInfo info, AppConfig config, Action? exitForUpdate = null)
    {
        _info = info;
        _config = config;
        _exitForUpdate = exitForUpdate;

        Text = $"{BrandConfig.DesktopDisplayName} — Update Available";
        Size = new Size(520, 400);
        StartPosition = FormStartPosition.CenterParent;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        BackColor = Color.FromArgb(20, 20, 21);
        ForeColor = Color.FromArgb(237, 237, 237);
        Font = new Font("Segoe UI", 9.5f);

        Controls.Add(new Label
        {
            Text = $"Update available: v{info.VersionName}",
            Font = new Font("Segoe UI", 13.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            Location = new Point(24, 16),
            Size = new Size(456, 32)
        });

        string sizeText = info.SizeBytes > 0 ? $" ({info.SizeBytes / (1024.0 * 1024.0):F1} MB)" : "";
        Controls.Add(new Label
        {
            Text = $"Installed: v{BrandConfig.AppVersion}  ·  Latest: v{info.VersionName}{sizeText}",
            Font = new Font("Segoe UI", 9f),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 52),
            Size = new Size(456, 22)
        });

        var txtNotes = new TextBox
        {
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Vertical,
            Location = new Point(24, 84),
            Size = new Size(456, 152),
            BackColor = Color.FromArgb(25, 25, 27),
            ForeColor = Color.FromArgb(161, 161, 166),
            BorderStyle = BorderStyle.FixedSingle,
            Text = string.IsNullOrWhiteSpace(info.ReleaseNotes)
                ? "Detection improvements and bug fixes."
                : info.ReleaseNotes
        };
        Controls.Add(txtNotes);

        _progressBar = new ProgressBar
        {
            Location = new Point(24, 248),
            Size = new Size(456, 16),
            Minimum = 0,
            Maximum = 100,
            Visible = false
        };
        Controls.Add(_progressBar);

        _lblStatus = new Label
        {
            Text = $"Package: {info.AssetName}",
            Font = new Font("Segoe UI", 8.5f),
            ForeColor = Color.FromArgb(133, 133, 139),
            Location = new Point(24, 272),
            Size = new Size(456, 22)
        };
        Controls.Add(_lblStatus);

        _btnUpdate = new Button
        {
            Text = "Download and install",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            BackColor = Color.FromArgb(237, 237, 237),
            ForeColor = Color.FromArgb(20, 20, 21),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(276, 308),
            Size = new Size(204, 36),
            Cursor = Cursors.Hand
        };
        _btnUpdate.FlatAppearance.BorderSize = 0;
        _btnUpdate.Click += async (_, _) => await DownloadAndRunAsync();
        Controls.Add(_btnUpdate);

        _btnLater = new Button
        {
            Text = "Remind in 24h",
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(152, 308),
            Size = new Size(116, 36),
            Cursor = Cursors.Hand
        };
        _btnLater.FlatAppearance.BorderSize = 1;
        _btnLater.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        _btnLater.Click += (_, _) =>
        {
            _config.RemindMeLaterUntilMs = DateTimeOffset.UtcNow.AddHours(24).ToUnixTimeMilliseconds();
            _config.Save();
            Close();
        };
        Controls.Add(_btnLater);

        _btnSkip = new Button
        {
            Text = "Skip version",
            BackColor = Color.FromArgb(25, 25, 27),
            ForeColor = Color.FromArgb(161, 161, 166),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(24, 308),
            Size = new Size(116, 36),
            Cursor = Cursors.Hand
        };
        _btnSkip.FlatAppearance.BorderSize = 1;
        _btnSkip.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        _btnSkip.Click += (_, _) =>
        {
            _config.DismissedUpdateVersion = _info.VersionName;
            _config.Save();
            Close();
        };
        Controls.Add(_btnSkip);

        FormClosing += (_, _) => _dlCts?.Cancel();
    }

    private async Task DownloadAndRunAsync()
    {
        _btnUpdate.Enabled = false;
        _btnLater.Enabled = false;
        _btnSkip.Enabled = false;
        _progressBar.Visible = true;
        _lblStatus.Text = "Downloading update...";
        _dlCts = new CancellationTokenSource();

        bool launchedInstaller = false;
        try
        {
            // Keep update downloads inside install directory (K:\) when writable, falling back to LocalAppData
            string updateDir = Path.Combine(AppContext.BaseDirectory, "updates");
            try
            {
                Directory.CreateDirectory(updateDir);
            }
            catch
            {
                updateDir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    BrandConfig.AppName, "updates");
                Directory.CreateDirectory(updateDir);
            }
            string targetFile = Path.Combine(updateDir, _info.AssetName);
            string tmpFile = targetFile + ".tmp";

            using var client = new HttpClient { Timeout = TimeSpan.FromMinutes(10) };
            client.DefaultRequestHeaders.UserAgent.Add(new ProductInfoHeaderValue(BrandConfig.AppName + "PC", BrandConfig.AppVersion));

            using var resp = await client.GetAsync(_info.DownloadUrl, HttpCompletionOption.ResponseHeadersRead, _dlCts.Token);
            resp.EnsureSuccessStatusCode();
            long total = resp.Content.Headers.ContentLength ?? _info.SizeBytes;

            await using (var src = await resp.Content.ReadAsStreamAsync(_dlCts.Token))
            await using (var dst = File.Create(tmpFile))
            {
                byte[] buf = new byte[16384];
                long readTotal = 0;
                int n;
                while ((n = await src.ReadAsync(buf, _dlCts.Token)) > 0)
                {
                    await dst.WriteAsync(buf.AsMemory(0, n), _dlCts.Token);
                    readTotal += n;
                    if (total > 0)
                    {
                        int pct = Math.Clamp((int)(readTotal * 100 / total), 0, 100);
                        _progressBar.Value = pct;
                        _lblStatus.Text = $"Downloading: {readTotal / (1024.0 * 1024.0):F1} / {total / (1024.0 * 1024.0):F1} MB ({pct}%)";
                    }
                }
            }

            File.Move(tmpFile, targetFile, overwrite: true);
            _lblStatus.Text = "Download complete. Launching installer...";

            if (targetFile.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
            {
                ProcessGuard.PrepareForGracefulExit();
                string installDir = AppContext.BaseDirectory.TrimEnd('\\', '/');
                Process.Start(new ProcessStartInfo
                {
                    FileName = targetFile,
                    Arguments = $"--silent --from-host --dir \"{installDir}\"",
                    UseShellExecute = true
                });
                launchedInstaller = true;
                // Updates never need a challenge, even with Uninstall Protection ON
                if (_exitForUpdate != null) _exitForUpdate();
                else Environment.Exit(0);
            }
            else
            {
                Process.Start(new ProcessStartInfo { FileName = "explorer.exe", Arguments = $"/select,\"{targetFile}\"", UseShellExecute = true });
                Close();
            }
        }
        catch (Exception ex)
        {
            if (launchedInstaller)
            {
                Environment.Exit(0);
                return;
            }
            _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
            _lblStatus.Text = "Download failed: " + ex.Message;
            _btnUpdate.Enabled = true;
            _btnLater.Enabled = true;
            _btnSkip.Enabled = true;
        }
    }
}
