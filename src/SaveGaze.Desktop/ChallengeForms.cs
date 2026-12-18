using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

public sealed class NoPasteTextBox : TextBox
{
    private const int WM_PASTE = 0x0302;
    private const int WM_CONTEXTMENU = 0x007B;

    public NoPasteTextBox()
    {
        ShortcutsEnabled = false;
        ContextMenuStrip = new ContextMenuStrip();
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_PASTE || m.Msg == WM_CONTEXTMENU) return;
        base.WndProc(ref m);
    }

    protected override void OnKeyDown(KeyEventArgs e)
    {
        if ((e.Control && e.KeyCode == Keys.V) || (e.Shift && e.KeyCode == Keys.Insert))
        {
            e.SuppressKeyPress = true;
            return;
        }
        base.OnKeyDown(e);
    }
}

public sealed class SentenceChallengeForm : Form
{
    private readonly string _targetSentence;
    private int _remainingSeconds = ContentGuardRules.ChallengeSeconds;
    private readonly System.Windows.Forms.Timer _countdownTimer;

    private readonly PictureBox _picSentence;
    private readonly NoPasteTextBox _txtInput;
    private readonly Label _lblTimer;
    private readonly Label _lblStatus;
    private readonly Button _btnSubmit;
    private readonly ProgressBar _prgTime;

    public SentenceChallengeForm(string actionTitle)
    {
        var list = ContentGuardLists.CommitmentSentences;
        _targetSentence = list[Random.Shared.Next(list.Count)];

        Text = $"{BrandConfig.AppName} — {actionTitle} Commitment Challenge";
        Size = new Size(680, 480);
        MinimumSize = new Size(680, 480);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        TopMost = true;
        BackColor = Color.FromArgb(20, 20, 21);
        ForeColor = Color.FromArgb(237, 237, 237);
        Font = new Font("Segoe UI", 9.5f);
        TryLoadAppIcon();

        Controls.Add(new Label
        {
            Text = "Commitment challenge",
            Font = new Font("Segoe UI", 12f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            Location = new Point(24, 16),
            AutoSize = true
        });

        Controls.Add(new Label
        {
            Text = $"To authorize {actionTitle.ToLowerInvariant()}, type the commitment sentence below before the timer ends. Paste is disabled.",
            Font = new Font("Segoe UI", 9f),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 44),
            Size = new Size(616, 36)
        });

        _lblTimer = new Label
        {
            Text = $"Time remaining: 0:{_remainingSeconds:D2}",
            Font = new Font("Segoe UI", 11.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(212, 160, 83),
            Location = new Point(24, 88),
            AutoSize = true
        };
        Controls.Add(_lblTimer);

        _prgTime = new ProgressBar
        {
            Location = new Point(240, 92),
            Size = new Size(400, 16),
            Maximum = ContentGuardRules.ChallengeSeconds,
            Value = ContentGuardRules.ChallengeSeconds
        };
        Controls.Add(_prgTime);

        _picSentence = new PictureBox
        {
            Location = new Point(24, 120),
            Size = new Size(616, 112),
            BorderStyle = BorderStyle.FixedSingle,
            BackColor = Color.FromArgb(25, 25, 27)
        };
        _picSentence.Paint += OnSentenceCanvasPaint;
        Controls.Add(_picSentence);

        Controls.Add(new Label
        {
            Text = "Type the sentence exactly as shown:",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = Color.FromArgb(133, 133, 139),
            Location = new Point(24, 240),
            AutoSize = true
        });

        _txtInput = new NoPasteTextBox
        {
            Location = new Point(24, 264),
            Size = new Size(616, 80),
            Multiline = true,
            Font = new Font("Segoe UI", 10.5f),
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            BorderStyle = BorderStyle.FixedSingle
        };
        _txtInput.TextChanged += OnInputTextChanged;
        Controls.Add(_txtInput);

        _lblStatus = new Label
        {
            Text = $"0 / {_targetSentence.Length} characters matched",
            Font = new Font("Segoe UI", 9f),
            ForeColor = Color.FromArgb(133, 133, 139),
            Location = new Point(24, 352),
            AutoSize = true
        };
        Controls.Add(_lblStatus);

        _btnSubmit = new Button
        {
            Text = "Verify and proceed",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            BackColor = Color.FromArgb(217, 72, 84),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(480, 384),
            Size = new Size(160, 36),
            Enabled = false,
            Cursor = Cursors.Hand
        };
        _btnSubmit.FlatAppearance.BorderSize = 0;
        _btnSubmit.Click += OnSubmitClick;
        Controls.Add(_btnSubmit);

        var btnCancel = new Button
        {
            Text = "Cancel",
            Font = new Font("Segoe UI", 9.5f),
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(372, 384),
            Size = new Size(96, 36),
            Cursor = Cursors.Hand
        };
        btnCancel.FlatAppearance.BorderSize = 1;
        btnCancel.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        btnCancel.Click += (_, _) =>
        {
            DialogResult = DialogResult.Cancel;
            Close();
        };
        Controls.Add(btnCancel);

        _countdownTimer = new System.Windows.Forms.Timer { Interval = 1000 };
        _countdownTimer.Tick += OnCountdownTick;
        _countdownTimer.Start();
    }

    private void TryLoadAppIcon()
    {
        string ico = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze.ico");
        if (File.Exists(ico))
        {
            try { Icon = new Icon(ico); } catch { }
        }
    }

    private void OnSentenceCanvasPaint(object? sender, PaintEventArgs e)
    {
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.TextRenderingHint = TextRenderingHint.AntiAliasGridFit;

        using var gridPen = new Pen(Color.FromArgb(35, 35, 37), 1);
        for (int x = 0; x < _picSentence.Width; x += 24) g.DrawLine(gridPen, x, 0, x, _picSentence.Height);
        for (int y = 0; y < _picSentence.Height; y += 24) g.DrawLine(gridPen, 0, y, _picSentence.Width, y);

        using var font = new Font("Segoe UI", 11.5f, FontStyle.Bold);
        using var brush = new SolidBrush(Color.FromArgb(237, 237, 237));
        using var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
        var rect = new Rectangle(12, 10, _picSentence.Width - 24, _picSentence.Height - 20);
        g.DrawString(_targetSentence, font, brush, rect, sf);
    }

    private void OnCountdownTick(object? sender, EventArgs e)
    {
        _remainingSeconds--;
        if (_remainingSeconds <= 0)
        {
            _countdownTimer.Stop();
            _lblTimer.Text = "Time expired";
            _lblTimer.ForeColor = Color.FromArgb(217, 72, 84);
            _prgTime.Value = 0;
            _txtInput.Enabled = false;
            _btnSubmit.Enabled = false;
            MessageBox.Show(
                $"Time expired. Action blocked by {BrandConfig.AppName}.",
                "Time Expired", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            DialogResult = DialogResult.Cancel;
            Close();
            return;
        }

        _lblTimer.Text = $"Time remaining: 0:{_remainingSeconds:D2}";
        _prgTime.Value = Math.Max(0, _remainingSeconds);
        if (_remainingSeconds <= 10) _lblTimer.ForeColor = Color.FromArgb(217, 72, 84);
    }

    private void OnInputTextChanged(object? sender, EventArgs e)
    {
        string current = _txtInput.Text;
        int matchCount = 0;
        int len = Math.Min(current.Length, _targetSentence.Length);
        for (int i = 0; i < len; i++)
        {
            if (current[i] == _targetSentence[i]) matchCount++;
            else break;
        }

        if (matchCount == _targetSentence.Length && current.Length == _targetSentence.Length)
        {
            _lblStatus.ForeColor = Color.FromArgb(63, 185, 132);
            _lblStatus.Text = "Sentence matched";
            _btnSubmit.Enabled = true;
        }
        else
        {
            _lblStatus.ForeColor = matchCount == current.Length ? Color.FromArgb(133, 133, 139) : Color.FromArgb(217, 72, 84);
            _lblStatus.Text = $"{matchCount} / {_targetSentence.Length} characters matched";
            _btnSubmit.Enabled = false;
        }
    }

    private void OnSubmitClick(object? sender, EventArgs e)
    {
        if (_txtInput.Text.Trim() == _targetSentence.Trim())
        {
            _countdownTimer.Stop();
            DialogResult = DialogResult.OK;
            Close();
        }
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        _countdownTimer.Stop();
        _countdownTimer.Dispose();
        base.OnFormClosing(e);
    }

    public static bool ChallengeUser(string actionTitle, IWin32Window? owner = null)
    {
        using var form = new SentenceChallengeForm(actionTitle);
        return (owner != null ? form.ShowDialog(owner) : form.ShowDialog()) == DialogResult.OK;
    }
}

public sealed class VerificationDialogForm : Form
{
    private readonly string _storedHash;
    private readonly string _actionTitle;
    private readonly bool _requireSentence;
    private readonly TextBox _txtPassword;
    private readonly Label _lblError;
    public bool VerificationPassed { get; private set; }

    public VerificationDialogForm(string actionTitle, string storedHash, bool requireSentence = true)
    {
        _actionTitle = actionTitle;
        _storedHash = storedHash;
        _requireSentence = requireSentence;

        Text = $"{BrandConfig.AppName} — {actionTitle} Defense";
        Size = new Size(470, 290);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        TopMost = true;
        BackColor = Color.FromArgb(20, 20, 21);
        ForeColor = Color.FromArgb(237, 237, 237);
        Font = new Font("Segoe UI", 9.5f);

        Controls.Add(new Label
        {
            Text = actionTitle,
            Font = new Font("Segoe UI", 12f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            Location = new Point(24, 16),
            Size = new Size(416, 28)
        });

        Controls.Add(new Label
        {
            Text = $"Authorizing '{actionTitle}' requires your master password" +
                   (requireSentence ? " and the 40-second commitment challenge." : "."),
            Font = new Font("Segoe UI", 9f),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 48),
            Size = new Size(412, 40)
        });

        Controls.Add(new Label
        {
            Text = "Master password",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 96),
            Size = new Size(200, 20)
        });

        _txtPassword = new TextBox
        {
            Font = new Font("Segoe UI", 11f),
            PasswordChar = '*',
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            BorderStyle = BorderStyle.FixedSingle,
            Location = new Point(24, 120),
            Size = new Size(408, 28)
        };
        Controls.Add(_txtPassword);

        _lblError = new Label
        {
            Font = new Font("Segoe UI", 8.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(217, 72, 84),
            Location = new Point(24, 154),
            Size = new Size(408, 24)
        };
        Controls.Add(_lblError);

        var btnProceed = new Button
        {
            Text = requireSentence ? "Start commitment challenge" : "Verify and unlock",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            BackColor = Color.FromArgb(217, 72, 84),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(208, 196),
            Size = new Size(224, 36),
            Cursor = Cursors.Hand
        };
        btnProceed.FlatAppearance.BorderSize = 0;
        btnProceed.Click += (_, _) => OnProceed();
        Controls.Add(btnProceed);

        var btnCancel = new Button
        {
            Text = "Cancel",
            Font = new Font("Segoe UI", 9f),
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(108, 196),
            Size = new Size(92, 36),
            Cursor = Cursors.Hand
        };
        btnCancel.FlatAppearance.BorderSize = 1;
        btnCancel.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        btnCancel.Click += (_, _) => { DialogResult = DialogResult.Cancel; Close(); };
        Controls.Add(btnCancel);

        _txtPassword.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter)
            {
                e.SuppressKeyPress = true;
                OnProceed();
            }
        };
    }

    private void OnProceed()
    {
        if (!string.IsNullOrWhiteSpace(_storedHash))
        {
            string pw = _txtPassword.Text;
            if (string.IsNullOrEmpty(pw))
            {
                _lblError.Text = "Master password is required.";
                return;
            }
            if (!ContentGuardRules.VerifyPassword(pw, _storedHash))
            {
                _lblError.Text = "Incorrect master password.";
                _txtPassword.SelectAll();
                _txtPassword.Focus();
                return;
            }
        }

        if (_requireSentence && !SentenceChallengeForm.ChallengeUser(_actionTitle, this))
        {
            _lblError.Text = "Sentence challenge not completed.";
            return;
        }

        VerificationPassed = true;
        DialogResult = DialogResult.OK;
        Close();
    }

    public static bool VerifyProtectionChange(string actionTitle, AppConfig config, IWin32Window? owner = null, bool requireSentence = true)
    {
        if (config.UnlockMethod is UnlockMethod.EmailOtp or UnlockMethod.TelegramOtp)
        {
            return OtpChallengeForm.VerifyApproval(actionTitle, config.UnlockMethod, config, owner);
        }
        return VerifyProtectionChange(actionTitle, config.PasswordHash, owner, requireSentence);
    }

    public static bool VerifyProtectionChange(string actionTitle, string storedPasswordHash, IWin32Window? owner = null, bool requireSentence = true)
    {
        // Fast path: if no password is set and sentence challenge is required, go straight to sentence challenge
        if (string.IsNullOrWhiteSpace(storedPasswordHash) && requireSentence)
        {
            return SentenceChallengeForm.ChallengeUser(actionTitle, owner);
        }
        using var dlg = new VerificationDialogForm(actionTitle, storedPasswordHash, requireSentence);
        return (owner != null ? dlg.ShowDialog(owner) : dlg.ShowDialog()) == DialogResult.OK && dlg.VerificationPassed;
    }
}

/// <summary>
/// 6-digit OTP verification dialog backed by SaveGaze's Cloudflare Worker OTP relay.
/// Strictly fail-closed when offline, unconfigured, or relay returns an error.
/// </summary>
public sealed class OtpChallengeForm : Form
{
    private readonly string _actionTitle;
    private readonly Func<string, Task<(bool Ok, string Error)>> _sendCodeFunc;
    private readonly TextBox _txtCode;
    private readonly Label _lblStatus;
    private readonly Label _lblMeta;
    private readonly Button _btnVerify;
    private readonly Button _btnResend;
    private readonly System.Windows.Forms.Timer _uiTimer;

    private OtpSession? _session;
    private bool _sending;
    public bool VerificationPassed { get; private set; }

    private OtpChallengeForm(
        string actionTitle,
        string subtitle,
        Func<string, Task<(bool Ok, string Error)>> sendCodeFunc)
    {
        _actionTitle = actionTitle;
        _sendCodeFunc = sendCodeFunc;

        Text = $"{BrandConfig.AppName} — {actionTitle} (OTP)";
        Size = new Size(490, 330);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        TopMost = true;
        BackColor = Color.FromArgb(20, 20, 21);
        ForeColor = Color.FromArgb(237, 237, 237);
        Font = new Font("Segoe UI", 9.5f);

        Controls.Add(new Label
        {
            Text = $"Verify code: {actionTitle}",
            Font = new Font("Segoe UI", 12f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            Location = new Point(24, 16),
            Size = new Size(432, 26)
        });

        Controls.Add(new Label
        {
            Text = subtitle,
            Font = new Font("Segoe UI", 9f),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 46),
            Size = new Size(430, 42)
        });

        Controls.Add(new Label
        {
            Text = "6-digit verification code",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = Color.FromArgb(161, 161, 166),
            Location = new Point(24, 96),
            Size = new Size(260, 20)
        });

        _txtCode = new TextBox
        {
            Font = new Font("Segoe UI", 15f, FontStyle.Bold),
            MaxLength = OtpRules.OtpLength,
            TextAlign = HorizontalAlignment.Center,
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            BorderStyle = BorderStyle.FixedSingle,
            Location = new Point(24, 120),
            Size = new Size(220, 36),
            Enabled = false
        };
        Controls.Add(_txtCode);

        _btnResend = new Button
        {
            Text = "Sending...",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(260, 120),
            Size = new Size(192, 36),
            Enabled = false,
            Cursor = Cursors.Hand
        };
        _btnResend.FlatAppearance.BorderSize = 1;
        _btnResend.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        _btnResend.Click += async (_, _) => await SendNewCodeAsync();
        Controls.Add(_btnResend);

        _lblMeta = new Label
        {
            Text = "Contacting SaveGaze OTP relay...",
            Font = new Font("Segoe UI", 8.5f),
            ForeColor = Color.FromArgb(133, 133, 139),
            Location = new Point(24, 164),
            Size = new Size(430, 22)
        };
        Controls.Add(_lblMeta);

        _lblStatus = new Label
        {
            Text = "",
            Font = new Font("Segoe UI", 8.8f, FontStyle.Bold),
            ForeColor = Color.FromArgb(217, 72, 84),
            Location = new Point(24, 188),
            Size = new Size(430, 42)
        };
        Controls.Add(_lblStatus);

        var btnCancel = new Button
        {
            Text = "Cancel",
            Font = new Font("Segoe UI", 9.5f),
            BackColor = Color.FromArgb(35, 35, 37),
            ForeColor = Color.FromArgb(237, 237, 237),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(216, 240),
            Size = new Size(96, 36),
            Cursor = Cursors.Hand
        };
        btnCancel.FlatAppearance.BorderSize = 1;
        btnCancel.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
        btnCancel.Click += (_, _) => { DialogResult = DialogResult.Cancel; Close(); };
        Controls.Add(btnCancel);

        _btnVerify = new Button
        {
            Text = "Verify code",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            BackColor = Color.FromArgb(237, 237, 237),
            ForeColor = Color.FromArgb(20, 20, 21),
            FlatStyle = FlatStyle.Flat,
            Location = new Point(320, 240),
            Size = new Size(132, 36),
            Enabled = false,
            Cursor = Cursors.Hand
        };
        _btnVerify.FlatAppearance.BorderSize = 0;
        _btnVerify.Click += (_, _) => OnVerifyClick();
        Controls.Add(_btnVerify);

        _txtCode.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter && _btnVerify.Enabled)
            {
                e.SuppressKeyPress = true;
                OnVerifyClick();
            }
        };

        _uiTimer = new System.Windows.Forms.Timer { Interval = 1000 };
        _uiTimer.Tick += (_, _) => RefreshCountdownUi();
        _uiTimer.Start();

        Shown += async (_, _) => await SendNewCodeAsync();
    }

    private async Task SendNewCodeAsync()
    {
        if (_sending) return;
        if (_session != null && !OtpRules.CanResend(_session)) return;

        _sending = true;
        _btnResend.Enabled = false;
        _btnResend.Text = "Sending...";
        _lblStatus.ForeColor = Color.FromArgb(212, 160, 83);
        _lblStatus.Text = "Sending 6-digit verification code...";

        string code = OtpRules.GenerateOtpCode();
        var (ok, err) = await _sendCodeFunc(code);
        _sending = false;
        if (IsDisposed) return;

        if (ok)
        {
            _session = OtpRules.CreateSession(code);
            _txtCode.Enabled = true;
            _txtCode.Clear();
            _txtCode.Focus();
            _btnVerify.Enabled = true;
            _lblStatus.ForeColor = Color.FromArgb(63, 185, 132);
            _lblStatus.Text = "Code sent. Check your inbox or Telegram and enter the 6-digit code.";
        }
        else
        {
            // Fail-closed: never allow bypass when relay/network is unreachable
            _session = null;
            _txtCode.Enabled = false;
            _btnVerify.Enabled = false;
            _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
            _lblStatus.Text = $"{err} (Fail-closed: verified code required.)";
            _btnResend.Text = "Retry send";
            _btnResend.Enabled = true;
        }
        RefreshCountdownUi();
    }

    private void RefreshCountdownUi()
    {
        if (_sending) return;
        if (_session == null)
        {
            _lblMeta.Text = "No active code. Click 'Retry Send' when online.";
            return;
        }

        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        long remMs = _session.ExpiresAtMs - now;
        if (remMs <= 0)
        {
            _lblMeta.Text = "Code expired. Request a new code.";
            _btnVerify.Enabled = false;
        }
        else
        {
            int sec = (int)(remMs / 1000);
            int leftAttempts = Math.Max(0, OtpRules.MaxAttempts - _session.Attempts);
            _lblMeta.Text = $"Expires in {sec / 60:D2}:{sec % 60:D2}  |  Attempts remaining: {leftAttempts}";
        }

        int cooldown = OtpRules.ResendCooldownRemainingSec(_session, now);
        if (cooldown > 0)
        {
            _btnResend.Enabled = false;
            _btnResend.Text = $"Resend ({cooldown}s)";
        }
        else
        {
            _btnResend.Enabled = true;
            _btnResend.Text = "Resend Code";
        }
    }

    private void OnVerifyClick()
    {
        var (res, updated) = OtpRules.Verify(_txtCode.Text, _session);
        _session = updated;

        switch (res)
        {
            case OtpVerifyResult.Valid:
                VerificationPassed = true;
                DialogResult = DialogResult.OK;
                Close();
                break;

            case OtpVerifyResult.Invalid:
                int left = Math.Max(0, OtpRules.MaxAttempts - (_session?.Attempts ?? 0));
                _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
                _lblStatus.Text = $"Invalid 6-digit code. {left} attempt(s) left.";
                _txtCode.SelectAll();
                _txtCode.Focus();
                RefreshCountdownUi();
                break;

            case OtpVerifyResult.Expired:
                _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
                _lblStatus.Text = "Code expired (5-minute limit). Request a new code.";
                _btnVerify.Enabled = false;
                RefreshCountdownUi();
                break;

            case OtpVerifyResult.TooManyAttempts:
                _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
                _lblStatus.Text = "Too many failed attempts (max 5). Wait for resend cooldown to request a new code.";
                _btnVerify.Enabled = false;
                RefreshCountdownUi();
                break;

            default:
                _lblStatus.ForeColor = Color.FromArgb(217, 72, 84);
                _lblStatus.Text = "No verification code has been delivered yet.";
                break;
        }
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        _uiTimer.Stop();
        _uiTimer.Dispose();
        base.OnFormClosing(e);
    }

    public static bool VerifyApproval(string actionTitle, UnlockMethod method, AppConfig cfg, IWin32Window? owner = null)
    {
        if (method == UnlockMethod.EmailOtp)
        {
            var emailCfg = cfg.GetEmailOtpConfig();
            if (!emailCfg.IsValid)
            {
                MessageBox.Show(owner,
                    "Email OTP unlock is active, but no verified email is configured. Action blocked (fail-closed).",
                    BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return false;
            }
            using var form = new OtpChallengeForm(
                actionTitle,
                $"Sending a 6-digit approval code to {emailCfg.MaskedRecipient()} via SaveGaze OTP relay.",
                code => OtpDeliveryClient.SendEmailOtpAsync(emailCfg.RecipientEmail, code, actionTitle, isSetup: false));
            return (owner != null ? form.ShowDialog(owner) : form.ShowDialog()) == DialogResult.OK && form.VerificationPassed;
        }

        if (method == UnlockMethod.TelegramOtp)
        {
            var tgCfg = OtpDeliveryClient.GetTelegramConfig(cfg);
            if (!tgCfg.IsValid)
            {
                MessageBox.Show(owner,
                    "Telegram OTP unlock is active, but @SaveGaze_Bot is not paired. Action blocked (fail-closed).",
                    BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return false;
            }
            using var form = new OtpChallengeForm(
                actionTitle,
                $"Sending a 6-digit approval code to Telegram ({tgCfg.DisplayLabel()}) via @SaveGaze_Bot.",
                code => OtpDeliveryClient.SendTelegramOtpAsync(tgCfg, code, actionTitle, isSetup: false));
            return (owner != null ? form.ShowDialog(owner) : form.ShowDialog()) == DialogResult.OK && form.VerificationPassed;
        }

        return false;
    }

    public static bool VerifyEmailAddress(string targetEmail, string actionTitle, bool isSetup, IWin32Window? owner = null)
    {
        string clean = (targetEmail ?? "").Trim();
        if (!OtpRules.IsValidEmail(clean)) return false;

        using var form = new OtpChallengeForm(
            actionTitle,
            $"Enter the 6-digit verification code sent to {OtpRules.MaskEmail(clean)}.",
            code => OtpDeliveryClient.SendEmailOtpAsync(clean, code, actionTitle, isSetup: isSetup));
        return (owner != null ? form.ShowDialog(owner) : form.ShowDialog()) == DialogResult.OK && form.VerificationPassed;
    }
}

public sealed class LockoutOverlayForm : Form
{
    private long _untilMs;
    private readonly AppConfig _config;
    private readonly Action _onUnlockedEarly;
    private readonly Action _onExpired;
    private readonly System.Windows.Forms.Timer _timer;
    private readonly Label _lblTimer;
    private bool _allowClose;

    public LockoutOverlayForm(long untilMs, AppConfig config, Action onUnlockedEarly, Action onExpired)
    {
        _untilMs = untilMs;
        _config = config;
        _onUnlockedEarly = onUnlockedEarly;
        _onExpired = onExpired;

        var vs = SystemInformation.VirtualScreen;
        FormBorderStyle = FormBorderStyle.None;
        StartPosition = FormStartPosition.Manual;
        Bounds = vs;
        TopMost = true;
        BackColor = Color.FromArgb(15, 15, 16);
        ForeColor = Color.FromArgb(237, 237, 237);
        ShowInTaskbar = false;

        var panel = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            RowCount = 5,
            ColumnCount = 1,
            BackColor = Color.FromArgb(15, 15, 16)
        };
        panel.RowStyles.Add(new RowStyle(SizeType.Percent, 25));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.Percent, 35));

        panel.Controls.Add(new Label
        {
            Text = "Cooldown lockout active",
            Font = new Font("Segoe UI", 24f, FontStyle.Bold),
            ForeColor = Color.FromArgb(237, 237, 237),
            AutoSize = true,
            Anchor = AnchorStyles.None
        }, 0, 1);

        panel.Controls.Add(new Label
        {
            Text = $"Multiple blocked attempts detected within 10 minutes.\n{BrandConfig.AppName} started a 5-minute cooldown.",
            Font = new Font("Segoe UI", 12f),
            ForeColor = Color.FromArgb(161, 161, 166),
            TextAlign = ContentAlignment.MiddleCenter,
            AutoSize = true,
            Padding = new Padding(0, 12, 0, 16),
            Anchor = AnchorStyles.None
        }, 0, 2);

        _lblTimer = new Label
        {
            Text = "05:00",
            Font = new Font("Segoe UI", 48f, FontStyle.Bold),
            ForeColor = Color.FromArgb(217, 72, 84),
            AutoSize = true,
            Anchor = AnchorStyles.None
        };
        panel.Controls.Add(_lblTimer, 0, 3);

        if (!string.IsNullOrWhiteSpace(_config.PasswordHash) || _config.UnlockMethod != UnlockMethod.PasswordAndSentence)
        {
            string unlockLabel = _config.UnlockMethod switch
            {
                UnlockMethod.EmailOtp => "Unlock early with Email OTP",
                UnlockMethod.TelegramOtp => "Unlock early with Telegram OTP",
                _ => "Unlock early with master password"
            };
            var btnUnlock = new Button
            {
                Text = unlockLabel,
                Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                BackColor = Color.FromArgb(35, 35, 37),
                ForeColor = Color.FromArgb(237, 237, 237),
                FlatStyle = FlatStyle.Flat,
                Size = new Size(272, 40),
                Anchor = AnchorStyles.Top,
                Cursor = Cursors.Hand
            };
            btnUnlock.FlatAppearance.BorderSize = 1;
            btnUnlock.FlatAppearance.BorderColor = Color.FromArgb(45, 45, 49);
            btnUnlock.Click += (_, _) =>
            {
                if (VerificationDialogForm.VerifyProtectionChange("Unlock Auto-Lockout", _config, this, requireSentence: true))
                {
                    _allowClose = true;
                    _onUnlockedEarly();
                    Close();
                }
            };
            panel.Controls.Add(btnUnlock, 0, 4);
        }

        Controls.Add(panel);

        _timer = new System.Windows.Forms.Timer { Interval = 500 };
        _timer.Tick += (_, _) => UpdateCountdown();
        _timer.Start();
        UpdateCountdown();

        FormClosing += (_, e) =>
        {
            if (!_allowClose && DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() < _untilMs)
            {
                e.Cancel = true;
            }
            else
            {
                _timer.Stop();
                _timer.Dispose();
            }
        };
    }

    public void UpdateUntil(long untilMs) => _untilMs = untilMs;
    public void AllowClose() => _allowClose = true;

    private void UpdateCountdown()
    {
        long remMs = _untilMs - DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (remMs <= 0)
        {
            _allowClose = true;
            _timer.Stop();
            _onExpired();
            Close();
            return;
        }
        int totalSec = (int)(remMs / 1000);
        _lblTimer.Text = $"{totalSec / 60:D2}:{totalSec % 60:D2}";
    }
}
