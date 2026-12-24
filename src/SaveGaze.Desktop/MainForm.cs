using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

/// <summary>
/// Mobile-style pill toggle switch (anti-aliased track + sliding thumb, keyboard & mouse accessible).
/// </summary>
public sealed class ToggleSwitch : Control
{
    private bool _checked;
    public Color OnColor { get; set; } = Color.FromArgb(63, 185, 132);
    public Color OffColor { get; set; } = Color.FromArgb(56, 56, 61);

    public bool Checked
    {
        get => _checked;
        set
        {
            if (_checked == value) return;
            _checked = value;
            Invalidate();
            CheckedChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    public event EventHandler? CheckedChanged;

    public ToggleSwitch()
    {
        SetStyle(
            ControlStyles.AllPaintingInWmPaint |
            ControlStyles.OptimizedDoubleBuffer |
            ControlStyles.ResizeRedraw |
            ControlStyles.UserPaint |
            ControlStyles.SupportsTransparentBackColor |
            ControlStyles.Selectable,
            true);
        Size = new Size(48, 26);
        BackColor = Color.Transparent;
        Cursor = Cursors.Hand;
        TabStop = true;
    }

    public void Toggle() => Checked = !_checked;

    protected override void OnClick(EventArgs e)
    {
        base.OnClick(e);
        Focus();
        Toggle();
    }

    protected override void OnKeyDown(KeyEventArgs e)
    {
        base.OnKeyDown(e);
        if (e.KeyCode is Keys.Space or Keys.Enter)
        {
            e.Handled = true;
            Toggle();
        }
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        base.OnPaint(e);
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;

        int w = Width - 2;
        int h = Height - 2;
        if (w < 12 || h < 10) return;

        var trackColor = _checked ? OnColor : OffColor;
        using (var path = CreatePillPath(1, 1, w, h))
        using (var brush = new SolidBrush(trackColor))
        {
            g.FillPath(brush, path);
        }

        int d = h - 6;
        int thumbX = _checked ? (1 + w - d - 3) : 4;
        using var thumbBrush = new SolidBrush(Color.White);
        g.FillEllipse(thumbBrush, thumbX, 4, d, d);
    }

    private static GraphicsPath CreatePillPath(int x, int y, int w, int h)
    {
        var path = new GraphicsPath();
        int r = h;
        path.AddArc(x, y, r, r, 90, 180);
        path.AddArc(x + w - r, y, r, r, 270, 180);
        path.CloseFigure();
        return path;
    }
}

public sealed class MainForm : Form
{
    private AppConfig _config;
    private readonly OverlayManager _overlay;
    private readonly ContextExitController _exitController;
    private readonly SevereNudityService _severeNudityService;
    private readonly WindowGuardService _guardService;

    private NudeNetOnnxDetector? _nudeDetector;
    private GenderPersonOnnxDetector? _genderDetector;
    private IntimateSceneOnnxDetector? _sceneDetector;
    private MobileClipIntimateOnnxDetector? _clipDetector;
    private AudioIntimateOnnxDetector? _audioDetector;
    private WasapiAudioMonitor? _audioMonitor;
    private ScreenScannerService? _scanner;

    private readonly NotifyIcon _trayIcon;
    private readonly ToolStripMenuItem _trayStatusItem;
    private readonly ToolStripMenuItem _trayToggleItem;
    private readonly System.Windows.Forms.Timer _uiRefreshTimer;
    private bool _allowExit;
    private bool _isBindingUi;

    // Header & Home controls
    private Label _lblHeaderStatus = null!;
    private Panel _statusDot = null!;
    private ToggleSwitch _tglHeaderMaster = null!;
    private Label _lblHeaderMaster = null!;
    private Label _lblHomeHero = null!;
    private ToggleSwitch _tglHomeMaster = null!;
    private Button _btnQuickFemale = null!;
    private Button _btnQuickMale = null!;
    private Button _btnQuickBoth = null!;
    private Button _btnQuickNone = null!;
    private Label _lblHealthAi = null!;
    private Label _lblHealthOverlay = null!;
    private Label _lblHealthAudio = null!;
    private Label _lblHealthSkip = null!;
    private Label _lblHealthScan = null!;
    private Label _lblHealthBlocks = null!;
    private TextBox _txtQuickSite = null!;
    private TextBox _txtQuickKw = null!;
    private Label _lblQuickFeedback = null!;

    // AI & Blur controls
    private RadioButton _rbGenderFemale = null!;
    private RadioButton _rbGenderMale = null!;
    private RadioButton _rbGenderBoth = null!;
    private RadioButton _rbGenderNone = null!;
    private ToggleSwitch _tglBlurFaces = null!;
    private TrackBar _trkSensitivity = null!;
    private Label _lblSensitivityVal = null!;
    private RadioButton _rbStyleBlack = null!;
    private RadioButton _rbStyleFrosted = null!;
    private RadioButton _rbStyleLight = null!;
    private TrackBar _trkOpacity = null!;
    private Label _lblOpacityVal = null!;
    private Label _lblOpacityHint = null!;
    private Button _btnOpacity100 = null!;
    private Button _btnOpacity75 = null!;
    private Button _btnOpacity50 = null!;
    private Button _btnOpacity25 = null!;
    private TrackBar _trkBlurRadius = null!;
    private Label _lblBlurRadiusVal = null!;
    private Label _lblBlurRadiusHint = null!;
    private TrackBar _trkInterval = null!;
    private Label _lblIntervalVal = null!;

    // Intimate Guard controls
    private ToggleSwitch _tglIntimateGuard = null!;
    private ToggleSwitch _tglIntimateAudio = null!;
    private ToggleSwitch _tglAutoMovieAudio = null!;
    private ToggleSwitch _tglCommunitySkip = null!;
    private Label _lblSkipLiveInfo = null!;
    private Label _lblCustomSkipTitle = null!;
    private FlowLayoutPanel _flpCustomSkips = null!;
    private RadioButton _rbActionSmart = null!;
    private RadioButton _rbActionBack = null!;
    private RadioButton _rbDrmWarn = null!;
    private RadioButton _rbDrmBlock = null!;
    private RadioButton _rbDrmOff = null!;

    // Guard & Blocklist controls
    private ToggleSwitch _tglWebsiteBlocker = null!;
    private ToggleSwitch _tglKeywordBlocker = null!;
    private ToggleSwitch _tglAppBlocker = null!;
    private ToggleSwitch _tglBlockIncognito = null!;
    private ToggleSwitch _tglCrossBlock = null!;
    private ToggleSwitch _tglSocialBlock = null!;
    private ToggleSwitch _tglTamperGuard = null!;
    private Label _lblTamperGuardSub = null!;
    private ToggleSwitch _tglHostsBlock = null!;
    private ToggleSwitch _tglSevereNudity = null!;
    private Label _lblKwHeader = null!;
    private Label _lblSiteHeader = null!;
    private Label _lblAppHeader = null!;
    private Label _lblSevereHeader = null!;
    private FlowLayoutPanel _flpKeywords = null!;
    private FlowLayoutPanel _flpSites = null!;
    private FlowLayoutPanel _flpApps = null!;
    private FlowLayoutPanel _flpSevereTitles = null!;

    // Security & Updates controls
    private ToggleSwitch _tglSecurityTamper = null!;
    private Label _lblSecurityTamperSub = null!;
    private RadioButton _rbUnlockPw = null!;
    private RadioButton _rbUnlockEmail = null!;
    private RadioButton _rbUnlockTelegram = null!;
    private TextBox _txtOtpEmail = null!;
    private Button _btnVerifyEmail = null!;
    private Button _btnRemoveEmail = null!;
    private Label _lblEmailStatus = null!;
    private Button _btnConnectTelegram = null!;
    private Button _btnCancelPair = null!;
    private Button _btnDisconnectTelegram = null!;
    private Label _lblTelegramStatus = null!;
    private System.Windows.Forms.Timer? _pairPollTimer;
    private string _activePairCode = "";
    private long _pairDeadlineMs;
    private bool _pairPollInFlight;
    private TextBox _txtCurPw = null!;
    private TextBox _txtNewPw = null!;
    private Button _btnClearPw = null!;
    private Label _lblPwFeedback = null!;
    private TextBox _txtExtId = null!;
    private ToggleSwitch _tglAutoUpdates = null!;
    private Label _lblUpdateStatus = null!;
    private Button _btnCheckUpdates = null!;
    private Button _btnUninstall = null!;

    private static readonly Color BgHeader = Color.FromArgb(15, 15, 16);        // #0f0f10
    private static readonly Color BgCanvas = Color.FromArgb(20, 20, 21);        // #141415
    private static readonly Color BgCard = Color.FromArgb(25, 25, 27);          // #19191b
    private static readonly Color BgRaised = Color.FromArgb(35, 35, 37);        // #232325
    private static readonly Color BorderHairline = Color.FromArgb(45, 45, 49);  // #2d2d31
    private static readonly Color TextPrimary = Color.FromArgb(237, 237, 237);  // #ededed
    private static readonly Color TextSecondary = Color.FromArgb(161, 161, 166);// #a1a1a6
    private static readonly Color TextMuted = Color.FromArgb(133, 133, 139);    // #85858b
    private static readonly Color AccentEmerald = Color.FromArgb(63, 185, 132); // #3fb984
    private static readonly Color AccentCrimson = Color.FromArgb(217, 72, 84);  // #d94854
    private static readonly Color AccentAmber = Color.FromArgb(212, 160, 83);   // #d4a053

    public MainForm(bool startMinimized, bool tamperRestarted = false)
    {
        _config = AppConfig.Load();
        ProcessGuard.Apply(_config.TamperGuardEnabled);
        _overlay = new OverlayManager(this);
        _overlay.SetStyleAndOpacity(_config.BlurStyle, _config.BlurOpacity, _config.BlurRadius);

        _exitController = new ContextExitController(() => _config, _overlay);
        _severeNudityService = new SevereNudityService(OnSevereTitleAutoDiscovered);
        _severeNudityService.SeedPersistedEntries(_config.SevereNudityTitles);
        _guardService = new WindowGuardService(
            this,
            () => _config,
            cfg => _config = cfg,
            _overlay,
            _exitController,
            _severeNudityService);

        InitializeUi();
        BindConfigToUi();

        _trayStatusItem = new ToolStripMenuItem("Status: Initializing AI...") { Enabled = false };
        _trayToggleItem = new ToolStripMenuItem("Pause Protection", null, (_, _) => ToggleMasterProtection());
        _trayIcon = BuildTrayIcon();

        _guardService.Start();

        _uiRefreshTimer = new System.Windows.Forms.Timer { Interval = 1500 };
        _uiRefreshTimer.Tick += (_, _) => RefreshHealthLabels();
        _uiRefreshTimer.Start();

        Load += async (_, _) =>
        {
            if (startMinimized)
            {
                Hide();
                ShowInTaskbar = false;
            }
            if (tamperRestarted && _config.TamperGuardEnabled)
            {
                _overlay.ShowBlockBanner(
                    "Uninstall Protection Active",
                    $"{BrandConfig.DesktopDisplayName} was forcibly ended and automatically restored.");
            }
            await InitializeAiEnginesAsync();
            if (_config.AutoCheckUpdates)
            {
                await CheckUpdatesAsync(manual: false);
            }
        };

        FormClosing += OnMainFormClosing;
    }

    public void ExitForUpdate()
    {
        if (InvokeRequired) { BeginInvoke(ExitForUpdate); return; }
        ProcessGuard.PrepareForGracefulExit();
        _allowExit = true;
        _uiRefreshTimer.Stop();
        try { _trayIcon.Visible = false; } catch { }
        // Exit immediately so modal UpdateDialogForm never triggers WinForms Application.Exit() OpenForms mutation crash
        Environment.Exit(0);
    }

    private bool RunGatedIfProtected(string actionTitle, bool isDisablingUninstallProtection = false)
    {
        if (!ContentGuardRules.RequiresProtectionChallenge(_config.TamperGuardEnabled, isDisablingUninstallProtection))
        {
            return true;
        }
        return VerificationDialogForm.VerifyProtectionChange(actionTitle, _config, this);
    }

    private void OnSevereTitleAutoDiscovered(SevereTitleEntry entry)
    {
        if (IsDisposed) return;
        try
        {
            BeginInvoke(() =>
            {
                if (_config.AddSevereNudityTitle(entry))
                {
                    _config.Save();
                    RefreshListCards();
                    RefreshHealthLabels();
                }
            });
        }
        catch { }
    }

    private NotifyIcon BuildTrayIcon()
    {
        var menu = new ContextMenuStrip();
        menu.Items.Add($"Open {BrandConfig.DesktopDisplayName}", null, (_, _) => RestoreWindow());
        menu.Items.Add("-");
        menu.Items.Add(_trayStatusItem);
        menu.Items.Add(_trayToggleItem);
        menu.Items.Add("Trigger 5-Min Cooldown Lockout", null, (_, _) => TriggerManualLockout());
        menu.Items.Add("Check for Updates...", null, async (_, _) => { RestoreWindow(); await CheckUpdatesAsync(manual: true); });
        menu.Items.Add("-");
        menu.Items.Add($"Uninstall {BrandConfig.AppName}...", null, (_, _) => PromptUninstall());

        Icon? ico = null;
        string icoPath = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze.ico");
        if (File.Exists(icoPath))
        {
            try { ico = new Icon(icoPath); } catch { }
        }

        var ni = new NotifyIcon
        {
            Text = $"{BrandConfig.DesktopDisplayName} — Protecting",
            Icon = ico ?? SystemIcons.Shield,
            ContextMenuStrip = menu,
            Visible = true
        };
        ni.DoubleClick += (_, _) => RestoreWindow();
        return ni;
    }

    private void RestoreWindow()
    {
        ShowInTaskbar = true;
        Show();
        WindowState = FormWindowState.Normal;
        BringToFront();
        Activate();
    }

    private void InitializeUi()
    {
        Text = $"{BrandConfig.DesktopDisplayName} ({BrandConfig.ArabicTag}) — v{BrandConfig.AppVersion}";
        Size = new Size(980, 704);
        MinimumSize = new Size(880, 624);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = BgCanvas;
        ForeColor = TextPrimary;
        Font = new Font("Segoe UI", 9.5f);

        string icoPath = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze.ico");
        if (File.Exists(icoPath))
        {
            try { Icon = new Icon(icoPath); } catch { }
        }

        // Top Header (deepest graphite #0f0f10 with 1px bottom hairline)
        var header = new Panel { Dock = DockStyle.Top, Size = new Size(980, 72), BackColor = BgHeader };
        header.Paint += (_, pe) =>
        {
            using var pen = new Pen(BorderHairline, 1f);
            pe.Graphics.DrawLine(pen, 0, header.Height - 1, header.Width, header.Height - 1);
        };
        string pngPath = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze-128.png");
        if (File.Exists(pngPath))
        {
            try
            {
                using var ms = new MemoryStream(File.ReadAllBytes(pngPath));
                using var tmpImg = Image.FromStream(ms);
                var logoBmp = new Bitmap(tmpImg);
                header.Controls.Add(new PictureBox
                {
                    Image = logoBmp,
                    SizeMode = PictureBoxSizeMode.Zoom,
                    Location = new Point(16, 14),
                    Size = new Size(44, 44)
                });
            }
            catch { }
        }

        header.Controls.Add(new Label
        {
            Text = $"{BrandConfig.DesktopDisplayName}  ({BrandConfig.ArabicTag})",
            Font = new Font("Segoe UI", 13.5f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Location = new Point(72, 12),
            AutoSize = true
        });
        _lblHeaderStatus = new Label
        {
            Text = BrandConfig.Subtitle,
            Font = new Font("Segoe UI", 8.5f),
            ForeColor = TextMuted,
            Location = new Point(72, 38),
            AutoSize = true
        };
        header.Controls.Add(_lblHeaderStatus);

        // Signature detail: 8px live status dot (emerald when active, muted graphite when paused)
        _statusDot = new Panel
        {
            Size = new Size(12, 12),
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(header.Width - 296, 30),
            BackColor = BgHeader
        };
        _statusDot.Paint += (_, pe) =>
        {
            pe.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            using var brush = new SolidBrush(_config.ProtectionEnabled ? AccentEmerald : TextMuted);
            pe.Graphics.FillEllipse(brush, 2, 2, 8, 8);
        };
        header.Controls.Add(_statusDot);

        _lblHeaderMaster = new Label
        {
            Text = "Shield on",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(header.Width - 282, 25),
            Size = new Size(76, 22),
            TextAlign = ContentAlignment.MiddleLeft
        };
        header.Controls.Add(_lblHeaderMaster);

        _tglHeaderMaster = new ToggleSwitch
        {
            OnColor = AccentEmerald,
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(header.Width - 200, 23)
        };
        _tglHeaderMaster.CheckedChanged += (_, _) =>
        {
            if (_isBindingUi) return;
            SetMasterProtectionFromToggle(_tglHeaderMaster.Checked);
        };
        header.Controls.Add(_tglHeaderMaster);

        var btnLock = MakeButton("5-min lockout", AccentCrimson, new Size(124, 32));
        btnLock.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        btnLock.Location = new Point(header.Width - 140, 20);
        btnLock.Click += (_, _) => TriggerManualLockout();
        header.Controls.Add(btnLock);

        // Borderless Graphite tab strip (eliminates white WinForms TabControl chrome & 3D borders)
        var tabBar = new Panel { Dock = DockStyle.Top, Size = new Size(980, 38), BackColor = BgHeader };
        tabBar.Paint += (_, pe) =>
        {
            using var pen = new Pen(BorderHairline, 1f);
            pe.Graphics.DrawLine(pen, 0, tabBar.Height - 1, tabBar.Width, tabBar.Height - 1);
        };

        var pageHost = new Panel { Dock = DockStyle.Fill, BackColor = BgCanvas };

        var tabSpecs = new (string Label, Action<Panel> Builder)[]
        {
            ("Home & Health", BuildHomeTab),
            ("Screen Shield", BuildAiTab),
            ("Intimate & Audio", BuildIntimateTab),
            ("Guard & Lists", BuildGuardTab),
            ("Security & Updates", BuildSecurityTab)
        };

        var tabButtons = new Button[tabSpecs.Length];
        var tabPages = new Panel[tabSpecs.Length];
        int selectedTab = 0;

        void SelectTab(int idx)
        {
            selectedTab = idx;
            for (int i = 0; i < tabSpecs.Length; i++)
            {
                bool active = i == idx;
                tabPages[i].Visible = active;
                if (active) tabPages[i].BringToFront();
                tabButtons[i].BackColor = active ? BgCanvas : BgHeader;
                tabButtons[i].ForeColor = active ? TextPrimary : TextMuted;
                tabButtons[i].Font = new Font("Segoe UI", 9.2f, active ? FontStyle.Bold : FontStyle.Regular);
                tabButtons[i].Invalidate();
            }
        }

        for (int i = 0; i < tabSpecs.Length; i++)
        {
            int idx = i;
            var page = new Panel { Dock = DockStyle.Fill, AutoScroll = true, BackColor = BgCanvas, Visible = false };
            tabSpecs[i].Builder(page);
            tabPages[i] = page;
            pageHost.Controls.Add(page);

            var btn = new Button
            {
                Text = tabSpecs[i].Label,
                UseMnemonic = false,
                FlatStyle = FlatStyle.Flat,
                Location = new Point(i * 168, 0),
                Size = new Size(168, 37),
                BackColor = BgHeader,
                ForeColor = TextMuted,
                Font = new Font("Segoe UI", 9.2f, FontStyle.Regular),
                Cursor = Cursors.Hand,
                TabStop = true
            };
            btn.FlatAppearance.BorderSize = 0;
            btn.FlatAppearance.MouseOverBackColor = BgCard;
            btn.FlatAppearance.MouseDownBackColor = BgRaised;
            btn.Paint += (_, pe) =>
            {
                if (selectedTab == idx)
                {
                    using var indicator = new SolidBrush(AccentEmerald);
                    pe.Graphics.FillRectangle(indicator, 16, btn.Height - 2, btn.Width - 32, 2);
                }
            };
            btn.Click += (_, _) => SelectTab(idx);
            tabButtons[i] = btn;
            tabBar.Controls.Add(btn);
        }

        // WinForms docks highest index first: header (topmost) -> tabBar (below header) -> pageHost (fills remainder)
        Controls.Add(pageHost);
        Controls.Add(tabBar);
        Controls.Add(header);
        SelectTab(0);
    }

    private void BuildHomeTab(Panel page)
    {
        var tlp = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(16), RowCount = 3, ColumnCount = 1 };
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 128));
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 172));
        tlp.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

        // 1. Hero status + Master Switch & Gender Quick Chips
        var hero = MakeDockedCard(new Padding(12), new Padding(0, 0, 0, 12));
        _lblHomeHero = new Label
        {
            Text = "Initializing on-device ONNX engines...",
            Font = new Font("Segoe UI", 12f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Location = new Point(16, 12),
            AutoSize = true
        };
        hero.Controls.Add(_lblHomeHero);
        hero.Controls.Add(new Label
        {
            Text = "Local screen shield and content guard for Chrome, Brave, Edge, Firefox, VLC, Stremio, Nuvio, and Telegram.",
            Font = new Font("Segoe UI", 8.8f),
            ForeColor = TextSecondary,
            Location = new Point(16, 38),
            Size = new Size(760, 22)
        });

        _tglHomeMaster = new ToggleSwitch
        {
            OnColor = AccentEmerald,
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(hero.Width - 68, 16)
        };
        _tglHomeMaster.CheckedChanged += (_, _) =>
        {
            if (_isBindingUi) return;
            SetMasterProtectionFromToggle(_tglHomeMaster.Checked);
        };
        hero.Controls.Add(_tglHomeMaster);

        hero.Controls.Add(new Label
        {
            Text = "Blur target:",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = TextSecondary,
            Location = new Point(16, 76),
            Size = new Size(92, 24)
        });

        _btnQuickFemale = MakeSecondaryButton("Female only", new Size(120, 30));
        _btnQuickFemale.Location = new Point(116, 72);
        _btnQuickFemale.Click += (_, _) => SetQuickGender(GenderFilter.FemaleOnly);
        hero.Controls.Add(_btnQuickFemale);

        _btnQuickMale = MakeSecondaryButton("Male only", new Size(120, 30));
        _btnQuickMale.Location = new Point(244, 72);
        _btnQuickMale.Click += (_, _) => SetQuickGender(GenderFilter.MaleOnly);
        hero.Controls.Add(_btnQuickMale);

        _btnQuickBoth = MakeSecondaryButton("Both genders", new Size(126, 30));
        _btnQuickBoth.Location = new Point(372, 72);
        _btnQuickBoth.Click += (_, _) => SetQuickGender(GenderFilter.Both);
        hero.Controls.Add(_btnQuickBoth);

        _btnQuickNone = MakeSecondaryButton("Off (no blur)", new Size(120, 30));
        _btnQuickNone.Location = new Point(506, 72);
        _btnQuickNone.Click += (_, _) => SetQuickGender(GenderFilter.None);
        hero.Controls.Add(_btnQuickNone);

        tlp.Controls.Add(hero, 0, 0);

        // 2. Quick Block card
        var quick = MakeDockedCard(new Padding(12), new Padding(0, 0, 0, 12));
        quick.Controls.Add(new Label
        {
            Text = "Quick block website or keyword",
            Font = new Font("Segoe UI", 10f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Location = new Point(16, 10),
            AutoSize = true
        });

        quick.Controls.Add(new Label { Text = "Website", Font = new Font("Segoe UI", 9f, FontStyle.Bold), ForeColor = TextSecondary, Location = new Point(16, 40), Size = new Size(100, 22) });
        _txtQuickSite = MakeTextBox(124, 37, 352);
        var btnAddSite = MakePrimaryButton("Add website", new Size(132, 28));
        btnAddSite.Location = new Point(484, 36);
        btnAddSite.Click += (_, _) => QuickAddWebsite();
        _txtQuickSite.KeyDown += (_, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; QuickAddWebsite(); } };
        quick.Controls.Add(_txtQuickSite);
        quick.Controls.Add(btnAddSite);

        quick.Controls.Add(new Label { Text = "Keyword", Font = new Font("Segoe UI", 9f, FontStyle.Bold), ForeColor = TextSecondary, Location = new Point(16, 76), Size = new Size(100, 22) });
        _txtQuickKw = MakeTextBox(124, 73, 352);
        var btnAddKw = MakePrimaryButton("Add keyword", new Size(132, 28));
        btnAddKw.Location = new Point(484, 72);
        btnAddKw.Click += (_, _) => QuickAddKeyword();
        _txtQuickKw.KeyDown += (_, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; QuickAddKeyword(); } };
        quick.Controls.Add(_txtQuickKw);
        quick.Controls.Add(btnAddKw);

        _lblQuickFeedback = new Label
        {
            Location = new Point(16, 112),
            Size = new Size(780, 32),
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = AccentEmerald
        };
        quick.Controls.Add(_lblQuickFeedback);
        tlp.Controls.Add(quick, 0, 1);

        // 3. Protection Health card
        var health = MakeDockedCard(new Padding(12), Padding.Empty);
        health.AutoScroll = true;
        health.Controls.Add(new Label
        {
            Text = "Protection health",
            Font = new Font("Segoe UI", 10f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Location = new Point(16, 10),
            AutoSize = true
        });
        _lblHealthAi = CreateHealthRow(health, 38, "ONNX engines", "Loading best_320s, pordav4x3, image_safety_xs, mobileclip, yamnet...");
        _lblHealthOverlay = CreateHealthRow(health, 66, "Screen overlay", "Checking WDA_EXCLUDEFROMCAPTURE...");
        _lblHealthAudio = CreateHealthRow(health, 94, "Playback audio", "Waiting...");
        _lblHealthSkip = CreateHealthRow(health, 122, "Timestamp skip", "Checking...");
        _lblHealthScan = CreateHealthRow(health, 150, "Last scan", "Waiting for first frame...");
        _lblHealthBlocks = CreateHealthRow(health, 178, "Interceptions", "0 blocked");
        tlp.Controls.Add(health, 0, 2);

        page.Controls.Add(tlp);
    }

    private void BuildAiTab(Panel page)
    {
        var stack = MakeSectionStack(3);

        var cardGender = MakeSectionCard(164);
        cardGender.Controls.Add(MakeTitle("Gender filter (PordaV4x3 + NudeNet)", 16, 12));
        _rbGenderFemale = MakeRadio(cardGender, "Female only — blur exposed female bodies neck to ankle (plus face when face blurring is on)", 16, 40);
        _rbGenderMale = MakeRadio(cardGender, "Male only — blur male bodies (plus face when face blurring is on)", 16, 68);
        _rbGenderBoth = MakeRadio(cardGender, "Both — blur semi-nude and nude bodies for both genders", 16, 96);
        _rbGenderNone = MakeRadio(cardGender, "Off (no blur) — disable body blur while keeping intimate and domain guards active", 16, 124);
        _rbGenderFemale.CheckedChanged += (_, _) => SaveAiSettings();
        _rbGenderMale.CheckedChanged += (_, _) => SaveAiSettings();
        _rbGenderBoth.CheckedChanged += (_, _) => SaveAiSettings();
        _rbGenderNone.CheckedChanged += (_, _) => SaveAiSettings();
        AddSectionCard(stack, cardGender, 0, 164);

        var cardFace = MakeSectionCard(196);
        cardFace.Controls.Add(MakeTitle("Face blurring and sensitivity", 16, 12));
        (_tglBlurFaces, _) = MakeSwitchRow(
            cardFace,
            "Face blurring",
            "When off, keeps upper face visible while blurring neck and body up to the jawline",
            16, 40, 848,
            "Disable Face Blurring",
            v => { _config.BlurFaces = v; SaveAndSync(); },
            isProtectedOverride: () => ContentGuardRules.IsBlurProtectionActive(_config.TamperGuardEnabled, _config.GenderFilter));

        var faceCols = new TableLayoutPanel
        {
            Location = new Point(16, 100),
            Size = new Size(848, 80),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ColumnCount = 2,
            RowCount = 1,
            BackColor = BgCard
        };
        faceCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        faceCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));

        var sensCol = new Panel { Size = new Size(416, 76), Padding = new Padding(0, 0, 16, 0), BackColor = BgCard };
        _lblSensitivityVal = new Label { Text = "Sensitivity threshold: 0.25", Location = new Point(0, 0), Size = new Size(400, 22), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        sensCol.Controls.Add(_lblSensitivityVal);
        _trkSensitivity = MakeTrackBar(15, 45, 5, 0, 26, 400);
        _trkSensitivity.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        _trkSensitivity.Scroll += (_, _) => _lblSensitivityVal.Text = $"Sensitivity threshold: {_trkSensitivity.Value / 100f:F2} (0.15 stricter blur, 0.45 fewer blurs)";
        _trkSensitivity.MouseUp += (_, _) => OnSensitivityCommitted();
        _trkSensitivity.KeyUp += (_, _) => OnSensitivityCommitted();
        sensCol.Controls.Add(_trkSensitivity);
        sensCol.Dock = DockStyle.Fill;
        faceCols.Controls.Add(sensCol, 0, 0);

        var intervalCol = new Panel { Size = new Size(416, 76), Padding = new Padding(12, 0, 0, 0), BackColor = BgCard };
        _lblIntervalVal = new Label { Text = "Scan interval: 320 ms", Location = new Point(12, 0), Size = new Size(400, 22), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        intervalCol.Controls.Add(_lblIntervalVal);
        _trkInterval = MakeTrackBar(200, 800, 100, 12, 26, 400);
        _trkInterval.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        _trkInterval.Scroll += (_, _) => _lblIntervalVal.Text = $"Scan interval: {_trkInterval.Value} ms";
        _trkInterval.MouseUp += (_, _) => SaveAiSettings();
        _trkInterval.KeyUp += (_, _) => SaveAiSettings();
        intervalCol.Controls.Add(_trkInterval);
        intervalCol.Dock = DockStyle.Fill;
        faceCols.Controls.Add(intervalCol, 1, 0);

        cardFace.Controls.Add(faceCols);
        AddSectionCard(stack, cardFace, 1, 196);

        var cardStyle = MakeSectionCard(262, isLast: true);
        cardStyle.Controls.Add(MakeTitle("Overlay style, opacity, and blur radius", 16, 12));

        var styleCols = new TableLayoutPanel
        {
            Location = new Point(16, 40),
            Size = new Size(848, 208),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ColumnCount = 2,
            RowCount = 1,
            BackColor = BgCard
        };
        styleCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        styleCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));

        var styleLeft = new Panel { Size = new Size(416, 208), BackColor = BgCard };
        _rbStyleBlack = MakeRadio(styleLeft, "Solid black — opaque matte cover", 0, 4);
        _rbStyleFrosted = MakeRadio(styleLeft, "Dark frosted — translucent graphite cover with subtle rim", 0, 34);
        _rbStyleLight = MakeRadio(styleLeft, "Light censor — bright neutral block", 0, 64);
        _rbStyleBlack.CheckedChanged += (_, _) => SaveAiSettings();
        _rbStyleFrosted.CheckedChanged += (_, _) => SaveAiSettings();
        _rbStyleLight.CheckedChanged += (_, _) => SaveAiSettings();
        styleLeft.Dock = DockStyle.Fill;
        styleCols.Controls.Add(styleLeft, 0, 0);

        var styleRight = new Panel { Size = new Size(416, 208), BackColor = BgCard };
        _lblOpacityVal = new Label { Text = "Blur opacity: 100%", Location = new Point(12, 0), Size = new Size(400, 20), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        styleRight.Controls.Add(_lblOpacityVal);

        _btnOpacity100 = MakeSecondaryButton("100%", new Size(56, 24));
        _btnOpacity100.Location = new Point(12, 24);
        _btnOpacity100.Click += (_, _) => OnOpacityCommitted(100);
        styleRight.Controls.Add(_btnOpacity100);

        _btnOpacity75 = MakeSecondaryButton("75%", new Size(56, 24));
        _btnOpacity75.Location = new Point(74, 24);
        _btnOpacity75.Click += (_, _) => OnOpacityCommitted(75);
        styleRight.Controls.Add(_btnOpacity75);

        _btnOpacity50 = MakeSecondaryButton("50%", new Size(56, 24));
        _btnOpacity50.Location = new Point(136, 24);
        _btnOpacity50.Click += (_, _) => OnOpacityCommitted(50);
        styleRight.Controls.Add(_btnOpacity50);

        _btnOpacity25 = MakeSecondaryButton("25%", new Size(56, 24));
        _btnOpacity25.Location = new Point(198, 24);
        _btnOpacity25.Click += (_, _) => OnOpacityCommitted(25);
        styleRight.Controls.Add(_btnOpacity25);

        _trkOpacity = MakeTrackBar(0, 100, 10, 12, 54, 400);
        _trkOpacity.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        _trkOpacity.Scroll += (_, _) => _lblOpacityVal.Text = $"Blur opacity: {_trkOpacity.Value}%";
        _trkOpacity.MouseUp += (_, _) => OnOpacityCommitted(_trkOpacity.Value);
        _trkOpacity.KeyUp += (_, _) => OnOpacityCommitted(_trkOpacity.Value);
        styleRight.Controls.Add(_trkOpacity);

        _lblOpacityHint = new Label { Text = "Values below 50% require unlock", Location = new Point(16, 88), Size = new Size(396, 20), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = AccentAmber, Font = new Font("Segoe UI", 8.4f) };
        styleRight.Controls.Add(_lblOpacityHint);
        _lblOpacityHint.BringToFront();

        _lblBlurRadiusVal = new Label { Text = "Blur radius: 24 px", Location = new Point(12, 114), Size = new Size(400, 20), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        styleRight.Controls.Add(_lblBlurRadiusVal);

        _trkBlurRadius = MakeTrackBar(0, 40, 5, 12, 138, 400);
        _trkBlurRadius.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right;
        _trkBlurRadius.Scroll += (_, _) => _lblBlurRadiusVal.Text = $"Blur radius: {_trkBlurRadius.Value} px";
        _trkBlurRadius.MouseUp += (_, _) => OnBlurRadiusCommitted(_trkBlurRadius.Value);
        _trkBlurRadius.KeyUp += (_, _) => OnBlurRadiusCommitted(_trkBlurRadius.Value);
        styleRight.Controls.Add(_trkBlurRadius);

        _lblBlurRadiusHint = new Label { Text = "Values below 5 px require unlock", Location = new Point(16, 172), Size = new Size(396, 20), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, ForeColor = AccentAmber, Font = new Font("Segoe UI", 8.4f) };
        styleRight.Controls.Add(_lblBlurRadiusHint);
        _lblBlurRadiusHint.BringToFront();

        styleRight.Dock = DockStyle.Fill;
        styleCols.Controls.Add(styleRight, 1, 0);

        cardStyle.Controls.Add(styleCols);
        AddSectionCard(stack, cardStyle, 2, 262);

        page.Controls.Add(stack);
    }

    private void BuildIntimateTab(Panel page)
    {
        var stack = MakeSectionStack(4);

        var cardIntimate = MakeSectionCard(208);
        cardIntimate.Controls.Add(MakeTitle("Intimate scene and playback audio guard", 16, 12));

        (_tglIntimateGuard, _) = MakeSwitchRow(
            cardIntimate,
            "Auto-action on intimate scenes",
            "Covers the screen first, then skips or exits on kissing, bed scenes, explicit frames, or moaning audio",
            16, 40, 848,
            "Disable Intimate Video Guard",
            v => { _config.IntimateGuardEnabled = v; SaveAndSync(); });

        (_tglIntimateAudio, _) = MakeSwitchRow(
            cardIntimate,
            "System playback audio analysis (WASAPI + yamnet.onnx)",
            "Visual-first gated audio check so normal dialogue does not trigger",
            16, 96, 848,
            "Disable Playback Audio AI",
            v => { _config.IntimateAudioEnabled = v; SaveAndSync(); });

        (_tglAutoMovieAudio, _) = MakeSwitchRow(
            cardIntimate,
            "Auto audio guard on video players",
            "Monitors playback audio on VLC, Stremio, Nuvio, MPV, Kodi, and browser video players",
            16, 152, 848,
            "Disable Auto Video Player Audio",
            v => { _config.AutoMovieAudioEnabled = v; SaveAndSync(); });

        AddSectionCard(stack, cardIntimate, 0, 208);

        var cardSkip = MakeSectionCard(296);
        cardSkip.Controls.Add(MakeTitle("Community and custom timestamp skip", 16, 12));

        (_tglCommunitySkip, _) = MakeSwitchRow(
            cardSkip,
            "Hybrid timestamp skip (CleanStream + custom)",
            "Jumps past verified CleanStream and custom timestamps; falls back to on-device detection",
            16, 40, 848,
            "Disable Hybrid Timestamp Skip",
            v => { _config.CommunitySkipEnabled = v; SaveAndSync(); });

        _lblSkipLiveInfo = new Label
        {
            Text = "Windows MediaSession sync ready (Chrome, Brave, Edge, Firefox, VLC, Stremio)",
            Location = new Point(16, 96),
            Size = new Size(848, 20),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ForeColor = TextSecondary,
            Font = new Font("Segoe UI", 8.8f)
        };
        cardSkip.Controls.Add(_lblSkipLiveInfo);

        _lblCustomSkipTitle = new Label
        {
            Text = "Custom movie and episode timestamps (0)",
            Location = new Point(16, 124),
            Size = new Size(560, 24),
            ForeColor = TextPrimary,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold)
        };
        cardSkip.Controls.Add(_lblCustomSkipTitle);

        var btnAddCustomSkip = MakePrimaryButton("Add custom timestamps", new Size(216, 30));
        btnAddCustomSkip.Location = new Point(648, 120);
        btnAddCustomSkip.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        btnAddCustomSkip.Click += (_, _) => ShowAddCustomTimestampDialog();
        cardSkip.Controls.Add(btnAddCustomSkip);

        _flpCustomSkips = new FlowLayoutPanel
        {
            Location = new Point(16, 156),
            Size = new Size(848, 124),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            BackColor = BgCanvas,
            AutoScroll = true,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            Padding = new Padding(6)
        };
        _flpCustomSkips.SizeChanged += (_, _) => ResizeTimestampRows();
        cardSkip.Controls.Add(_flpCustomSkips);
        AddSectionCard(stack, cardSkip, 1, 296);

        var cardAction = MakeSectionCard(124);
        cardAction.Controls.Add(MakeTitle("Action when an intimate scene triggers", 16, 12));
        _rbActionSmart = MakeRadio(cardAction, "Smart context (Reels/Shorts: next reel; players and streaming: progressive skip; general web: close tab)", 16, 44);
        _rbActionBack = MakeRadio(cardAction, "Always exit video (blur first, pause playback, and close tab or go back)", 16, 76);
        _rbActionSmart.CheckedChanged += (_, _) => SaveIntimateSettings();
        _rbActionBack.CheckedChanged += (_, _) => SaveIntimateSettings();
        AddSectionCard(stack, cardAction, 2, 124);

        var cardDrm = MakeSectionCard(144, isLast: true);
        cardDrm.Controls.Add(MakeTitle("DRM streaming policy (Netflix, Prime Video, Hotstar, Chorki, Hoichoi)", 16, 12));
        _rbDrmWarn = MakeRadio(cardDrm, "Show notice once per session when DRM streaming may restrict capture", 16, 42);
        _rbDrmBlock = MakeRadio(cardDrm, "Auto-block DRM apps and sites", 16, 72);
        _rbDrmOff = MakeRadio(cardDrm, "Off (allow silently)", 16, 102);
        _rbDrmWarn.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.WarnOnly);
        _rbDrmBlock.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.AutoBlock);
        _rbDrmOff.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.Off);
        AddSectionCard(stack, cardDrm, 3, 144);

        page.Controls.Add(stack);
    }

    private void BuildGuardTab(Panel page)
    {
        var tlp = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            MinimumSize = new Size(0, 740),
            Padding = new Padding(16),
            RowCount = 2,
            ColumnCount = 1,
            BackColor = BgCanvas
        };
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 308));
        tlp.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

        var togglesCard = MakeSectionCard(296);
        togglesCard.Controls.Add(MakeTitle("Protection modules and uninstall lock", 16, 10));

        var switchCols = new TableLayoutPanel
        {
            Location = new Point(12, 36),
            Size = new Size(856, 200),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ColumnCount = 2,
            RowCount = 1,
            BackColor = BgCard
        };
        switchCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        switchCols.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));

        var leftCol = new Panel { Size = new Size(424, 200), BackColor = BgCard };
        (_tglWebsiteBlocker, _) = MakeSwitchRow(leftCol, "Website and domain blocker", "Blocks adult domains and custom sites via hosts and URL rules", 4, 0, 412, "Disable Website Blocker", v => { _config.WebsiteBlockerEnabled = v; SaveAndSync(); });
        (_tglKeywordBlocker, _) = MakeSwitchRow(leftCol, "Keyword and search blocker", "Blocks adult and custom words in URLs, titles, and search bars", 4, 50, 412, "Disable Keyword Blocker", v => { _config.KeywordBlockerEnabled = v; SaveAndSync(); });
        (_tglAppBlocker, _) = MakeSwitchRow(leftCol, "Blocked apps/softwares watchdog", "Closes custom blocked software by display name or .exe on launch", 4, 100, 412, "Disable App/Software Blocker", v => { _config.AppBlockerEnabled = v; SaveAndSync(); });
        (_tglBlockIncognito, _) = MakeSwitchRow(leftCol, "Block incognito and private mode", "Disables Chrome, Brave, Edge, and Firefox private windows", 4, 150, 412, "Allow Incognito Mode", v =>
        {
            _config.BlockIncognito = v;
            if (v) InstallerEngine.EnforceIncognitoPolicies();
            else InstallerEngine.RestoreIncognitoPolicies();
            SaveAndSync();
        });
        leftCol.Dock = DockStyle.Fill;
        switchCols.Controls.Add(leftCol, 0, 0);

        var rightCol = new Panel { Size = new Size(424, 200), BackColor = BgCard };
        (_tglCrossBlock, _) = MakeSwitchRow(rightCol, "5-in-10m auto-lockout", "Locks screen 5 min after 5 blocked attempts in 10 min", 10, 0, 410, "Disable Auto-Lockout", v => { _config.CrossBlockLockoutEnabled = v; SaveAndSync(); });
        (_tglSocialBlock, _) = MakeSwitchRow(rightCol, "Block social media sites", "Blocks Instagram, Facebook, TikTok, Reddit, X, and Telegram", 10, 50, 410, "Unblock Social Sites", v => { _config.BlockSocialDistractions = v; SaveAndSync(); });
        (_tglHostsBlock, _) = MakeSwitchRow(rightCol, "System hosts file blocking", "Writes blocked domains to the Windows hosts file", 10, 100, 410, "Disable Hosts Blocking", v => { _config.BlockHostsFile = v; SaveAndSync(); });
        (_tglTamperGuard, _lblTamperGuardSub) = MakeSwitchRow(
            rightCol,
            "Uninstall protection",
            GetUninstallProtectionSubtitle(false),
            10, 150, 410,
            "Disable Uninstall Protection",
            SetUninstallProtection,
            isUninstallProtectionToggle: true);
        rightCol.Dock = DockStyle.Fill;
        switchCols.Controls.Add(rightCol, 1, 0);

        togglesCard.Controls.Add(switchCols);

        (_tglSevereNudity, _) = MakeSwitchRow(
            togglesCard,
            "Severe / extreme nudity blocker",
            "Blocks 52 built-in IMDb Severe/Extreme titles plus live Parents Guide checks",
            16, 238, 848,
            "Disable Severe Nudity Blocker",
            v => { _config.SevereNudityBlockerEnabled = v; SaveAndSync(); });

        togglesCard.Dock = DockStyle.Fill;
        tlp.Controls.Add(togglesCard, 0, 0);

        var listsPanel = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 2 };
        listsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        listsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        listsPanel.RowStyles.Add(new RowStyle(SizeType.Percent, 50f));
        listsPanel.RowStyles.Add(new RowStyle(SizeType.Percent, 50f));

        (_lblKwHeader, _flpKeywords) = BuildChipListCard(
            listsPanel, 0, 0, "Custom Blocked Keywords", "Add keyword (e.g. adult word)...",
            kw =>
            {
                string clean = kw.Trim().ToLowerInvariant();
                if (!string.IsNullOrEmpty(clean) && !_config.CustomKeywords.Contains(clean, StringComparer.OrdinalIgnoreCase))
                {
                    _config.CustomKeywords.Add(clean);
                    SaveAndSync();
                }
            },
            kw =>
            {
                if (!RunGatedIfProtected($"Remove Keyword ({kw})")) return;
                _config.CustomKeywords.RemoveAll(x => string.Equals(x, kw, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        (_lblSiteHeader, _flpSites) = BuildChipListCard(
            listsPanel, 1, 0, "Custom Blocked Websites", "Add domain (e.g. example.com)...",
            site =>
            {
                string clean = ContentGuardRules.NormalizeHost(site);
                if (!string.IsNullOrEmpty(clean) && clean.Contains('.') && !_config.CustomWebsites.Contains(clean, StringComparer.OrdinalIgnoreCase))
                {
                    _config.CustomWebsites.Add(clean);
                    SaveAndSync();
                }
            },
            site =>
            {
                if (!RunGatedIfProtected($"Unblock Website ({site})")) return;
                _config.CustomWebsites.RemoveAll(x => string.Equals(x, site, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        (_lblAppHeader, _flpApps) = BuildChipListCard(
            listsPanel, 0, 1, "Blocked Apps/Softwares", "Add software name or .exe (e.g. Discord, VLC)...",
            app =>
            {
                string clean = ContentGuardRules.NormalizeBlockedSoftwareEntry(app);
                if (!string.IsNullOrEmpty(clean) &&
                    !ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess(clean) &&
                    !_config.CustomApps.Contains(clean, StringComparer.OrdinalIgnoreCase))
                {
                    _config.CustomApps.Add(clean);
                    SaveAndSync();
                }
            },
            app =>
            {
                string raw = ContentGuardRules.NormalizeBlockedSoftwareEntry(app);
                if (!RunGatedIfProtected($"Unblock Software ({app})")) return;
                _config.CustomApps.RemoveAll(x => string.Equals(x, raw, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        (_lblSevereHeader, _flpSevereTitles) = BuildChipListCard(
            listsPanel, 1, 1, "Severe Nudity Titles (+52 built-in)", "Add movie/series title or IMDb ID...",
            title =>
            {
                string key = SevereNudityRules.NormalizeTitleKey(title);
                if (string.IsNullOrWhiteSpace(key)) return;
                string? imdb = SevereNudityRules.ExtractImdbId(title);
                var entry = new SevereTitleEntry(key, title.Trim(), imdb, "severe");
                if (_config.AddSevereNudityTitle(entry))
                {
                    _severeNudityService.SeedPersistedEntries([entry]);
                    SaveAndSync();
                }
            },
            title =>
            {
                var match = _config.SevereNudityTitles.FirstOrDefault(e =>
                    string.Equals(e.Title, title, StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(e.Key, title, StringComparison.OrdinalIgnoreCase));
                if (match == null) return;
                if (!RunGatedIfProtected($"Remove Severe Title ({match.Title})")) return;
                _config.RemoveSevereNudityTitle(match.Key);
                _severeNudityService.RemoveCachedEntry(match.Key, match.ImdbId);
                SaveAndSync();
            });

        tlp.Controls.Add(listsPanel, 0, 1);
        page.Controls.Add(tlp);
    }

    private void BuildSecurityTab(Panel page)
    {
        var stack = MakeSectionStack(5);

        // Uninstall Protection Card
        var cardTamper = MakeSectionCard(100);
        cardTamper.Controls.Add(MakeTitle("Uninstall protection and tamper shield", 16, 12));
        (_tglSecurityTamper, _lblSecurityTamperSub) = MakeSwitchRow(
            cardTamper,
            "Uninstall protection",
            GetUninstallProtectionSubtitle(false),
            16, 40, 848,
            "Disable Uninstall Protection",
            SetUninstallProtection,
            isUninstallProtectionToggle: true);
        AddSectionCard(stack, cardTamper, 0, 100);

        // Unlock Method & OTP Card
        var cardOtp = MakeSectionCard(260);
        cardOtp.Controls.Add(MakeTitle("Unlock method and OTP relay (Email or @SaveGaze_Bot)", 16, 12));

        _rbUnlockPw = MakeRadio(cardOtp, "Password and phrase (master password + 40s commitment sentence)", 16, 40);
        _rbUnlockEmail = MakeRadio(cardOtp, "Email code (6-digit OTP to verified email — fail-closed offline)", 16, 66);
        _rbUnlockTelegram = MakeRadio(cardOtp, "Telegram code (6-digit OTP via @SaveGaze_Bot — fail-closed offline)", 16, 92);
        _rbUnlockPw.Click += (_, _) => OnSelectUnlockMethod(UnlockMethod.PasswordAndSentence);
        _rbUnlockEmail.Click += (_, _) => OnSelectUnlockMethod(UnlockMethod.EmailOtp);
        _rbUnlockTelegram.Click += (_, _) => OnSelectUnlockMethod(UnlockMethod.TelegramOtp);

        cardOtp.Controls.Add(new Label { Text = "Verified email", Location = new Point(16, 128), Size = new Size(104, 22), ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) });
        _txtOtpEmail = MakeTextBox(124, 125, 280, "name@example.com");
        cardOtp.Controls.Add(_txtOtpEmail);

        _btnVerifyEmail = MakePrimaryButton("Verify and save", new Size(148, 28));
        _btnVerifyEmail.Location = new Point(412, 124);
        _btnVerifyEmail.Click += (_, _) => VerifyAndSaveEmail();
        cardOtp.Controls.Add(_btnVerifyEmail);

        _btnRemoveEmail = MakeSecondaryButton("Remove email", new Size(124, 28));
        _btnRemoveEmail.Location = new Point(568, 124);
        _btnRemoveEmail.Click += (_, _) => RemoveVerifiedEmail();
        cardOtp.Controls.Add(_btnRemoveEmail);

        _lblEmailStatus = new Label { Location = new Point(124, 156), Size = new Size(732, 20), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, Font = new Font("Segoe UI", 8.5f), ForeColor = TextMuted };
        cardOtp.Controls.Add(_lblEmailStatus);

        cardOtp.Controls.Add(new Label { Text = "Telegram bot", Location = new Point(16, 188), Size = new Size(104, 22), ForeColor = TextSecondary, Font = new Font("Segoe UI", 9f, FontStyle.Bold) });
        _btnConnectTelegram = MakePrimaryButton("Connect @SaveGaze_Bot", new Size(184, 30));
        _btnConnectTelegram.Location = new Point(124, 184);
        _btnConnectTelegram.Click += async (_, _) => await StartTelegramPairingAsync();
        cardOtp.Controls.Add(_btnConnectTelegram);

        _btnCancelPair = MakeSecondaryButton("Cancel pairing", new Size(124, 30));
        _btnCancelPair.Location = new Point(316, 184);
        _btnCancelPair.Visible = false;
        _btnCancelPair.Click += (_, _) => StopTelegramPairing("Telegram pairing cancelled.");
        cardOtp.Controls.Add(_btnCancelPair);

        _btnDisconnectTelegram = MakeSecondaryButton("Disconnect Telegram", new Size(156, 30));
        _btnDisconnectTelegram.Location = new Point(316, 184);
        _btnDisconnectTelegram.Visible = false;
        _btnDisconnectTelegram.Click += (_, _) => DisconnectTelegram();
        cardOtp.Controls.Add(_btnDisconnectTelegram);

        _lblTelegramStatus = new Label { Location = new Point(124, 220), Size = new Size(732, 28), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, Font = new Font("Segoe UI", 8.5f), ForeColor = TextMuted };
        cardOtp.Controls.Add(_lblTelegramStatus);
        AddSectionCard(stack, cardOtp, 1, 260);

        // Master Password Card
        var cardPw = MakeSectionCard(168);
        cardPw.Controls.Add(MakeTitle("Master password", 16, 12));
        cardPw.Controls.Add(new Label { Text = "Current password", Location = new Point(16, 48), Size = new Size(132, 22), ForeColor = TextSecondary });
        _txtCurPw = MakeTextBox(152, 45, 224);
        _txtCurPw.PasswordChar = '*';
        cardPw.Controls.Add(_txtCurPw);

        cardPw.Controls.Add(new Label { Text = "New password", Location = new Point(16, 84), Size = new Size(132, 22), ForeColor = TextSecondary });
        _txtNewPw = MakeTextBox(152, 81, 224);
        _txtNewPw.PasswordChar = '*';
        cardPw.Controls.Add(_txtNewPw);

        var btnPw = MakePrimaryButton("Update password", new Size(164, 30));
        btnPw.Location = new Point(388, 79);
        btnPw.Click += (_, _) => UpdateMasterPassword();
        cardPw.Controls.Add(btnPw);

        _btnClearPw = MakeSecondaryButton("Remove password", new Size(152, 30));
        _btnClearPw.Location = new Point(560, 79);
        _btnClearPw.Click += (_, _) => ClearMasterPassword();
        cardPw.Controls.Add(_btnClearPw);

        _lblPwFeedback = new Label { Location = new Point(16, 124), Size = new Size(840, 24), Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right, Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        cardPw.Controls.Add(_lblPwFeedback);
        AddSectionCard(stack, cardPw, 2, 168);

        // Browser Extension & Native Host Card
        var cardExt = MakeSectionCard(136);
        cardExt.Controls.Add(MakeTitle("Browser extension sync (Chrome, Brave, Edge)", 16, 12));
        cardExt.Controls.Add(new Label { Text = "Extension ID", Location = new Point(16, 48), Size = new Size(104, 22), ForeColor = TextSecondary });
        _txtExtId = MakeTextBox(124, 45, 344);
        cardExt.Controls.Add(_txtExtId);

        var btnBindExt = MakePrimaryButton("Register native host", new Size(164, 30));
        btnBindExt.Location = new Point(480, 43);
        btnBindExt.Click += (_, _) =>
        {
            _config.ExtensionId = _txtExtId.Text.Trim();
            _config.Save();
            InstallerEngine.RegisterNativeMessagingHost(AppContext.BaseDirectory, _config.ExtensionId);
            MessageBox.Show($"Native Messaging registered for Chrome, Brave, and Edge ({BrandConfig.NativeHostName}).",
                BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Information);
        };
        cardExt.Controls.Add(btnBindExt);

        var btnOpenExt = MakeSecondaryButton("Open extension folder", new Size(172, 30));
        btnOpenExt.Location = new Point(652, 43);
        btnOpenExt.Click += (_, _) => OpenExtensionFolder();
        cardExt.Controls.Add(btnOpenExt);

        cardExt.Controls.Add(new Label
        {
            Text = "Load the SaveGaze extension folder in chrome://extensions or brave://extensions (Developer mode) to sync lists and timestamps.",
            Location = new Point(16, 86),
            Size = new Size(848, 32),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ForeColor = TextMuted,
            Font = new Font("Segoe UI", 8.5f)
        });
        AddSectionCard(stack, cardExt, 3, 136);

        // App Updates & Uninstall Card
        var cardUpd = MakeSectionCard(196, isLast: true);
        cardUpd.Controls.Add(MakeTitle($"Updates and uninstall ({BrandConfig.DesktopDisplayName} v{BrandConfig.AppVersion})", 16, 12));

        (_tglAutoUpdates, _) = MakeSwitchRow(
            cardUpd,
            "Auto-check on launch",
            "Checks GitHub Releases (pc-v*) on startup. Updates work even when uninstall protection is on",
            16, 40, 848,
            "Disable Auto-Check Updates",
            v => { _config.AutoCheckUpdates = v; _config.Save(); });

        _btnCheckUpdates = MakePrimaryButton("Check for updates", new Size(172, 34));
        _btnCheckUpdates.Location = new Point(16, 100);
        _btnCheckUpdates.Click += async (_, _) => await CheckUpdatesAsync(manual: true);
        cardUpd.Controls.Add(_btnCheckUpdates);

        _lblUpdateStatus = new Label
        {
            Text = $"Installed: v{BrandConfig.AppVersion} ({BrandConfig.PcBranch}) · Updates always allowed",
            Location = new Point(204, 108),
            Size = new Size(656, 24),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            ForeColor = TextMuted
        };
        cardUpd.Controls.Add(_lblUpdateStatus);

        _btnUninstall = MakeButton($"Uninstall {BrandConfig.AppName}", AccentCrimson, new Size(320, 34));
        _btnUninstall.Location = new Point(16, 148);
        _btnUninstall.Click += (_, _) => PromptUninstall();
        cardUpd.Controls.Add(_btnUninstall);

        AddSectionCard(stack, cardUpd, 4, 196);
        page.Controls.Add(stack);
    }

    // ── Helpers & Lifecycle ────────────────────────────────────────────

    private static string GetUninstallProtectionSubtitle(bool active) =>
        active
            ? "Active: requires challenge to turn off toggles or remove timestamps, keywords, and websites, and blocks uninstall. Updates stay allowed."
            : "Off: toggles and lists can be turned off or removed freely in 1 click. Turn on to lock toggles, lists, and uninstall.";

    private void SetUninstallProtection(bool enabled)
    {
        _config.TamperGuardEnabled = enabled;
        SaveAndSync();
        ProcessGuard.Apply(enabled);
        BindConfigToUi();
    }

    private void SetQuickGender(GenderFilter filter)
    {
        if (filter == GenderFilter.None && _config.GenderFilter != GenderFilter.None &&
            !RunGatedIfProtected("Disable Body Blurring"))
        {
            return;
        }
        _config.GenderFilter = filter;
        SaveAndSync();
        BindConfigToUi();
    }

    private async Task InitializeAiEnginesAsync()
    {
        try
        {
            await Task.Run(() =>
            {
                _nudeDetector = new NudeNetOnnxDetector();
                _genderDetector = new GenderPersonOnnxDetector();
                _sceneDetector = new IntimateSceneOnnxDetector();
                try { _clipDetector = new MobileClipIntimateOnnxDetector(); }
                catch (Exception ex) { DiagLog.Write($"MobileCLIP init failed: {ex.Message}"); }
                _audioDetector = new AudioIntimateOnnxDetector();
                _audioMonitor = new WasapiAudioMonitor(_audioDetector);
                _scanner = new ScreenScannerService(
                    () => _config,
                    _overlay,
                    _nudeDetector,
                    _genderDetector,
                    _sceneDetector,
                    _audioMonitor,
                    _exitController,
                    _clipDetector);
            });
            _scanner!.Start();
            RefreshHealthLabels();
        }
        catch (Exception ex)
        {
            _lblHealthAi.Text = "Failed to initialize ONNX models: " + ex.Message;
            _lblHealthAi.ForeColor = AccentCrimson;
        }
    }

    private void BindConfigToUi()
    {
        _isBindingUi = true;
        try
        {
            _rbGenderFemale.Checked = _config.GenderFilter == GenderFilter.FemaleOnly;
            _rbGenderMale.Checked = _config.GenderFilter == GenderFilter.MaleOnly;
            _rbGenderBoth.Checked = _config.GenderFilter == GenderFilter.Both;
            _rbGenderNone.Checked = _config.GenderFilter == GenderFilter.None;
            UpdateGenderQuickChips();

            _tglBlurFaces.Checked = _config.BlurFaces;
            _trkSensitivity.Value = Math.Clamp((int)Math.Round(_config.Sensitivity * 100f), 15, 45);
            _lblSensitivityVal.Text = $"Sensitivity threshold: {_config.Sensitivity:F2} (0.15 stricter blur, 0.45 fewer blurs)";
            _trkInterval.Value = Math.Clamp(_config.ScanIntervalMs, 200, 800);
            _lblIntervalVal.Text = $"Scan interval: {_config.ScanIntervalMs} ms";
            _rbStyleBlack.Checked = _config.BlurStyle == BlurStyle.SolidBlack;
            _rbStyleFrosted.Checked = _config.BlurStyle == BlurStyle.DarkFrosted;
            _rbStyleLight.Checked = _config.BlurStyle == BlurStyle.LightCensor;
            _trkOpacity.Value = Math.Clamp(_config.BlurOpacity, 0, 100);
            _lblOpacityVal.Text = $"Blur opacity: {_config.BlurOpacity}%";
            _trkBlurRadius.Value = Math.Clamp(_config.BlurRadius, 0, 40);
            _lblBlurRadiusVal.Text = $"Blur radius: {_config.BlurRadius} px";
            RefreshBlurLockHints();

            _tglIntimateGuard.Checked = _config.IntimateGuardEnabled;
            _tglIntimateAudio.Checked = _config.IntimateAudioEnabled;
            _tglAutoMovieAudio.Checked = _config.AutoMovieAudioEnabled;
            _tglCommunitySkip.Checked = _config.CommunitySkipEnabled;
            _rbActionSmart.Checked = _config.IntimateActionMode == IntimateActionMode.SmartContext;
            _rbActionBack.Checked = _config.IntimateActionMode == IntimateActionMode.BackOnly;
            _rbDrmWarn.Checked = _config.DrmAppPolicy == DrmAppPolicy.WarnOnly;
            _rbDrmBlock.Checked = _config.DrmAppPolicy == DrmAppPolicy.AutoBlock;
            _rbDrmOff.Checked = _config.DrmAppPolicy == DrmAppPolicy.Off;

            _tglWebsiteBlocker.Checked = _config.WebsiteBlockerEnabled;
            _tglKeywordBlocker.Checked = _config.KeywordBlockerEnabled;
            _tglAppBlocker.Checked = _config.AppBlockerEnabled;
            _tglBlockIncognito.Checked = _config.BlockIncognito;
            _tglCrossBlock.Checked = _config.CrossBlockLockoutEnabled;
            _tglSocialBlock.Checked = _config.BlockSocialDistractions;
            _tglHostsBlock.Checked = _config.BlockHostsFile;
            _tglSevereNudity.Checked = _config.SevereNudityBlockerEnabled;

            _tglTamperGuard.Checked = _config.TamperGuardEnabled;
            _tglSecurityTamper.Checked = _config.TamperGuardEnabled;
            string tamperSub = GetUninstallProtectionSubtitle(_config.TamperGuardEnabled);
            _lblTamperGuardSub.Text = tamperSub;
            _lblSecurityTamperSub.Text = tamperSub;
            _btnUninstall.Text = _config.TamperGuardEnabled
                ? "Uninstall locked (uninstall protection on)"
                : $"Uninstall {BrandConfig.AppName}";
            _btnUninstall.BackColor = _config.TamperGuardEnabled ? BgRaised : AccentCrimson;
            _btnUninstall.ForeColor = _config.TamperGuardEnabled ? TextMuted : TextPrimary;

            BindOtpUi();
            RefreshListCards();
            _txtExtId.Text = _config.ExtensionId;
            _btnClearPw.Visible = !string.IsNullOrWhiteSpace(_config.PasswordHash);
            _tglAutoUpdates.Checked = _config.AutoCheckUpdates;
            UpdateMasterButtons();
        }
        finally
        {
            _isBindingUi = false;
        }
    }

    private void BindOtpUi()
    {
        _rbUnlockPw.Checked = _config.UnlockMethod == UnlockMethod.PasswordAndSentence;
        _rbUnlockEmail.Checked = _config.UnlockMethod == UnlockMethod.EmailOtp;
        _rbUnlockTelegram.Checked = _config.UnlockMethod == UnlockMethod.TelegramOtp;

        var emailCfg = _config.GetEmailOtpConfig();
        _txtOtpEmail.Text = _config.OtpEmail;
        _btnRemoveEmail.Visible = emailCfg.IsValid;
        if (emailCfg.IsValid)
        {
            _lblEmailStatus.ForeColor = AccentEmerald;
            _lblEmailStatus.Text = $"Verified: {emailCfg.MaskedRecipient()} (changing or removing verifies current email first)";
        }
        else
        {
            _lblEmailStatus.ForeColor = TextMuted;
            _lblEmailStatus.Text = "Not configured. Enter an email and verify a 6-digit code via SaveGaze OTP relay.";
        }

        var tgCfg = OtpDeliveryClient.GetTelegramConfig(_config);
        bool pairingActive = _pairPollTimer != null;
        _btnDisconnectTelegram.Visible = !pairingActive && tgCfg.IsValid;
        _btnCancelPair.Visible = pairingActive;
        _btnConnectTelegram.Enabled = !pairingActive;
        if (!pairingActive)
        {
            if (tgCfg.IsValid)
            {
                _lblTelegramStatus.ForeColor = AccentEmerald;
                _lblTelegramStatus.Text = $"Connected to @SaveGaze_Bot: {tgCfg.DisplayLabel()} (partner token encrypted via Windows DPAPI)";
            }
            else
            {
                _lblTelegramStatus.ForeColor = TextMuted;
                _lblTelegramStatus.Text = "Not connected. Click 'Connect @SaveGaze_Bot' to pair in Telegram.";
            }
        }
    }

    private void UpdateGenderQuickChips()
    {
        StyleQuickChip(_btnQuickFemale, _config.GenderFilter == GenderFilter.FemaleOnly);
        StyleQuickChip(_btnQuickMale, _config.GenderFilter == GenderFilter.MaleOnly);
        StyleQuickChip(_btnQuickBoth, _config.GenderFilter == GenderFilter.Both);
        StyleQuickChip(_btnQuickNone, _config.GenderFilter == GenderFilter.None);
    }

    private static void StyleQuickChip(Button btn, bool active)
    {
        btn.BackColor = active ? AccentEmerald : BgRaised;
        btn.ForeColor = active ? BgCanvas : TextPrimary;
        btn.FlatAppearance.BorderSize = active ? 0 : 1;
        btn.FlatAppearance.BorderColor = BorderHairline;
    }

    private void RefreshListCards()
    {
        _lblKwHeader.Text = $"Custom Blocked Keywords ({_config.CustomKeywords.Count})";
        PopulateChips(_flpKeywords, _config.CustomKeywords.OrderBy(x => x, StringComparer.OrdinalIgnoreCase),
            kw =>
            {
                if (!RunGatedIfProtected($"Remove Keyword ({kw})")) return;
                _config.CustomKeywords.RemoveAll(x => string.Equals(x, kw, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        _lblSiteHeader.Text = $"Custom Blocked Websites ({_config.CustomWebsites.Count})";
        PopulateChips(_flpSites, _config.CustomWebsites.OrderBy(x => x, StringComparer.OrdinalIgnoreCase),
            site =>
            {
                if (!RunGatedIfProtected($"Unblock Website ({site})")) return;
                _config.CustomWebsites.RemoveAll(x => string.Equals(x, site, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        _lblAppHeader.Text = $"Blocked Apps/Softwares ({_config.CustomApps.Count})";
        PopulateChips(_flpApps, _config.CustomApps.OrderBy(x => x, StringComparer.OrdinalIgnoreCase),
            app =>
            {
                string raw = ContentGuardRules.NormalizeBlockedSoftwareEntry(app);
                if (!RunGatedIfProtected($"Unblock Software ({app})")) return;
                _config.CustomApps.RemoveAll(x => string.Equals(x, raw, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        _lblSevereHeader.Text = $"Severe Nudity Titles ({_config.SevereNudityTitles.Count} custom + 52 built-in)";
        PopulateChips(_flpSevereTitles, _config.SevereNudityTitles.OrderBy(x => x.Title, StringComparer.OrdinalIgnoreCase).Select(x => x.Title),
            title =>
            {
                var match = _config.SevereNudityTitles.FirstOrDefault(e =>
                    string.Equals(e.Title, title, StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(e.Key, title, StringComparison.OrdinalIgnoreCase));
                if (match == null) return;
                if (!RunGatedIfProtected($"Remove Severe Title ({match.Title})")) return;
                _config.RemoveSevereNudityTitle(match.Key);
                _severeNudityService.RemoveCachedEntry(match.Key, match.ImdbId);
                SaveAndSync();
            });

        _lblCustomSkipTitle.Text = $"Custom Movie / Episode Timestamps ({_config.CustomSkipEntries.Count})";
        PopulateTimestampRows();
    }

    private void PopulateTimestampRows()
    {
        _flpCustomSkips.SuspendLayout();
        try
        {
            foreach (Control old in _flpCustomSkips.Controls) old.Dispose();
            _flpCustomSkips.Controls.Clear();

            int rowW = Math.Max(600, _flpCustomSkips.ClientSize.Width - 28);
            if (_config.CustomSkipEntries.Count == 0)
            {
                _flpCustomSkips.Controls.Add(new Label
                {
                    Text = "No custom entries yet. Click 'Add custom timestamps' to enter time ranges (for example 35:30-37:10) for unlisted movies or series.",
                    ForeColor = TextMuted,
                    Font = new Font("Segoe UI", 8.8f),
                    Size = new Size(rowW, 42),
                    Margin = new Padding(4, 6, 4, 4)
                });
                return;
            }

            foreach (var entry in _config.CustomSkipEntries)
            {
                var row = new Panel
                {
                    Size = new Size(rowW, 46),
                    BackColor = BgRaised,
                    Margin = new Padding(2, 2, 2, 4)
                };

                row.Controls.Add(new Label
                {
                    Text = entry.DisplayTitle,
                    Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                    ForeColor = TextPrimary,
                    Location = new Point(12, 4),
                    Size = new Size(rowW - 64, 20),
                    Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
                });

                string segSummary = string.Join(", ", entry.Segments.Select(s =>
                    $"{CommunitySkipRules.FormatMs(s.StartMs)}-{CommunitySkipRules.FormatMs(s.EndMs)}"));
                row.Controls.Add(new Label
                {
                    Text = segSummary,
                    Font = new Font("Segoe UI", 8.5f),
                    ForeColor = TextSecondary,
                    Location = new Point(12, 24),
                    Size = new Size(rowW - 64, 18),
                    Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
                });

                var btnDel = MakeSecondaryButton("✕", new Size(34, 30));
                btnDel.ForeColor = AccentCrimson;
                btnDel.Location = new Point(rowW - 44, 8);
                btnDel.Anchor = AnchorStyles.Top | AnchorStyles.Right;
                string keyCopy = entry.Key;
                string titleCopy = entry.DisplayTitle;
                btnDel.Click += (_, _) =>
                {
                    if (!RunGatedIfProtected($"Remove Timestamp ({titleCopy})")) return;
                    _config.RemoveCustomSkipEntry(keyCopy);
                    SaveAndSync();
                };
                row.Controls.Add(btnDel);

                _flpCustomSkips.Controls.Add(row);
            }
        }
        finally
        {
            _flpCustomSkips.ResumeLayout();
        }
    }

    private void ResizeTimestampRows()
    {
        if (_flpCustomSkips == null || _flpCustomSkips.IsDisposed) return;
        int rowW = Math.Max(600, _flpCustomSkips.ClientSize.Width - 28);
        foreach (Control c in _flpCustomSkips.Controls)
        {
            c.Width = rowW;
        }
    }

    private static void PopulateChips(FlowLayoutPanel flp, IEnumerable<string> items, Action<string> onRemove)
    {
        flp.SuspendLayout();
        try
        {
            foreach (Control old in flp.Controls) old.Dispose();
            flp.Controls.Clear();

            var list = items.ToList();
            if (list.Count == 0)
            {
                flp.Controls.Add(new Label
                {
                    Text = "None added yet.",
                    ForeColor = TextMuted,
                    Font = new Font("Segoe UI", 8.5f),
                    AutoSize = true,
                    Margin = new Padding(4, 6, 4, 4)
                });
                return;
            }

            foreach (string item in list)
            {
                var chip = new Panel
                {
                    BackColor = BgRaised,
                    Height = 28,
                    Margin = new Padding(3),
                    Padding = new Padding(8, 4, 4, 4)
                };
                var lbl = new Label
                {
                    Text = item,
                    AutoSize = true,
                    ForeColor = TextPrimary,
                    Font = new Font("Segoe UI", 8.8f),
                    Location = new Point(8, 5)
                };
                chip.Controls.Add(lbl);
                int textW = TextRenderer.MeasureText(item, lbl.Font).Width;
                var btnX = new Button
                {
                    Text = "✕",
                    FlatStyle = FlatStyle.Flat,
                    BackColor = BgCard,
                    ForeColor = AccentCrimson,
                    Font = new Font("Segoe UI", 7.5f, FontStyle.Bold),
                    Size = new Size(22, 20),
                    Location = new Point(12 + textW, 4),
                    Cursor = Cursors.Hand
                };
                btnX.FlatAppearance.BorderSize = 0;
                string captured = item;
                btnX.Click += (_, _) => onRemove(captured);
                chip.Controls.Add(btnX);
                chip.Width = 18 + textW + 22;
                flp.Controls.Add(chip);
            }
        }
        finally
        {
            flp.ResumeLayout();
        }
    }

    private void UpdateMasterButtons()
    {
        bool on = _config.ProtectionEnabled;
        _isBindingUi = true;
        try
        {
            _tglHeaderMaster.Checked = on;
            _tglHomeMaster.Checked = on;
        }
        finally
        {
            _isBindingUi = false;
        }
        _lblHeaderMaster.Text = on ? "Shield on" : "Paused";
        _lblHeaderMaster.ForeColor = on ? TextPrimary : TextMuted;
        _statusDot.Invalidate();
        if (_trayToggleItem != null) _trayToggleItem.Text = on ? "Pause Protection" : "Resume Protection";
        _lblHomeHero.Text = on
            ? $"{BrandConfig.DesktopDisplayName} protection active"
            : $"{BrandConfig.DesktopDisplayName} paused — switch on to resume";
        _lblHomeHero.ForeColor = on ? AccentEmerald : AccentAmber;
    }

    private void RefreshHealthLabels()
    {
        ProcessGuard.Apply(_config.TamperGuardEnabled);
        var snap = _scanner?.Health;
        if (snap != null)
        {
            _lblHealthAi.Text = snap.DetectorReady
                ? (snap.ClipActive
                    ? "Ready (best_320s, pordav4x3, image_safety_xs, mobileclip, yamnet)"
                    : "Ready (best_320s, pordav4x3, image_safety_xs, yamnet)")
                : "Loading...";
            _lblHealthAi.ForeColor = snap.DetectorReady ? AccentEmerald : AccentAmber;
            _lblHealthOverlay.Text = _overlay.IsCleanCapture
                ? "Active · capture-excluded (WDA_EXCLUDEFROMCAPTURE)"
                : "Active · layered overlay";
            _lblHealthOverlay.ForeColor = _overlay.IsCleanCapture ? AccentEmerald : TextSecondary;
            _lblHealthAudio.Text = snap.AudioStatus;
            _lblHealthAudio.ForeColor = snap.AudioActive ? AccentEmerald : TextMuted;
            string skipText = snap.ActiveSkipMatchInfo
                ?? (_config.CommunitySkipEnabled ? "Ready (CleanStream, custom MCF, MediaSession)" : "Off");
            _lblHealthSkip.Text = skipText;
            _lblHealthSkip.ForeColor = snap.ActiveSkipMatchInfo != null ? AccentEmerald : TextMuted;
            _lblSkipLiveInfo.Text = snap.ActiveSkipMatchInfo ?? "Windows MediaSession sync ready (Chrome, Brave, Edge, Firefox, VLC, Stremio)";
            long ageMs = Math.Max(0, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - snap.LastFrameAtMs);
            if (!string.IsNullOrWhiteSpace(snap.LastError))
            {
                _lblHealthScan.Text = $"Scan error: {snap.LastError}";
                _lblHealthScan.ForeColor = AccentCrimson;
            }
            else
            {
                _lblHealthScan.Text = snap.LastFrameAtMs == 0 ? "Waiting..." : (ageMs < 2000 ? $"Just now ({snap.ActiveBlurBoxCount} blur regions)" : $"{ageMs / 1000}s ago");
                _lblHealthScan.ForeColor = TextPrimary;
            }
            _trayStatusItem.Text = _config.ProtectionEnabled ? $"Status: Active ({snap.ActiveBlurBoxCount} blurs)" : "Status: Paused";
        }
        _lblHealthBlocks.Text = $"{_config.TotalBlockedCount} blocked · {_config.CustomKeywords.Count} keywords · {_config.CustomWebsites.Count} sites · {_config.CustomSkipEntries.Count} skips · {_config.SevereNudityTitles.Count + SevereNudityRules.DefaultSevereNudityTitles.Count} severe titles";
        _lblHealthBlocks.ForeColor = TextSecondary;
    }

    public void ReloadConfigFromDisk()
    {
        if (InvokeRequired) { BeginInvoke(ReloadConfigFromDisk); return; }
        _config = AppConfig.Load();
        BindConfigToUi();
        _scanner?.SyncConfig();
    }

    public void HandleRemoteIntimateCaption(string caption)
    {
        if (InvokeRequired) { BeginInvoke(() => HandleRemoteIntimateCaption(caption)); return; }
        if (!_config.ProtectionEnabled || !_config.IntimateGuardEnabled) return;
        _exitController.TriggerIntimateAction(new IntimateSignals(true, true, $"Intimate Caption ({caption})", 0.85f, false));
    }

    public void NoteExtensionHeartbeat() => _scanner?.NoteExtensionActivity();

    public string? ScanImageFromPipe(string base64OrDataUrl)
    {
        if (_scanner == null) return null;
        try { return _scanner.ScanEncodedImageJson(base64OrDataUrl); }
        catch (Exception ex)
        {
            DiagLog.Write($"EXT SCAN ERROR: {ex.GetType().Name}: {ex.Message}");
            return """{"status":"error","error":"scan failed"}""";
        }
    }

    private void ToggleMasterProtection() => SetMasterProtectionFromToggle(!_config.ProtectionEnabled);

    private void SetMasterProtectionFromToggle(bool wantOn)
    {
        if (!wantOn && _config.ProtectionEnabled && !RunGatedIfProtected($"Pause {BrandConfig.AppName} Protection"))
        {
            UpdateMasterButtons();
            return;
        }
        _config.ProtectionEnabled = wantOn;
        SaveAndSync();
        UpdateMasterButtons();
    }

    private void TriggerManualLockout()
    {
        _config.LockoutUntilMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + ContentGuardRules.LockoutDurationMs;
        _config.Save();
    }

    private void RefreshBlurLockHints()
    {
        bool blurLockActive = ContentGuardRules.IsBlurProtectionActive(_config.TamperGuardEnabled, _config.GenderFilter);
        _lblOpacityHint.Visible = blurLockActive;
        _lblBlurRadiusHint.Visible = blurLockActive;
        StyleQuickChip(_btnOpacity100, _config.BlurOpacity == 100);
        StyleQuickChip(_btnOpacity75, _config.BlurOpacity == 75);
        StyleQuickChip(_btnOpacity50, _config.BlurOpacity == 50);
        StyleQuickChip(_btnOpacity25, _config.BlurOpacity == 25);
    }

    private void SaveAiSettings()
    {
        if (_isBindingUi) return;
        var nextGender = _rbGenderNone.Checked ? GenderFilter.None
            : _rbGenderFemale.Checked ? GenderFilter.FemaleOnly
            : _rbGenderMale.Checked ? GenderFilter.MaleOnly : GenderFilter.Both;
        if (nextGender == GenderFilter.None && _config.GenderFilter != GenderFilter.None &&
            !RunGatedIfProtected("Disable Body Blurring"))
        {
            BindConfigToUi();
            return;
        }
        _config.GenderFilter = nextGender;
        _config.BlurStyle = _rbStyleFrosted.Checked ? BlurStyle.DarkFrosted
            : _rbStyleLight.Checked ? BlurStyle.LightCensor : BlurStyle.SolidBlack;
        _config.ScanIntervalMs = _trkInterval.Value;
        UpdateGenderQuickChips();
        RefreshBlurLockHints();
        SaveAndSync();
    }

    private void OnOpacityCommitted(int targetOpacity)
    {
        if (_isBindingUi) return;
        int clamped = Math.Clamp(targetOpacity, 0, 100);
        if (clamped == _config.BlurOpacity && _trkOpacity.Value == clamped) return;
        if (ContentGuardRules.RequiresChallengeForOpacityChange(_config.TamperGuardEnabled, _config.GenderFilter, clamped) &&
            !VerificationDialogForm.VerifyProtectionChange($"Lower Blur Opacity ({clamped}%)", _config, this))
        {
            BindConfigToUi();
            return;
        }
        _config.BlurOpacity = clamped;
        SaveAndSync();
        BindConfigToUi();
    }

    private void OnBlurRadiusCommitted(int targetRadius)
    {
        if (_isBindingUi) return;
        int clamped = Math.Clamp(targetRadius, 0, 40);
        if (clamped == _config.BlurRadius && _trkBlurRadius.Value == clamped) return;
        if (ContentGuardRules.RequiresChallengeForBlurRadiusChange(_config.TamperGuardEnabled, _config.GenderFilter, clamped) &&
            !VerificationDialogForm.VerifyProtectionChange($"Lower Blur Radius ({clamped} px)", _config, this))
        {
            BindConfigToUi();
            return;
        }
        _config.BlurRadius = clamped;
        SaveAndSync();
        BindConfigToUi();
    }

    private void OnSensitivityCommitted()
    {
        if (_isBindingUi) return;
        float target = _trkSensitivity.Value / 100f;
        if (ContentGuardRules.RequiresChallengeForSensitivityChange() && target > _config.Sensitivity &&
            !RunGatedIfProtected("Loosen Detection Sensitivity"))
        {
            _isBindingUi = true;
            _trkSensitivity.Value = Math.Clamp((int)Math.Round(_config.Sensitivity * 100f), 15, 45);
            _lblSensitivityVal.Text = $"Sensitivity threshold: {_config.Sensitivity:F2} (0.15 stricter blur, 0.45 fewer blurs)";
            _isBindingUi = false;
            return;
        }
        _config.Sensitivity = target;
        SaveAndSync();
    }

    private void SaveIntimateSettings()
    {
        if (_isBindingUi) return;
        _config.IntimateActionMode = _rbActionBack.Checked ? IntimateActionMode.BackOnly : IntimateActionMode.SmartContext;
        SaveAndSync();
    }

    private void ShowAddCustomTimestampDialog()
    {
        using var dlg = new Form
        {
            Text = "Add Custom Skip Timestamps",
            Size = new Size(540, 352),
            StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false,
            MinimizeBox = false,
            BackColor = BgCanvas,
            ForeColor = TextPrimary,
            Font = new Font("Segoe UI", 9.5f)
        };

        dlg.Controls.Add(new Label { Text = "Movie or series title (e.g. The Wolverine or The Body S01E06)", Location = new Point(20, 16), Size = new Size(488, 22), ForeColor = TextSecondary });
        var txtTitle = MakeTextBox(20, 40, 484);
        dlg.Controls.Add(txtTitle);

        dlg.Controls.Add(new Label { Text = "Time ranges or MCF / CleanStream JSON (e.g. 35:30-37:10, 01:14:48-01:15:13)", Location = new Point(20, 76), Size = new Size(488, 22), ForeColor = TextSecondary });
        var txtRanges = new TextBox { Location = new Point(20, 100), Size = new Size(484, 112), Multiline = true, ScrollBars = ScrollBars.Vertical, BackColor = BgRaised, ForeColor = TextPrimary, BorderStyle = BorderStyle.FixedSingle };
        dlg.Controls.Add(txtRanges);

        var lblParsed = new Label
        {
            Text = "Enter start-end ranges (mm:ss-mm:ss or hh:mm:ss-hh:mm:ss) or paste JSON.",
            Location = new Point(20, 220),
            Size = new Size(484, 24),
            ForeColor = TextMuted,
            Font = new Font("Segoe UI", 8.8f)
        };
        dlg.Controls.Add(lblParsed);

        var btnCancel = MakeSecondaryButton("Cancel", new Size(96, 34));
        btnCancel.Location = new Point(252, 256);
        btnCancel.Click += (_, _) => { dlg.DialogResult = DialogResult.Cancel; dlg.Close(); };
        dlg.Controls.Add(btnCancel);

        var btnSave = MakePrimaryButton("Save timestamps", new Size(148, 34));
        btnSave.Location = new Point(356, 256);
        btnSave.Enabled = false;

        void RefreshValidation()
        {
            var segs = CommunitySkipRules.ParseCustomTimestampsInput(txtRanges.Text);
            if (segs.Count > 0)
            {
                lblParsed.Text = $"Parsed {segs.Count} segment(s) ready to skip.";
                lblParsed.ForeColor = AccentEmerald;
            }
            else
            {
                lblParsed.Text = "Enter start-end ranges (mm:ss-mm:ss or hh:mm:ss-hh:mm:ss) or paste JSON.";
                lblParsed.ForeColor = TextMuted;
            }
            btnSave.Enabled = !string.IsNullOrWhiteSpace(txtTitle.Text) && segs.Count > 0;
        }

        txtTitle.TextChanged += (_, _) => RefreshValidation();
        txtRanges.TextChanged += (_, _) => RefreshValidation();

        btnSave.Click += (_, _) =>
        {
            var segs = CommunitySkipRules.ParseCustomTimestampsInput(txtRanges.Text);
            if (!_config.SaveCustomSkipEntry(txtTitle.Text, segs))
            {
                return;
            }
            SaveAndSync();
            dlg.DialogResult = DialogResult.OK;
            dlg.Close();
        };
        dlg.Controls.Add(btnSave);

        dlg.ShowDialog(this);
    }

    private void SaveDrmSetting(DrmAppPolicy policy)
    {
        if (_isBindingUi) return;
        if (_config.DrmAppPolicy == DrmAppPolicy.AutoBlock && policy != DrmAppPolicy.AutoBlock &&
            !RunGatedIfProtected("Relax DRM App Policy"))
        {
            BindConfigToUi();
            return;
        }
        _config.DrmAppPolicy = policy;
        SaveAndSync();
    }

    private void SaveAndSync()
    {
        _config.Save();
        _scanner?.SyncConfig();
        RefreshListCards();
        RefreshHealthLabels();
    }

    private void QuickAddWebsite()
    {
        string site = ContentGuardRules.NormalizeHost(_txtQuickSite.Text);
        if (string.IsNullOrEmpty(site) || !site.Contains('.'))
        {
            _lblQuickFeedback.ForeColor = AccentCrimson;
            _lblQuickFeedback.Text = "Enter a valid domain (e.g. example.com).";
            return;
        }
        if (!_config.CustomWebsites.Contains(site, StringComparer.OrdinalIgnoreCase))
        {
            _config.CustomWebsites.Add(site);
            SaveAndSync();
        }
        _txtQuickSite.Clear();
        _lblQuickFeedback.ForeColor = AccentEmerald;
        _lblQuickFeedback.Text = $"Blocked website added: {site}";
    }

    private void QuickAddKeyword()
    {
        string kw = _txtQuickKw.Text.Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(kw))
        {
            _lblQuickFeedback.ForeColor = AccentCrimson;
            _lblQuickFeedback.Text = "Enter a keyword to block.";
            return;
        }
        if (!_config.CustomKeywords.Contains(kw, StringComparer.OrdinalIgnoreCase))
        {
            _config.CustomKeywords.Add(kw);
            SaveAndSync();
        }
        _txtQuickKw.Clear();
        _lblQuickFeedback.ForeColor = AccentEmerald;
        _lblQuickFeedback.Text = $"Blocked keyword added: '{kw}' (enforced in URLs, titles, and search bars)";
    }

    private void UpdateMasterPassword()
    {
        string cur = _txtCurPw.Text;
        string next = _txtNewPw.Text;
        if (string.IsNullOrWhiteSpace(next))
        {
            _lblPwFeedback.ForeColor = AccentCrimson;
            _lblPwFeedback.Text = "New password cannot be empty.";
            return;
        }
        if (!string.IsNullOrWhiteSpace(_config.PasswordHash) && !ContentGuardRules.VerifyPassword(cur, _config.PasswordHash))
        {
            _lblPwFeedback.ForeColor = AccentCrimson;
            _lblPwFeedback.Text = "Current password is incorrect.";
            return;
        }
        _config.PasswordHash = ContentGuardRules.HashPassword(next);
        _config.Save();
        _txtCurPw.Clear();
        _txtNewPw.Clear();
        _btnClearPw.Visible = true;
        _lblPwFeedback.ForeColor = AccentEmerald;
        _lblPwFeedback.Text = "Master password updated.";
    }

    private void ClearMasterPassword()
    {
        if (!VerificationDialogForm.VerifyProtectionChange("Remove Master Password", _config, this))
        {
            return;
        }
        _config.PasswordHash = "";
        _config.Save();
        _txtCurPw.Clear();
        _txtNewPw.Clear();
        _btnClearPw.Visible = false;
        _lblPwFeedback.ForeColor = AccentEmerald;
        _lblPwFeedback.Text = "Master password removed.";
    }

    private void OnSelectUnlockMethod(UnlockMethod target)
    {
        if (_isBindingUi || target == _config.UnlockMethod) return;

        if (target == UnlockMethod.EmailOtp && !_config.GetEmailOtpConfig().IsValid)
        {
            MessageBox.Show(this, "Verify an email address first before selecting Email OTP unlock.",
                BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Information);
            BindConfigToUi();
            return;
        }
        if (target == UnlockMethod.TelegramOtp && !OtpDeliveryClient.GetTelegramConfig(_config).IsValid)
        {
            MessageBox.Show(this, "Connect @SaveGaze_Bot first before selecting Telegram OTP unlock.",
                BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Information);
            BindConfigToUi();
            return;
        }

        // Switching away from an active OTP method or while Uninstall Protection is ON requires passing the current unlock method
        bool requiresCurrentAuth = _config.TamperGuardEnabled || _config.UnlockMethod != UnlockMethod.PasswordAndSentence;
        if (requiresCurrentAuth && !VerificationDialogForm.VerifyProtectionChange("Change Unlock Method", _config, this))
        {
            BindConfigToUi();
            return;
        }

        _config.UnlockMethod = target;
        _config.Save();
        BindConfigToUi();
    }

    private void VerifyAndSaveEmail()
    {
        string nextEmail = _txtOtpEmail.Text.Trim();
        if (!OtpRules.IsValidEmail(nextEmail))
        {
            _lblEmailStatus.ForeColor = AccentCrimson;
            _lblEmailStatus.Text = "Enter a valid email address first.";
            return;
        }

        var current = _config.GetEmailOtpConfig();
        if (current.IsValid && string.Equals(nextEmail, current.RecipientEmail, StringComparison.OrdinalIgnoreCase))
        {
            _lblEmailStatus.ForeColor = AccentEmerald;
            _lblEmailStatus.Text = $"Already verified: {current.MaskedRecipient()}";
            return;
        }

        // Security rule: changing a verified email ALWAYS verifies the current verified email first (even when Uninstall Protection is OFF)
        if (OtpRules.RequiresCurrentEmailVerification(current, nextEmail))
        {
            if (!OtpChallengeForm.VerifyEmailAddress(current.RecipientEmail, "Verify Current Email", isSetup: false, this))
            {
                _lblEmailStatus.ForeColor = AccentCrimson;
                _lblEmailStatus.Text = "Current email verification cancelled or failed. Email unchanged.";
                return;
            }
        }

        if (!OtpChallengeForm.VerifyEmailAddress(nextEmail, "Verify Email Address", isSetup: true, this))
        {
            _lblEmailStatus.ForeColor = AccentCrimson;
            _lblEmailStatus.Text = "New email verification cancelled or failed.";
            return;
        }

        _config.OtpEmail = nextEmail;
        _config.OtpEmailVerified = true;
        _config.Save();
        BindConfigToUi();
    }

    private void RemoveVerifiedEmail()
    {
        var current = _config.GetEmailOtpConfig();
        if (!current.IsValid) return;

        // Security rule: removing a verified email ALWAYS verifies the current verified email first (even when Uninstall Protection is OFF)
        if (!OtpChallengeForm.VerifyEmailAddress(current.RecipientEmail, "Remove Verified Email", isSetup: false, this))
        {
            _lblEmailStatus.ForeColor = AccentCrimson;
            _lblEmailStatus.Text = "Current email verification cancelled or failed. Email kept.";
            return;
        }

        _config.OtpEmail = "";
        _config.OtpEmailVerified = false;
        if (_config.UnlockMethod == UnlockMethod.EmailOtp)
        {
            _config.UnlockMethod = UnlockMethod.PasswordAndSentence;
        }
        _config.Save();
        BindConfigToUi();
    }

    private async Task StartTelegramPairingAsync()
    {
        if (_pairPollTimer != null) return;
        _btnConnectTelegram.Enabled = false;
        _lblTelegramStatus.ForeColor = AccentAmber;
        _lblTelegramStatus.Text = "Requesting pairing link from SaveGaze OTP relay...";

        var (ok, data, err) = await OtpDeliveryClient.StartTelegramPairingAsync();
        if (IsDisposed) return;

        if (!ok || data == null)
        {
            _btnConnectTelegram.Enabled = true;
            _lblTelegramStatus.ForeColor = AccentCrimson;
            _lblTelegramStatus.Text = err;
            return;
        }

        _activePairCode = data.PairCode;
        _pairDeadlineMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + 3L * 60_000L;
        _btnCancelPair.Visible = true;
        _btnDisconnectTelegram.Visible = false;
        _lblTelegramStatus.ForeColor = TextSecondary;
        _lblTelegramStatus.Text = $"Opened @{data.BotUsername} — tap Start in Telegram to finish pairing (waiting up to 3 min)...";

        try
        {
            Process.Start(new ProcessStartInfo { FileName = data.InviteUrl, UseShellExecute = true });
        }
        catch { }

        _pairPollTimer = new System.Windows.Forms.Timer { Interval = 2500 };
        _pairPollTimer.Tick += async (_, _) => await PollTelegramPairingTickAsync();
        _pairPollTimer.Start();
    }

    private async Task PollTelegramPairingTickAsync()
    {
        if (_pairPollInFlight || string.IsNullOrWhiteSpace(_activePairCode)) return;
        if (DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() > _pairDeadlineMs)
        {
            StopTelegramPairing("Telegram pairing timed out. Click 'Connect @SaveGaze_Bot' to try again.");
            return;
        }

        _pairPollInFlight = true;
        try
        {
            var (ok, status, _) = await OtpDeliveryClient.CheckTelegramPairStatusAsync(_activePairCode);
            if (IsDisposed || _pairPollTimer == null) return;
            if (ok && status is { Paired: true })
            {
                _config.TelegramChatId = status.ChatId;
                _config.TelegramPartnerTokenEncrypted = DpapiCrypto.Encrypt(status.PartnerToken);
                _config.TelegramDisplayName = status.DisplayName;
                _config.TelegramUsername = status.Username;
                _config.Save();
                StopTelegramPairing(null);
                BindConfigToUi();
            }
        }
        finally
        {
            _pairPollInFlight = false;
        }
    }

    private void StopTelegramPairing(string? statusMessage)
    {
        if (_pairPollTimer != null)
        {
            _pairPollTimer.Stop();
            _pairPollTimer.Dispose();
            _pairPollTimer = null;
        }
        _activePairCode = "";
        _btnCancelPair.Visible = false;
        _btnConnectTelegram.Enabled = true;
        if (!string.IsNullOrWhiteSpace(statusMessage))
        {
            _lblTelegramStatus.ForeColor = AccentAmber;
            _lblTelegramStatus.Text = statusMessage;
        }
        BindOtpUi();
    }

    private void DisconnectTelegram()
    {
        if ((_config.TamperGuardEnabled || _config.UnlockMethod == UnlockMethod.TelegramOtp) &&
            !VerificationDialogForm.VerifyProtectionChange("Disconnect Telegram OTP", _config, this))
        {
            return;
        }

        _config.TelegramChatId = "";
        _config.TelegramPartnerTokenEncrypted = "";
        _config.TelegramDisplayName = "";
        _config.TelegramUsername = "";
        if (_config.UnlockMethod == UnlockMethod.TelegramOtp)
        {
            _config.UnlockMethod = UnlockMethod.PasswordAndSentence;
        }
        _config.Save();
        BindConfigToUi();
    }

    private async Task CheckUpdatesAsync(bool manual)
    {
        if (manual)
        {
            _btnCheckUpdates.Enabled = false;
            _lblUpdateStatus.Text = "Checking GitHub Releases (pc-v*)...";
        }

        var info = await UpdateChecker.CheckLatestAsync();
        if (manual) _btnCheckUpdates.Enabled = true;

        if (info == null)
        {
            if (manual) _lblUpdateStatus.Text = $"No newer PC release found (current v{BrandConfig.AppVersion}).";
            return;
        }

        bool isNewer = UpdateChecker.IsNewerVersion(info.VersionName, BrandConfig.AppVersion, info.VersionCode, BrandConfig.AppVersionCode);
        if (!isNewer)
        {
            if (manual) _lblUpdateStatus.Text = $"{BrandConfig.DesktopDisplayName} is up to date (v{BrandConfig.AppVersion}).";
            return;
        }

        if (!manual)
        {
            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (_config.RemindMeLaterUntilMs > nowMs ||
                string.Equals(_config.DismissedUpdateVersion, info.VersionName, StringComparison.OrdinalIgnoreCase))
            {
                return;
            }
        }

        _lblUpdateStatus.Text = $"Update available: v{info.VersionName}";
        using var dlg = new UpdateDialogForm(info, _config, ExitForUpdate);
        dlg.ShowDialog(this);
    }

    private bool ConfirmEnableUninstallProtection()
    {
        var result = MessageBox.Show(
            this,
            "Turning ON Uninstall Protection locks SaveGaze PC against uninstallation and tampering.\n\n" +
            "• SaveGaze PC cannot be uninstalled while Uninstall Protection is ON.\n" +
            "• Turning OFF any protection toggle or removing custom timestamps, blocked keywords, websites, apps, or severe titles will require your active unlock method (Master Password + Commitment Challenge, Email OTP, or Telegram OTP).\n" +
            "• In-app and installer updates will still work normally.\n\n" +
            "Are you sure you want to enable Uninstall Protection?",
            "Are you sure?",
            MessageBoxButtons.YesNo,
            MessageBoxIcon.Warning,
            MessageBoxDefaultButton.Button2);
        return result == DialogResult.Yes;
    }

    private void PromptUninstall()
    {
        if (!ContentGuardRules.CanUninstallApp(_config.TamperGuardEnabled))
        {
            MessageBox.Show(
                this,
                $"Uninstall Protection is ON. {BrandConfig.DesktopDisplayName} cannot be uninstalled while Uninstall Protection is active.\n\n" +
                "To uninstall, turn OFF 'Uninstall Protection' first (requires Master Password + Commitment Challenge).",
                "Uninstall Blocked",
                MessageBoxButtons.OK,
                MessageBoxIcon.Warning);
            return;
        }

        var ans = MessageBox.Show(
            this,
            $"Uninstall {BrandConfig.DesktopDisplayName} and remove startup/browser integration?",
            BrandConfig.DesktopDisplayName,
            MessageBoxButtons.YesNo,
            MessageBoxIcon.Question);
        if (ans != DialogResult.Yes) return;

        var (_, log) = InstallerEngine.Uninstall(AppContext.BaseDirectory);
        MessageBox.Show($"{BrandConfig.DesktopDisplayName} protections uninstalled:\n\n{log}",
            BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Information);
        _allowExit = true;
        Application.Exit();
    }

    private static void OpenExtensionFolder()
    {
        string[] candidates =
        [
            Path.Combine(AppContext.BaseDirectory, "extension"),
            Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "..", "extension")),
            @"K:\SaveGaze-PC\extension"
        ];
        string? found = candidates.FirstOrDefault(Directory.Exists);
        if (found != null)
        {
            Process.Start(new ProcessStartInfo { FileName = "explorer.exe", Arguments = $"\"{found}\"", UseShellExecute = true });
        }
    }

    private void OnMainFormClosing(object? sender, FormClosingEventArgs e)
    {
        if (!_allowExit && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            ShowInTaskbar = false;
            return;
        }

        _uiRefreshTimer.Stop();
        _uiRefreshTimer.Dispose();
        if (_pairPollTimer != null)
        {
            _pairPollTimer.Stop();
            _pairPollTimer.Dispose();
            _pairPollTimer = null;
        }
        // Legit exits (update/uninstall/shutdown) release deny DACL and stop watchdog cleanly
        ProcessGuard.PrepareForGracefulExit();
        _guardService.Dispose();
        _scanner?.Dispose();
        _audioMonitor?.Dispose();
        _audioDetector?.Dispose();
        _clipDetector?.Dispose();
        _sceneDetector?.Dispose();
        _genderDetector?.Dispose();
        _nudeDetector?.Dispose();
        if (e.CloseReason != CloseReason.ApplicationExitCall)
        {
            _overlay.Dispose();
        }
        _trayIcon.Visible = false;
        _trayIcon.Dispose();
    }

    // ── Small UI builder helpers ───────────────────────────────────────

    private static void AttachHairlineBorder(Panel p)
    {
        p.Paint += (_, pe) =>
        {
            using var pen = new Pen(BorderHairline, 1f);
            pe.Graphics.DrawRectangle(pen, 0, 0, p.Width - 1, p.Height - 1);
        };
    }

    private static TableLayoutPanel MakeSectionStack(int rowCount)
    {
        var tlp = new TableLayoutPanel
        {
            Dock = DockStyle.Top,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Padding = new Padding(16),
            ColumnCount = 1,
            RowCount = rowCount,
            BackColor = BgCanvas
        };
        tlp.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        return tlp;
    }

    private static Panel MakeSectionCard(int height, bool isLast = false)
    {
        var p = new Panel
        {
            Size = new Size(880, height),
            BackColor = BgCard,
            Margin = new Padding(0, 0, 0, isLast ? 0 : 12)
        };
        AttachHairlineBorder(p);
        return p;
    }

    private static void AddSectionCard(TableLayoutPanel stack, Panel card, int rowIndex, int height)
    {
        stack.RowStyles.Add(new RowStyle(SizeType.Absolute, height + card.Margin.Bottom));
        card.Dock = DockStyle.Fill;
        stack.Controls.Add(card, 0, rowIndex);
    }

    private static TrackBar MakeTrackBar(int min, int max, int tick, int x, int y, int width) =>
        new()
        {
            Minimum = min,
            Maximum = max,
            TickFrequency = tick,
            AutoSize = false,
            BackColor = BgCard,
            Location = new Point(x, y),
            Size = new Size(width, 32)
        };

    private static Panel MakeDockedCard(Padding padding, Padding margin)
    {
        var p = new Panel { Size = new Size(880, 128), Dock = DockStyle.Fill, BackColor = BgCard, Padding = padding, Margin = margin };
        AttachHairlineBorder(p);
        return p;
    }

    private static TextBox MakeTextBox(int x, int y, int width, string placeholder = "") =>
        new()
        {
            Location = new Point(x, y),
            Size = new Size(width, 26),
            BackColor = BgRaised,
            ForeColor = TextPrimary,
            BorderStyle = BorderStyle.FixedSingle,
            PlaceholderText = placeholder
        };

    private static Label MakeTitle(string text, int x, int y) =>
        new() { Text = text, Location = new Point(x, y), AutoSize = true, Font = new Font("Segoe UI", 10f, FontStyle.Bold), ForeColor = TextPrimary };

    private static RadioButton MakeRadio(Control parent, string text, int x, int y)
    {
        var rb = new RadioButton { Text = text, Location = new Point(x, y), AutoSize = true, ForeColor = TextPrimary };
        parent.Controls.Add(rb);
        return rb;
    }

    private (ToggleSwitch Switch, Label Subtitle) MakeSwitchRow(
        Control parent,
        string title,
        string subtitle,
        int x,
        int y,
        int width,
        string challengeTitle,
        Action<bool> setter,
        bool isUninstallProtectionToggle = false,
        Func<bool>? isProtectedOverride = null)
    {
        var row = new Panel
        {
            Location = new Point(x, y),
            Size = new Size(width, 48),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            BackColor = Color.Transparent,
            Cursor = Cursors.Hand
        };

        var lblTitle = new Label
        {
            Text = title,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = TextPrimary,
            Location = new Point(2, 2),
            Size = new Size(width - 66, 20),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            Cursor = Cursors.Hand
        };
        var lblSub = new Label
        {
            Text = subtitle,
            Font = new Font("Segoe UI", 8.2f),
            ForeColor = TextMuted,
            Location = new Point(2, 22),
            Size = new Size(width - 66, 24),
            Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right,
            Cursor = Cursors.Hand
        };
        var sw = new ToggleSwitch
        {
            Location = new Point(width - 54, 11),
            Anchor = AnchorStyles.Top | AnchorStyles.Right
        };

        lblTitle.Click += (_, _) => sw.Toggle();
        lblSub.Click += (_, _) => sw.Toggle();
        row.Click += (_, _) => sw.Toggle();

        sw.CheckedChanged += (_, _) =>
        {
            if (_isBindingUi) return;
            if (isUninstallProtectionToggle && sw.Checked && !ConfirmEnableUninstallProtection())
            {
                _isBindingUi = true;
                sw.Checked = false;
                _isBindingUi = false;
                return;
            }
            bool needsChallenge = isProtectedOverride != null
                ? isProtectedOverride()
                : ContentGuardRules.RequiresProtectionChallenge(_config.TamperGuardEnabled, isUninstallProtectionToggle);
            if (!sw.Checked && needsChallenge && !VerificationDialogForm.VerifyProtectionChange(challengeTitle, _config, this))
            {
                _isBindingUi = true;
                sw.Checked = true;
                _isBindingUi = false;
                return;
            }
            setter(sw.Checked);
        };

        row.Controls.Add(lblTitle);
        row.Controls.Add(lblSub);
        row.Controls.Add(sw);
        parent.Controls.Add(row);
        return (sw, lblSub);
    }

    private static (Label Header, FlowLayoutPanel Chips) BuildChipListCard(
        TableLayoutPanel parent,
        int col,
        int row,
        string baseTitle,
        string placeholder,
        Action<string> onAdd,
        Action<string> onRemove)
    {
        var card = MakeDockedCard(new Padding(12), new Padding(4));
        var lblTitle = new Label { Text = $"{baseTitle} (0)", Dock = DockStyle.Top, Height = 26, Font = new Font("Segoe UI", 9.5f, FontStyle.Bold), ForeColor = TextPrimary };

        var inputRow = new Panel { Dock = DockStyle.Top, Height = 32, Padding = new Padding(0, 0, 0, 4) };
        var txt = new TextBox { Dock = DockStyle.Fill, BackColor = BgRaised, ForeColor = TextPrimary, BorderStyle = BorderStyle.FixedSingle, PlaceholderText = placeholder };
        var btnAdd = MakePrimaryButton("Add", new Size(64, 28));
        btnAdd.Dock = DockStyle.Right;
        btnAdd.Click += (_, _) =>
        {
            if (!string.IsNullOrWhiteSpace(txt.Text))
            {
                onAdd(txt.Text.Trim());
                txt.Clear();
            }
        };
        txt.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter)
            {
                e.SuppressKeyPress = true;
                btnAdd.PerformClick();
            }
        };
        inputRow.Controls.Add(txt);
        inputRow.Controls.Add(btnAdd);

        var flp = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            BackColor = BgCanvas,
            AutoScroll = true,
            WrapContents = true,
            Padding = new Padding(4)
        };

        // Dock.Fill first, then Dock.Top in reverse visual order so lblTitle stays at the very top
        card.Controls.Add(flp);
        card.Controls.Add(inputRow);
        card.Controls.Add(lblTitle);
        parent.Controls.Add(card, col, row);
        return (lblTitle, flp);
    }

    private static Label CreateHealthRow(Panel parent, int y, string label, string initialValue)
    {
        parent.Controls.Add(new Label { Text = label, Location = new Point(16, y), Size = new Size(164, 22), ForeColor = TextMuted });
        var val = new Label { Text = initialValue, Location = new Point(188, y), Size = new Size(680, 22), Font = new Font("Segoe UI", 9.2f, FontStyle.Bold), ForeColor = TextSecondary };
        parent.Controls.Add(val);
        return val;
    }

    private static Button MakePrimaryButton(string text, Size size)
    {
        var b = MakeButton(text, TextPrimary, size);
        b.ForeColor = BgCanvas;
        return b;
    }

    private static Button MakeSecondaryButton(string text, Size size)
    {
        var b = MakeButton(text, BgRaised, size);
        b.ForeColor = TextPrimary;
        b.FlatAppearance.BorderSize = 1;
        b.FlatAppearance.BorderColor = BorderHairline;
        return b;
    }

    private static Button MakeButton(string text, Color bg, Size size)
    {
        var b = new Button
        {
            Text = text,
            BackColor = bg,
            ForeColor = TextPrimary,
            FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            Size = size,
            Cursor = Cursors.Hand
        };
        b.FlatAppearance.BorderSize = 0;
        return b;
    }
}
