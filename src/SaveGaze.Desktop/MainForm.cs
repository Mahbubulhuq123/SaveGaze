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
    public Color OnColor { get; set; } = Color.FromArgb(124, 58, 237);
    public Color OffColor { get; set; } = Color.FromArgb(71, 85, 105);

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
    private ToggleSwitch _tglHeaderMaster = null!;
    private Label _lblHeaderMaster = null!;
    private Label _lblHomeHero = null!;
    private ToggleSwitch _tglHomeMaster = null!;
    private Button _btnQuickFemale = null!;
    private Button _btnQuickMale = null!;
    private Button _btnQuickBoth = null!;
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
    private ToggleSwitch _tglBlurFaces = null!;
    private TrackBar _trkSensitivity = null!;
    private Label _lblSensitivityVal = null!;
    private RadioButton _rbStyleBlack = null!;
    private RadioButton _rbStyleFrosted = null!;
    private RadioButton _rbStyleLight = null!;
    private TrackBar _trkOpacity = null!;
    private Label _lblOpacityVal = null!;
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
    private Label _lblKwHeader = null!;
    private Label _lblSiteHeader = null!;
    private Label _lblAppHeader = null!;
    private FlowLayoutPanel _flpKeywords = null!;
    private FlowLayoutPanel _flpSites = null!;
    private FlowLayoutPanel _flpApps = null!;

    // Security & Updates controls
    private ToggleSwitch _tglSecurityTamper = null!;
    private Label _lblSecurityTamperSub = null!;
    private TextBox _txtCurPw = null!;
    private TextBox _txtNewPw = null!;
    private Button _btnClearPw = null!;
    private Label _lblPwFeedback = null!;
    private TextBox _txtExtId = null!;
    private ToggleSwitch _tglAutoUpdates = null!;
    private Label _lblUpdateStatus = null!;
    private Button _btnCheckUpdates = null!;
    private Button _btnUninstall = null!;

    private static readonly Color BgSlate = Color.FromArgb(15, 23, 42);
    private static readonly Color CardSlate = Color.FromArgb(30, 41, 59);
    private static readonly Color SubCardSlate = Color.FromArgb(24, 34, 53);
    private static readonly Color AccentPurple = Color.FromArgb(124, 58, 237);
    private static readonly Color AccentGreen = Color.FromArgb(34, 197, 94);

    public MainForm(bool startMinimized, bool tamperRestarted = false)
    {
        _config = AppConfig.Load();
        ProcessGuard.Apply(_config.TamperGuardEnabled);
        _overlay = new OverlayManager(this);
        _overlay.SetStyleAndOpacity(_config.BlurStyle, _config.BlurOpacity);

        _exitController = new ContextExitController(() => _config, _overlay);
        _guardService = new WindowGuardService(
            this,
            () => _config,
            cfg => _config = cfg,
            _overlay,
            _exitController);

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
        Application.Exit();
    }

    private bool RunGatedIfProtected(string actionTitle, bool isDisablingUninstallProtection = false)
    {
        if (!ContentGuardRules.RequiresProtectionChallenge(_config.TamperGuardEnabled, isDisablingUninstallProtection))
        {
            return true;
        }
        return VerificationDialogForm.VerifyProtectionChange(actionTitle, _config.PasswordHash, this);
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
        Size = new Size(980, 700);
        MinimumSize = new Size(880, 620);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = BgSlate;
        ForeColor = Color.White;
        Font = new Font("Segoe UI", 9.5f);

        string icoPath = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze.ico");
        if (File.Exists(icoPath))
        {
            try { Icon = new Icon(icoPath); } catch { }
        }

        // Top Header
        var header = new Panel { Dock = DockStyle.Top, Height = 74, BackColor = Color.FromArgb(22, 33, 62) };
        string pngPath = Path.Combine(AppContext.BaseDirectory, "assets", "SaveGaze-128.png");
        if (File.Exists(pngPath))
        {
            try
            {
                header.Controls.Add(new PictureBox
                {
                    Image = Image.FromFile(pngPath),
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
            Font = new Font("Segoe UI", 14f, FontStyle.Bold),
            ForeColor = Color.FromArgb(248, 250, 252),
            Location = new Point(70, 12),
            AutoSize = true
        });
        _lblHeaderStatus = new Label
        {
            Text = BrandConfig.Subtitle,
            Font = new Font("Segoe UI", 8.5f),
            ForeColor = Color.FromArgb(148, 163, 184),
            Location = new Point(72, 40),
            AutoSize = true
        };
        header.Controls.Add(_lblHeaderStatus);

        _lblHeaderMaster = new Label
        {
            Text = "Shield ON",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(74, 222, 128),
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(header.Width - 290, 26),
            Size = new Size(85, 22),
            TextAlign = ContentAlignment.MiddleRight
        };
        header.Controls.Add(_lblHeaderMaster);

        _tglHeaderMaster = new ToggleSwitch
        {
            OnColor = AccentGreen,
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(header.Width - 198, 24)
        };
        _tglHeaderMaster.CheckedChanged += (_, _) =>
        {
            if (_isBindingUi) return;
            SetMasterProtectionFromToggle(_tglHeaderMaster.Checked);
        };
        header.Controls.Add(_tglHeaderMaster);

        var btnLock = MakeButton("5-Min Lockout", Color.FromArgb(225, 29, 72), new Size(122, 34));
        btnLock.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        btnLock.Location = new Point(header.Width - 138, 20);
        btnLock.Click += (_, _) => TriggerManualLockout();
        header.Controls.Add(btnLock);

        Controls.Add(header);

        // Tabs
        var tabs = new TabControl { Dock = DockStyle.Fill, Font = new Font("Segoe UI", 9.5f) };
        var tabHome = new TabPage("Home & Health") { BackColor = BgSlate, AutoScroll = true };
        var tabAi = new TabPage("AI Screen Shield") { BackColor = BgSlate, AutoScroll = true };
        var tabIntimate = new TabPage("Intimate & Audio Guard") { BackColor = BgSlate, AutoScroll = true };
        var tabGuard = new TabPage("Guard & Blocklists") { BackColor = BgSlate, AutoScroll = true };
        var tabSecurity = new TabPage("Security & Updates") { BackColor = BgSlate, AutoScroll = true };

        BuildHomeTab(tabHome);
        BuildAiTab(tabAi);
        BuildIntimateTab(tabIntimate);
        BuildGuardTab(tabGuard);
        BuildSecurityTab(tabSecurity);

        tabs.TabPages.AddRange([tabHome, tabAi, tabIntimate, tabGuard, tabSecurity]);
        Controls.Add(tabs);
        // Dock.Fill must precede Dock.Top in Z-order so header never covers the tab strip.
        tabs.BringToFront();
    }

    private void BuildHomeTab(TabPage page)
    {
        var tlp = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14), RowCount = 3, ColumnCount = 1 };
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 128));
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 170));
        tlp.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

        // 1. Hero status + Mobile-style Master Switch & Gender Quick Chips
        var hero = new Panel { Dock = DockStyle.Fill, BackColor = CardSlate, Padding = new Padding(12), Margin = new Padding(0, 0, 0, 8) };
        _lblHomeHero = new Label
        {
            Text = "Initializing On-Device ONNX Protection...",
            Font = new Font("Segoe UI", 12f, FontStyle.Bold),
            ForeColor = Color.FromArgb(74, 222, 128),
            Location = new Point(14, 10),
            AutoSize = true
        };
        hero.Controls.Add(_lblHomeHero);
        hero.Controls.Add(new Label
        {
            Text = "100% on-device AI screen shield & content guard across Chrome, Brave, Edge, Firefox, VLC, Stremio, Nuvio & Telegram.",
            Font = new Font("Segoe UI", 8.8f),
            ForeColor = Color.FromArgb(203, 213, 225),
            Location = new Point(16, 36),
            Size = new Size(760, 22)
        });

        _tglHomeMaster = new ToggleSwitch
        {
            OnColor = AccentGreen,
            Anchor = AnchorStyles.Top | AnchorStyles.Right,
            Location = new Point(hero.Width - 66, 14)
        };
        _tglHomeMaster.CheckedChanged += (_, _) =>
        {
            if (_isBindingUi) return;
            SetMasterProtectionFromToggle(_tglHomeMaster.Checked);
        };
        hero.Controls.Add(_tglHomeMaster);

        hero.Controls.Add(new Label
        {
            Text = "Blur Target Gender:",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = Color.FromArgb(196, 181, 253),
            Location = new Point(16, 76),
            Size = new Size(140, 24)
        });

        _btnQuickFemale = MakeButton("Female Only", SubCardSlate, new Size(120, 30));
        _btnQuickFemale.Location = new Point(162, 71);
        _btnQuickFemale.Click += (_, _) => SetQuickGender(GenderFilter.FemaleOnly);
        hero.Controls.Add(_btnQuickFemale);

        _btnQuickMale = MakeButton("Male Only", SubCardSlate, new Size(120, 30));
        _btnQuickMale.Location = new Point(290, 71);
        _btnQuickMale.Click += (_, _) => SetQuickGender(GenderFilter.MaleOnly);
        hero.Controls.Add(_btnQuickMale);

        _btnQuickBoth = MakeButton("Both Genders", SubCardSlate, new Size(126, 30));
        _btnQuickBoth.Location = new Point(418, 71);
        _btnQuickBoth.Click += (_, _) => SetQuickGender(GenderFilter.Both);
        hero.Controls.Add(_btnQuickBoth);

        tlp.Controls.Add(hero, 0, 0);

        // 2. Quick Block card
        var quick = new Panel { Dock = DockStyle.Fill, BackColor = SubCardSlate, Padding = new Padding(12), Margin = new Padding(0, 0, 0, 8) };
        quick.Controls.Add(new Label
        {
            Text = "QUICK ADD BLOCKED WEBSITES & KEYWORDS",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(56, 189, 248),
            Location = new Point(14, 8),
            AutoSize = true
        });

        quick.Controls.Add(new Label { Text = "Block Website:", Font = new Font("Segoe UI", 9f, FontStyle.Bold), Location = new Point(14, 38), Size = new Size(115, 22) });
        _txtQuickSite = new TextBox { Location = new Point(135, 35), Size = new Size(340, 26), BackColor = BgSlate, ForeColor = Color.White };
        var btnAddSite = MakeButton("+ Add Website", AccentPurple, new Size(135, 28));
        btnAddSite.Location = new Point(485, 34);
        btnAddSite.Click += (_, _) => QuickAddWebsite();
        _txtQuickSite.KeyDown += (_, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; QuickAddWebsite(); } };
        quick.Controls.Add(_txtQuickSite);
        quick.Controls.Add(btnAddSite);

        quick.Controls.Add(new Label { Text = "Block Keyword:", Font = new Font("Segoe UI", 9f, FontStyle.Bold), Location = new Point(14, 74), Size = new Size(115, 22) });
        _txtQuickKw = new TextBox { Location = new Point(135, 71), Size = new Size(340, 26), BackColor = BgSlate, ForeColor = Color.White };
        var btnAddKw = MakeButton("+ Add Keyword", AccentPurple, new Size(135, 28));
        btnAddKw.Location = new Point(485, 70);
        btnAddKw.Click += (_, _) => QuickAddKeyword();
        _txtQuickKw.KeyDown += (_, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; QuickAddKeyword(); } };
        quick.Controls.Add(_txtQuickKw);
        quick.Controls.Add(btnAddKw);

        _lblQuickFeedback = new Label
        {
            Location = new Point(14, 108),
            Size = new Size(780, 38),
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            ForeColor = Color.FromArgb(74, 222, 128)
        };
        quick.Controls.Add(_lblQuickFeedback);
        tlp.Controls.Add(quick, 0, 1);

        // 3. Protection Health card
        var health = new Panel { Dock = DockStyle.Fill, BackColor = CardSlate, Padding = new Padding(12), AutoScroll = true };
        health.Controls.Add(new Label
        {
            Text = "LIVE PROTECTION HEALTH",
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = Color.FromArgb(148, 163, 184),
            Location = new Point(14, 10),
            AutoSize = true
        });
        _lblHealthAi = CreateHealthRow(health, 36, "ONNX AI Engines:", "Loading best_320s + pordav4x3 + image_safety_xs + mobileclip + yamnet...");
        _lblHealthOverlay = CreateHealthRow(health, 64, "Capture-Excluded Overlay:", "Checking WDA_EXCLUDEFROMCAPTURE...");
        _lblHealthAudio = CreateHealthRow(health, 92, "WASAPI Playback Audio AI:", "Waiting...");
        _lblHealthSkip = CreateHealthRow(health, 120, "Hybrid Timestamp Skip:", "Checking...");
        _lblHealthScan = CreateHealthRow(health, 148, "Last Screen Scan:", "Waiting for first frame...");
        _lblHealthBlocks = CreateHealthRow(health, 176, "Guard Interceptions:", "0 attempts blocked");
        tlp.Controls.Add(health, 0, 2);

        page.Controls.Add(tlp);
    }

    private void BuildAiTab(TabPage page)
    {
        var panel = new Panel { Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(18), BackColor = BgSlate };

        var cardGender = MakeCard(14, 14, 880, 138);
        cardGender.Controls.Add(MakeTitle("Gender Filter (PordaV4x3 + NudeNet Hybrid)", 14, 10));
        _rbGenderFemale = MakeRadio(cardGender, "Female Only — Blur female bodies (plus face if Face Blurring ON)", 16, 40);
        _rbGenderMale = MakeRadio(cardGender, "Male Only — Blur male bodies (plus face if Face Blurring ON)", 16, 68);
        _rbGenderBoth = MakeRadio(cardGender, "Both — Blur semi-nude/nude bodies for both genders", 16, 96);
        _rbGenderFemale.CheckedChanged += (_, _) => SaveAiSettings();
        _rbGenderMale.CheckedChanged += (_, _) => SaveAiSettings();
        _rbGenderBoth.CheckedChanged += (_, _) => SaveAiSettings();
        panel.Controls.Add(cardGender);

        var cardFace = MakeCard(14, 164, 880, 210);
        cardFace.Controls.Add(MakeTitle("Face Blurring & Detection Sensitivity", 14, 10));
        (_tglBlurFaces, _) = MakeSwitchRow(
            cardFace,
            "Face Blurring",
            "When OFF: preserves eyes/upper face while blurring throat/neck up to jawline. Turning OFF checks Uninstall Protection.",
            14, 38, 850,
            "Disable Face Blurring",
            v => { _config.BlurFaces = v; SaveAndSync(); });

        _lblSensitivityVal = new Label { Text = "Sensitivity Threshold: 0.25", Location = new Point(16, 102), Size = new Size(420, 22), ForeColor = Color.FromArgb(196, 181, 253), Font = new Font("Segoe UI", 9.5f, FontStyle.Bold) };
        cardFace.Controls.Add(_lblSensitivityVal);
        _trkSensitivity = new TrackBar { Minimum = 15, Maximum = 45, TickFrequency = 5, Location = new Point(16, 128), Size = new Size(420, 40) };
        _trkSensitivity.Scroll += (_, _) => _lblSensitivityVal.Text = $"Sensitivity Threshold: {_trkSensitivity.Value / 100f:F2} (0.15 = Max Protection, 0.45 = Stricter)";
        _trkSensitivity.MouseUp += (_, _) => OnSensitivityCommitted();
        cardFace.Controls.Add(_trkSensitivity);

        _lblIntervalVal = new Label { Text = "Scan Interval: 320 ms", Location = new Point(470, 102), Size = new Size(360, 22), ForeColor = Color.FromArgb(56, 189, 248), Font = new Font("Segoe UI", 9.5f, FontStyle.Bold) };
        cardFace.Controls.Add(_lblIntervalVal);
        _trkInterval = new TrackBar { Minimum = 200, Maximum = 800, TickFrequency = 100, Location = new Point(470, 128), Size = new Size(360, 40) };
        _trkInterval.Scroll += (_, _) => _lblIntervalVal.Text = $"Scan Interval: {_trkInterval.Value} ms";
        _trkInterval.MouseUp += (_, _) => SaveAiSettings();
        cardFace.Controls.Add(_trkInterval);
        panel.Controls.Add(cardFace);

        var cardStyle = MakeCard(14, 386, 880, 185);
        cardStyle.Controls.Add(MakeTitle("Overlay Blur Style & Opacity", 14, 10));
        _rbStyleBlack = MakeRadio(cardStyle, "Solid Black (HaramBlur style — pitch black opaque)", 16, 40);
        _rbStyleFrosted = MakeRadio(cardStyle, "Dark Frosted Glass (Deep translucent slate with subtle rim)", 16, 68);
        _rbStyleLight = MakeRadio(cardStyle, "Light Censor Card (Clean bright censor block)", 16, 96);
        _rbStyleBlack.CheckedChanged += (_, _) => SaveAiSettings();
        _rbStyleFrosted.CheckedChanged += (_, _) => SaveAiSettings();
        _rbStyleLight.CheckedChanged += (_, _) => SaveAiSettings();

        _lblOpacityVal = new Label { Text = "Blur Opacity: 100%", Location = new Point(490, 40), Size = new Size(340, 22), ForeColor = Color.FromArgb(196, 181, 253), Font = new Font("Segoe UI", 9.5f, FontStyle.Bold) };
        cardStyle.Controls.Add(_lblOpacityVal);
        _trkOpacity = new TrackBar { Minimum = 50, Maximum = 100, TickFrequency = 10, Location = new Point(490, 68), Size = new Size(340, 40) };
        _trkOpacity.Scroll += (_, _) => _lblOpacityVal.Text = $"Blur Opacity: {_trkOpacity.Value}%";
        _trkOpacity.MouseUp += (_, _) => SaveAiSettings();
        cardStyle.Controls.Add(_trkOpacity);
        panel.Controls.Add(cardStyle);

        page.Controls.Add(panel);
    }

    private void BuildIntimateTab(TabPage page)
    {
        var panel = new Panel { Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(18), BackColor = BgSlate };

        var cardIntimate = MakeCard(14, 14, 880, 206);
        cardIntimate.Controls.Add(MakeTitle("Intimate Video, Scene & WASAPI Audio Guard", 14, 10));

        (_tglIntimateGuard, _) = MakeSwitchRow(
            cardIntimate,
            "Auto-Action on Intimate Scenes",
            "Detects kissing, bed scenes, explicit visuals & moaning audio; blurs immediately first, then skips or exits",
            14, 36, 850,
            "Disable Intimate Video Guard",
            v => { _config.IntimateGuardEnabled = v; SaveAndSync(); });

        (_tglIntimateAudio, _) = MakeSwitchRow(
            cardIntimate,
            "System Playback Audio AI (WASAPI + yamnet.onnx)",
            "On-device system audio analysis, strictly visual-first gated so safe daylight dialogue never triggers",
            14, 92, 850,
            "Disable Playback Audio AI",
            v => { _config.IntimateAudioEnabled = v; SaveAndSync(); });

        (_tglAutoMovieAudio, _) = MakeSwitchRow(
            cardIntimate,
            "Auto Audio Guard on Video Players",
            "Automatically monitors playback audio on VLC, Stremio, Nuvio, MPV, Kodi & browser video players",
            14, 148, 850,
            "Disable Auto Video Player Audio",
            v => { _config.AutoMovieAudioEnabled = v; SaveAndSync(); });

        panel.Controls.Add(cardIntimate);

        var cardSkip = MakeCard(14, 232, 880, 290);
        cardSkip.Controls.Add(MakeTitle("Hybrid Community & Custom Timestamp Skip (CleanStream + MediaSession + MCF)", 14, 10));

        (_tglCommunitySkip, _) = MakeSwitchRow(
            cardSkip,
            "Hybrid Timestamp Skip (CleanStream + Custom)",
            "Pre-emptively jumps past verified CleanStream & custom timestamps with zero delay; falls back to on-device AI",
            14, 36, 850,
            "Disable Hybrid Timestamp Skip",
            v => { _config.CommunitySkipEnabled = v; SaveAndSync(); });

        _lblSkipLiveInfo = new Label
        {
            Text = "Windows MediaSession Sync Ready (Chrome, Brave, Edge, Firefox, VLC, Stremio)",
            Location = new Point(16, 94),
            Size = new Size(845, 20),
            ForeColor = Color.FromArgb(56, 189, 248),
            Font = new Font("Segoe UI", 8.8f, FontStyle.Bold)
        };
        cardSkip.Controls.Add(_lblSkipLiveInfo);

        _lblCustomSkipTitle = new Label
        {
            Text = "Custom Movie / Episode Timestamps (0)",
            Location = new Point(16, 120),
            Size = new Size(560, 24),
            ForeColor = Color.White,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold)
        };
        cardSkip.Controls.Add(_lblCustomSkipTitle);

        var btnAddCustomSkip = MakeButton("+ Add Custom Timestamps / MCF", AccentPurple, new Size(250, 30));
        btnAddCustomSkip.Location = new Point(614, 116);
        btnAddCustomSkip.Click += (_, _) => ShowAddCustomTimestampDialog();
        cardSkip.Controls.Add(btnAddCustomSkip);

        _flpCustomSkips = new FlowLayoutPanel
        {
            Location = new Point(16, 152),
            Size = new Size(848, 124),
            BackColor = BgSlate,
            AutoScroll = true,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            Padding = new Padding(6)
        };
        cardSkip.Controls.Add(_flpCustomSkips);
        panel.Controls.Add(cardSkip);

        var cardAction = MakeCard(14, 534, 880, 125);
        cardAction.Controls.Add(MakeTitle("When Intimate Scene Triggers", 14, 10));
        _rbActionSmart = MakeRadio(cardAction, "Smart Context (Reels/Shorts -> Next Reel; Movies/Players/Streaming -> Endless +Skip Forward; Web -> Close Tab)", 16, 42);
        _rbActionBack = MakeRadio(cardAction, "Always Exit Video (Blur First, Pause Playback & Close Tab / Back)", 16, 74);
        _rbActionSmart.CheckedChanged += (_, _) => SaveIntimateSettings();
        _rbActionBack.CheckedChanged += (_, _) => SaveIntimateSettings();
        panel.Controls.Add(cardAction);

        var cardDrm = MakeCard(14, 671, 880, 148);
        cardDrm.Controls.Add(MakeTitle("DRM Streaming Policy (Netflix, Prime Video, Hotstar, Chorki, Hoichoi)", 14, 10));
        _rbDrmWarn = MakeRadio(cardDrm, "Show Warning Notice once per session when DRM streaming may restrict capture", 16, 40);
        _rbDrmBlock = MakeRadio(cardDrm, "Auto-Block DRM Apps & Sites", 16, 70);
        _rbDrmOff = MakeRadio(cardDrm, "Off (Allow silently)", 16, 100);
        _rbDrmWarn.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.WarnOnly);
        _rbDrmBlock.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.AutoBlock);
        _rbDrmOff.CheckedChanged += (_, _) => SaveDrmSetting(DrmAppPolicy.Off);
        panel.Controls.Add(cardDrm);

        page.Controls.Add(panel);
    }

    private void BuildGuardTab(TabPage page)
    {
        var tlp = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14), RowCount = 2, ColumnCount = 1 };
        tlp.RowStyles.Add(new RowStyle(SizeType.Absolute, 248));
        tlp.RowStyles.Add(new RowStyle(SizeType.Percent, 100));

        var togglesCard = new Panel { Dock = DockStyle.Fill, BackColor = CardSlate, Padding = new Padding(12), Margin = new Padding(0, 0, 0, 10) };
        togglesCard.Controls.Add(MakeTitle("Protection Modules & Uninstall Protection (Mobile v4.4 Parity)", 12, 6));

        (_tglWebsiteBlocker, _) = MakeSwitchRow(togglesCard, "Website & Domain Blocker", "Blocks 60+ adult domains & custom sites via DNS/hosts + URL", 12, 34, 430, "Disable Website Blocker", v => { _config.WebsiteBlockerEnabled = v; SaveAndSync(); });
        (_tglKeywordBlocker, _) = MakeSwitchRow(togglesCard, "Keyword & Search Blocker", "Blocks adult & custom words in URLs, titles & search bars", 12, 84, 430, "Disable Keyword Blocker", v => { _config.KeywordBlockerEnabled = v; SaveAndSync(); });
        (_tglAppBlocker, _) = MakeSwitchRow(togglesCard, "Blocked Apps Watchdog (.exe)", "Closes custom blocked desktop apps immediately on launch", 12, 134, 430, "Disable App Blocker", v => { _config.AppBlockerEnabled = v; SaveAndSync(); });
        (_tglBlockIncognito, _) = MakeSwitchRow(togglesCard, "Block Incognito / Private Mode", "Disables Chrome/Brave/Edge/Firefox private windows", 12, 184, 430, "Allow Incognito Mode", v =>
        {
            _config.BlockIncognito = v;
            if (v) InstallerEngine.EnforceIncognitoPolicies();
            else InstallerEngine.RestoreIncognitoPolicies();
            SaveAndSync();
        });

        (_tglCrossBlock, _) = MakeSwitchRow(togglesCard, "5-in-10m Auto-Lockout", "Locks screen 5 min after 5 blocked attempts in 10 min", 462, 34, 430, "Disable Auto-Lockout", v => { _config.CrossBlockLockoutEnabled = v; SaveAndSync(); });
        (_tglSocialBlock, _) = MakeSwitchRow(togglesCard, "Block Social Media Sites", "Also blocks Instagram, Facebook, TikTok, Reddit, X, Telegram", 462, 84, 430, "Unblock Social Sites", v => { _config.BlockSocialDistractions = v; SaveAndSync(); });
        (_tglHostsBlock, _) = MakeSwitchRow(togglesCard, "System Hosts File Blocking", "Enforces OS-level domain blocklist in Windows hosts file", 462, 134, 430, "Disable Hosts Blocking", v => { _config.BlockHostsFile = v; SaveAndSync(); });
        (_tglTamperGuard, _lblTamperGuardSub) = MakeSwitchRow(
            togglesCard,
            "Uninstall Protection",
            GetUninstallProtectionSubtitle(false),
            462, 184, 430,
            "Disable Uninstall Protection",
            SetUninstallProtection,
            isUninstallProtectionToggle: true);

        tlp.Controls.Add(togglesCard, 0, 0);

        var listsPanel = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 3, RowCount = 1 };
        listsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.33f));
        listsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.33f));
        listsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.34f));

        (_lblKwHeader, _flpKeywords) = BuildChipListCard(
            listsPanel, 0, "Custom Blocked Keywords", "Add keyword (e.g. adult word)...",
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
            listsPanel, 1, "Custom Blocked Websites", "Add domain (e.g. example.com)...",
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
            listsPanel, 2, "Blocked Apps (.exe)", "Add app process (e.g. discord)...",
            app =>
            {
                string clean = app.ToLowerInvariant().Replace(".exe", "").Trim();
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
                string raw = app.Replace(".exe", "", StringComparison.OrdinalIgnoreCase);
                if (!RunGatedIfProtected($"Unblock App ({app})")) return;
                _config.CustomApps.RemoveAll(x => string.Equals(x, raw, StringComparison.OrdinalIgnoreCase));
                SaveAndSync();
            });

        tlp.Controls.Add(listsPanel, 0, 1);
        page.Controls.Add(tlp);
    }

    private void BuildSecurityTab(TabPage page)
    {
        var panel = new Panel { Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(18), BackColor = BgSlate };

        // Uninstall Protection Card (synced with Guard tab, matching Mobile SettingsScreen)
        var cardTamper = MakeCard(14, 14, 880, 102);
        cardTamper.Controls.Add(MakeTitle("Uninstall Protection & Settings Tamper Shield", 14, 10));
        (_tglSecurityTamper, _lblSecurityTamperSub) = MakeSwitchRow(
            cardTamper,
            "Uninstall Protection",
            GetUninstallProtectionSubtitle(false),
            14, 38, 850,
            "Disable Uninstall Protection",
            SetUninstallProtection,
            isUninstallProtectionToggle: true);
        panel.Controls.Add(cardTamper);

        // Master Password Card
        var cardPw = MakeCard(14, 128, 880, 168);
        cardPw.Controls.Add(MakeTitle("Master Password Protection", 14, 10));
        cardPw.Controls.Add(new Label { Text = "Current Password:", Location = new Point(16, 48), Size = new Size(135, 22) });
        _txtCurPw = new TextBox { PasswordChar = '*', Location = new Point(155, 45), Size = new Size(220, 25), BackColor = BgSlate, ForeColor = Color.White };
        cardPw.Controls.Add(_txtCurPw);

        cardPw.Controls.Add(new Label { Text = "New Password:", Location = new Point(16, 84), Size = new Size(135, 22) });
        _txtNewPw = new TextBox { PasswordChar = '*', Location = new Point(155, 81), Size = new Size(220, 25), BackColor = BgSlate, ForeColor = Color.White };
        cardPw.Controls.Add(_txtNewPw);

        var btnPw = MakeButton("Set / Update Password", Color.FromArgb(56, 189, 248), new Size(175, 30));
        btnPw.ForeColor = Color.FromArgb(15, 23, 42);
        btnPw.Location = new Point(392, 79);
        btnPw.Click += (_, _) => UpdateMasterPassword();
        cardPw.Controls.Add(btnPw);

        _btnClearPw = MakeButton("Remove Password", Color.FromArgb(51, 65, 85), new Size(155, 30));
        _btnClearPw.Location = new Point(578, 79);
        _btnClearPw.Click += (_, _) => ClearMasterPassword();
        cardPw.Controls.Add(_btnClearPw);

        _lblPwFeedback = new Label { Location = new Point(16, 122), Size = new Size(760, 26), Font = new Font("Segoe UI", 9f, FontStyle.Bold) };
        cardPw.Controls.Add(_lblPwFeedback);
        panel.Controls.Add(cardPw);

        // Browser Extension & Native Host Card
        var cardExt = MakeCard(14, 308, 880, 136);
        cardExt.Controls.Add(MakeTitle("Chrome / Brave / Edge Extension Sync", 14, 10));
        cardExt.Controls.Add(new Label { Text = "Extension ID:", Location = new Point(16, 46), Size = new Size(110, 22) });
        _txtExtId = new TextBox { Location = new Point(130, 43), Size = new Size(340, 25), BackColor = BgSlate, ForeColor = Color.White };
        cardExt.Controls.Add(_txtExtId);

        var btnBindExt = MakeButton("Register Native Host", AccentPurple, new Size(165, 30));
        btnBindExt.Location = new Point(485, 41);
        btnBindExt.Click += (_, _) =>
        {
            _config.ExtensionId = _txtExtId.Text.Trim();
            _config.Save();
            InstallerEngine.RegisterNativeMessagingHost(AppContext.BaseDirectory, _config.ExtensionId);
            MessageBox.Show($"Native Messaging registered for Chrome, Brave & Edge ({BrandConfig.NativeHostName}).",
                BrandConfig.DesktopDisplayName, MessageBoxButtons.OK, MessageBoxIcon.Information);
        };
        cardExt.Controls.Add(btnBindExt);

        var btnOpenExt = MakeButton("Open Extension Folder", Color.FromArgb(51, 65, 85), new Size(175, 30));
        btnOpenExt.Location = new Point(665, 41);
        btnOpenExt.Click += (_, _) => OpenExtensionFolder();
        cardExt.Controls.Add(btnOpenExt);

        cardExt.Controls.Add(new Label
        {
            Text = "Load the SaveGaze extension folder in chrome://extensions or brave://extensions (Developer mode) to sync keywords, websites & timestamps.",
            Location = new Point(16, 84),
            Size = new Size(840, 36),
            ForeColor = Color.FromArgb(148, 163, 184),
            Font = new Font("Segoe UI", 8.5f)
        });
        panel.Controls.Add(cardExt);

        // GitHub Release Auto-Updater + Uninstall Card
        var cardUpd = MakeCard(14, 456, 880, 198);
        cardUpd.Controls.Add(MakeTitle($"App Updates & Uninstall ({BrandConfig.DesktopDisplayName} v{BrandConfig.AppVersion})", 14, 10));

        (_tglAutoUpdates, _) = MakeSwitchRow(
            cardUpd,
            "Auto-Check on App Launch",
            "Automatically check GitHub Releases (pc-v*) when opening SaveGaze. Updates always work seamlessly even when Uninstall Protection is ON.",
            14, 36, 850,
            "Disable Auto-Check Updates",
            v => { _config.AutoCheckUpdates = v; _config.Save(); });

        _btnCheckUpdates = MakeButton("Check for Updates", AccentPurple, new Size(180, 34));
        _btnCheckUpdates.Location = new Point(16, 98);
        _btnCheckUpdates.Click += async (_, _) => await CheckUpdatesAsync(manual: true);
        cardUpd.Controls.Add(_btnCheckUpdates);

        _lblUpdateStatus = new Label
        {
            Text = $"Installed: v{BrandConfig.AppVersion} (Branch: {BrandConfig.PcBranch}) — In-app & installer updates always allowed",
            Location = new Point(210, 106),
            Size = new Size(640, 24),
            ForeColor = Color.FromArgb(148, 163, 184)
        };
        cardUpd.Controls.Add(_lblUpdateStatus);

        _btnUninstall = MakeButton($"Uninstall {BrandConfig.AppName}", Color.FromArgb(225, 29, 72), new Size(340, 36));
        _btnUninstall.Location = new Point(16, 146);
        _btnUninstall.Click += (_, _) => PromptUninstall();
        cardUpd.Controls.Add(_btnUninstall);

        panel.Controls.Add(cardUpd);
        page.Controls.Add(panel);
    }

    // ── Helpers & Lifecycle ────────────────────────────────────────────

    private static string GetUninstallProtectionSubtitle(bool active) =>
        active
            ? "Active: requires challenge to turn OFF toggles or remove timestamps/keywords/websites, and blocks uninstall. Updates stay allowed."
            : "Off: toggles & lists can be turned off or removed freely in 1 click. Turn ON to lock toggles, lists & uninstall.";

    private void SetUninstallProtection(bool enabled)
    {
        _config.TamperGuardEnabled = enabled;
        SaveAndSync();
        ProcessGuard.Apply(enabled);
        BindConfigToUi();
    }

    private void SetQuickGender(GenderFilter filter)
    {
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
            _lblHealthAi.ForeColor = Color.FromArgb(244, 63, 94);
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
            UpdateGenderQuickChips();

            _tglBlurFaces.Checked = _config.BlurFaces;
            _trkSensitivity.Value = Math.Clamp((int)Math.Round(_config.Sensitivity * 100f), 15, 45);
            _lblSensitivityVal.Text = $"Sensitivity Threshold: {_config.Sensitivity:F2} (0.15 = Max Protection, 0.45 = Stricter)";
            _trkInterval.Value = Math.Clamp(_config.ScanIntervalMs, 200, 800);
            _lblIntervalVal.Text = $"Scan Interval: {_config.ScanIntervalMs} ms";
            _rbStyleBlack.Checked = _config.BlurStyle == BlurStyle.SolidBlack;
            _rbStyleFrosted.Checked = _config.BlurStyle == BlurStyle.DarkFrosted;
            _rbStyleLight.Checked = _config.BlurStyle == BlurStyle.LightCensor;
            _trkOpacity.Value = Math.Clamp(_config.BlurOpacity, 50, 100);
            _lblOpacityVal.Text = $"Blur Opacity: {_config.BlurOpacity}%";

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

            _tglTamperGuard.Checked = _config.TamperGuardEnabled;
            _tglSecurityTamper.Checked = _config.TamperGuardEnabled;
            string tamperSub = GetUninstallProtectionSubtitle(_config.TamperGuardEnabled);
            _lblTamperGuardSub.Text = tamperSub;
            _lblSecurityTamperSub.Text = tamperSub;
            _btnUninstall.Text = _config.TamperGuardEnabled
                ? $"Uninstall Blocked (Uninstall Protection ON)"
                : $"Uninstall {BrandConfig.AppName}";
            _btnUninstall.BackColor = _config.TamperGuardEnabled
                ? Color.FromArgb(51, 65, 85)
                : Color.FromArgb(225, 29, 72);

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

    private void UpdateGenderQuickChips()
    {
        _btnQuickFemale.BackColor = _config.GenderFilter == GenderFilter.FemaleOnly ? AccentPurple : SubCardSlate;
        _btnQuickMale.BackColor = _config.GenderFilter == GenderFilter.MaleOnly ? AccentPurple : SubCardSlate;
        _btnQuickBoth.BackColor = _config.GenderFilter == GenderFilter.Both ? AccentPurple : SubCardSlate;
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

        _lblAppHeader.Text = $"Blocked Apps ({_config.CustomApps.Count})";
        PopulateChips(_flpApps, _config.CustomApps.OrderBy(x => x, StringComparer.OrdinalIgnoreCase).Select(a => a + ".exe"),
            app =>
            {
                string raw = app.Replace(".exe", "", StringComparison.OrdinalIgnoreCase);
                if (!RunGatedIfProtected($"Unblock App ({app})")) return;
                _config.CustomApps.RemoveAll(x => string.Equals(x, raw, StringComparison.OrdinalIgnoreCase));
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

            if (_config.CustomSkipEntries.Count == 0)
            {
                _flpCustomSkips.Controls.Add(new Label
                {
                    Text = "No custom entries yet. Click '+ Add Custom Timestamps / MCF' to add exact time ranges (e.g. 35:30-37:10) for unlisted movies or series.",
                    ForeColor = Color.FromArgb(148, 163, 184),
                    Font = new Font("Segoe UI", 8.8f),
                    Size = new Size(810, 42),
                    Margin = new Padding(4, 6, 4, 4)
                });
                return;
            }

            foreach (var entry in _config.CustomSkipEntries)
            {
                var row = new Panel
                {
                    Size = new Size(814, 46),
                    BackColor = SubCardSlate,
                    Margin = new Padding(2, 2, 2, 4)
                };

                row.Controls.Add(new Label
                {
                    Text = entry.DisplayTitle,
                    Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
                    ForeColor = Color.White,
                    Location = new Point(12, 4),
                    Size = new Size(730, 20)
                });

                string segSummary = string.Join(", ", entry.Segments.Select(s =>
                    $"{CommunitySkipRules.FormatMs(s.StartMs)}-{CommunitySkipRules.FormatMs(s.EndMs)}"));
                row.Controls.Add(new Label
                {
                    Text = segSummary,
                    Font = new Font("Segoe UI", 8.5f),
                    ForeColor = Color.FromArgb(56, 189, 248),
                    Location = new Point(12, 24),
                    Size = new Size(730, 18)
                });

                var btnDel = MakeButton("✕", Color.FromArgb(51, 65, 85), new Size(34, 30));
                btnDel.Location = new Point(770, 8);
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
                    ForeColor = Color.FromArgb(148, 163, 184),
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
                    BackColor = SubCardSlate,
                    Height = 28,
                    Margin = new Padding(3),
                    Padding = new Padding(8, 4, 4, 4)
                };
                var lbl = new Label
                {
                    Text = item,
                    AutoSize = true,
                    ForeColor = Color.FromArgb(226, 232, 240),
                    Font = new Font("Segoe UI", 8.8f, FontStyle.Bold),
                    Location = new Point(8, 5)
                };
                chip.Controls.Add(lbl);
                int textW = TextRenderer.MeasureText(item, lbl.Font).Width;
                var btnX = new Button
                {
                    Text = "✕",
                    FlatStyle = FlatStyle.Flat,
                    BackColor = Color.FromArgb(51, 65, 85),
                    ForeColor = Color.FromArgb(248, 113, 113),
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
        _lblHeaderMaster.Text = on ? "Shield ON" : "Paused";
        _lblHeaderMaster.ForeColor = on ? Color.FromArgb(74, 222, 128) : Color.FromArgb(250, 204, 21);
        if (_trayToggleItem != null) _trayToggleItem.Text = on ? "Pause Protection" : "Resume Protection";
        _lblHomeHero.Text = on
            ? $"{BrandConfig.DesktopDisplayName} Protection Active — System-Wide AI Shield Armed"
            : $"{BrandConfig.DesktopDisplayName} Protection Paused — Toggle Switch ON to Resume";
        _lblHomeHero.ForeColor = on ? Color.FromArgb(74, 222, 128) : Color.FromArgb(250, 204, 21);
    }

    private void RefreshHealthLabels()
    {
        ProcessGuard.Apply(_config.TamperGuardEnabled);
        var snap = _scanner?.Health;
        if (snap != null)
        {
            _lblHealthAi.Text = snap.DetectorReady
                ? (snap.ClipActive
                    ? "Ready (best_320s + pordav4x3 + image_safety_xs + mobileclip + yamnet)"
                    : "Ready (best_320s + pordav4x3 + image_safety_xs + yamnet)")
                : "Loading...";
            _lblHealthAi.ForeColor = snap.DetectorReady ? Color.FromArgb(74, 222, 128) : Color.FromArgb(250, 204, 21);
            _lblHealthOverlay.Text = _overlay.IsOverlayActive ? "Active & Capture-Excluded (WDA_EXCLUDEFROMCAPTURE)" : "Active (Layered Window)";
            _lblHealthOverlay.ForeColor = Color.FromArgb(74, 222, 128);
            _lblHealthAudio.Text = snap.AudioStatus;
            _lblHealthAudio.ForeColor = snap.AudioActive ? Color.FromArgb(74, 222, 128) : Color.FromArgb(148, 163, 184);
            string skipText = snap.ActiveSkipMatchInfo
                ?? (_config.CommunitySkipEnabled ? "Ready (CleanStream + Custom MCF + MediaSession)" : "Off");
            _lblHealthSkip.Text = skipText;
            _lblHealthSkip.ForeColor = snap.ActiveSkipMatchInfo != null ? Color.FromArgb(56, 189, 248) : Color.FromArgb(148, 163, 184);
            _lblSkipLiveInfo.Text = snap.ActiveSkipMatchInfo ?? "Windows MediaSession Sync Ready (Chrome, Brave, Edge, Firefox, VLC, Stremio)";
            long ageMs = Math.Max(0, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - snap.LastFrameAtMs);
            _lblHealthScan.Text = snap.LastFrameAtMs == 0 ? "Waiting..." : (ageMs < 2000 ? $"Just now ({snap.ActiveBlurBoxCount} active blur regions)" : $"{ageMs / 1000}s ago");
            _trayStatusItem.Text = _config.ProtectionEnabled ? $"Status: Active ({snap.ActiveBlurBoxCount} blurs)" : "Status: Paused";
        }
        _lblHealthBlocks.Text = $"{_config.TotalBlockedCount} blocked | {_config.CustomKeywords.Count} keywords | {_config.CustomWebsites.Count} sites | {_config.CustomSkipEntries.Count} custom skips";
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

    private void SaveAiSettings()
    {
        if (_isBindingUi) return;
        _config.GenderFilter = _rbGenderFemale.Checked ? GenderFilter.FemaleOnly
            : _rbGenderMale.Checked ? GenderFilter.MaleOnly : GenderFilter.Both;
        _config.BlurStyle = _rbStyleFrosted.Checked ? BlurStyle.DarkFrosted
            : _rbStyleLight.Checked ? BlurStyle.LightCensor : BlurStyle.SolidBlack;
        _config.BlurOpacity = _trkOpacity.Value;
        _config.ScanIntervalMs = _trkInterval.Value;
        UpdateGenderQuickChips();
        SaveAndSync();
    }

    private void OnSensitivityCommitted()
    {
        if (_isBindingUi) return;
        float target = _trkSensitivity.Value / 100f;
        if (target > _config.Sensitivity && !RunGatedIfProtected("Loosen Detection Sensitivity"))
        {
            _isBindingUi = true;
            _trkSensitivity.Value = Math.Clamp((int)Math.Round(_config.Sensitivity * 100f), 15, 45);
            _lblSensitivityVal.Text = $"Sensitivity Threshold: {_config.Sensitivity:F2} (0.15 = Max Protection, 0.45 = Stricter)";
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
            Size = new Size(540, 350),
            StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false,
            MinimizeBox = false,
            BackColor = BgSlate,
            ForeColor = Color.White,
            Font = new Font("Segoe UI", 9.5f)
        };

        dlg.Controls.Add(new Label { Text = "Movie or Series Title (e.g. The Wolverine or The Body S01E06):", Location = new Point(18, 14), Size = new Size(490, 22) });
        var txtTitle = new TextBox { Location = new Point(18, 38), Size = new Size(488, 26), BackColor = CardSlate, ForeColor = Color.White };
        dlg.Controls.Add(txtTitle);

        dlg.Controls.Add(new Label { Text = "Time Ranges or MCF / CleanStream JSON (e.g. 35:30-37:10, 01:14:48-01:15:13):", Location = new Point(18, 74), Size = new Size(490, 22) });
        var txtRanges = new TextBox { Location = new Point(18, 98), Size = new Size(488, 112), Multiline = true, ScrollBars = ScrollBars.Vertical, BackColor = CardSlate, ForeColor = Color.White };
        dlg.Controls.Add(txtRanges);

        var lblParsed = new Label
        {
            Text = "Enter start-end ranges (mm:ss-mm:ss or hh:mm:ss-hh:mm:ss) or paste JSON.",
            Location = new Point(18, 216),
            Size = new Size(488, 24),
            ForeColor = Color.FromArgb(148, 163, 184),
            Font = new Font("Segoe UI", 8.8f, FontStyle.Bold)
        };
        dlg.Controls.Add(lblParsed);

        var btnCancel = MakeButton("Cancel", Color.FromArgb(51, 65, 85), new Size(100, 34));
        btnCancel.Location = new Point(248, 254);
        btnCancel.Click += (_, _) => { dlg.DialogResult = DialogResult.Cancel; dlg.Close(); };
        dlg.Controls.Add(btnCancel);

        var btnSave = MakeButton("Save Timestamps", AccentPurple, new Size(148, 34));
        btnSave.Location = new Point(358, 254);
        btnSave.Enabled = false;

        void RefreshValidation()
        {
            var segs = CommunitySkipRules.ParseCustomTimestampsInput(txtRanges.Text);
            if (segs.Count > 0)
            {
                lblParsed.Text = $"Parsed {segs.Count} segment(s) ready to skip accurately.";
                lblParsed.ForeColor = Color.FromArgb(74, 222, 128);
            }
            else
            {
                lblParsed.Text = "Enter start-end ranges (mm:ss-mm:ss or hh:mm:ss-hh:mm:ss) or paste JSON.";
                lblParsed.ForeColor = Color.FromArgb(148, 163, 184);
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
            _lblQuickFeedback.ForeColor = Color.FromArgb(244, 63, 94);
            _lblQuickFeedback.Text = "Enter a valid domain (e.g. example.com).";
            return;
        }
        if (!_config.CustomWebsites.Contains(site, StringComparer.OrdinalIgnoreCase))
        {
            _config.CustomWebsites.Add(site);
            SaveAndSync();
        }
        _txtQuickSite.Clear();
        _lblQuickFeedback.ForeColor = Color.FromArgb(74, 222, 128);
        _lblQuickFeedback.Text = $"Blocked website added: {site}";
    }

    private void QuickAddKeyword()
    {
        string kw = _txtQuickKw.Text.Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(kw))
        {
            _lblQuickFeedback.ForeColor = Color.FromArgb(244, 63, 94);
            _lblQuickFeedback.Text = "Enter a keyword to block.";
            return;
        }
        if (!_config.CustomKeywords.Contains(kw, StringComparer.OrdinalIgnoreCase))
        {
            _config.CustomKeywords.Add(kw);
            SaveAndSync();
        }
        _txtQuickKw.Clear();
        _lblQuickFeedback.ForeColor = Color.FromArgb(74, 222, 128);
        _lblQuickFeedback.Text = $"Blocked keyword added: '{kw}' (enforced in URLs, titles & live search bars)";
    }

    private void UpdateMasterPassword()
    {
        string cur = _txtCurPw.Text;
        string next = _txtNewPw.Text;
        if (string.IsNullOrWhiteSpace(next))
        {
            _lblPwFeedback.ForeColor = Color.FromArgb(244, 63, 94);
            _lblPwFeedback.Text = "New password cannot be empty.";
            return;
        }
        if (!string.IsNullOrWhiteSpace(_config.PasswordHash) && !ContentGuardRules.VerifyPassword(cur, _config.PasswordHash))
        {
            _lblPwFeedback.ForeColor = Color.FromArgb(244, 63, 94);
            _lblPwFeedback.Text = "Current password is incorrect.";
            return;
        }
        _config.PasswordHash = ContentGuardRules.HashPassword(next);
        _config.Save();
        _txtCurPw.Clear();
        _txtNewPw.Clear();
        _btnClearPw.Visible = true;
        _lblPwFeedback.ForeColor = Color.FromArgb(74, 222, 128);
        _lblPwFeedback.Text = "Master password updated successfully.";
    }

    private void ClearMasterPassword()
    {
        if (!VerificationDialogForm.VerifyProtectionChange("Remove Master Password", _config.PasswordHash, this))
        {
            return;
        }
        _config.PasswordHash = "";
        _config.Save();
        _txtCurPw.Clear();
        _txtNewPw.Clear();
        _btnClearPw.Visible = false;
        _lblPwFeedback.ForeColor = Color.FromArgb(74, 222, 128);
        _lblPwFeedback.Text = "Master password removed.";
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
            "• Turning OFF any protection toggle or removing custom timestamps, blocked keywords, websites, or apps will require your Master Password (if set) + the 40-second Commitment Challenge.\n" +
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
        _overlay.Dispose();
        _trayIcon.Visible = false;
        _trayIcon.Dispose();
    }

    // ── Small UI builder helpers ───────────────────────────────────────

    private static Panel MakeCard(int x, int y, int w, int h) =>
        new() { Location = new Point(x, y), Size = new Size(w, h), BackColor = CardSlate };

    private static Label MakeTitle(string text, int x, int y) =>
        new() { Text = text, Location = new Point(x, y), AutoSize = true, Font = new Font("Segoe UI", 10.5f, FontStyle.Bold), ForeColor = Color.FromArgb(196, 181, 253) };

    private static RadioButton MakeRadio(Control parent, string text, int x, int y)
    {
        var rb = new RadioButton { Text = text, Location = new Point(x, y), AutoSize = true, ForeColor = Color.White };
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
        bool isUninstallProtectionToggle = false)
    {
        var row = new Panel
        {
            Location = new Point(x, y),
            Size = new Size(width, 48),
            BackColor = Color.Transparent,
            Cursor = Cursors.Hand
        };

        var lblTitle = new Label
        {
            Text = title,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            ForeColor = Color.White,
            Location = new Point(2, 2),
            Size = new Size(width - 66, 20),
            Cursor = Cursors.Hand
        };
        var lblSub = new Label
        {
            Text = subtitle,
            Font = new Font("Segoe UI", 8.2f),
            ForeColor = Color.FromArgb(148, 163, 184),
            Location = new Point(2, 22),
            Size = new Size(width - 66, 24),
            Cursor = Cursors.Hand
        };
        var sw = new ToggleSwitch
        {
            Location = new Point(width - 54, 11)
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
            if (!sw.Checked && !RunGatedIfProtected(challengeTitle, isUninstallProtectionToggle))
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
        string baseTitle,
        string placeholder,
        Action<string> onAdd,
        Action<string> onRemove)
    {
        var card = new Panel { Dock = DockStyle.Fill, BackColor = CardSlate, Padding = new Padding(10), Margin = new Padding(5) };
        var lblTitle = new Label { Text = $"{baseTitle} (0)", Dock = DockStyle.Top, Height = 26, Font = new Font("Segoe UI", 9.8f, FontStyle.Bold), ForeColor = Color.White };

        var inputRow = new Panel { Dock = DockStyle.Top, Height = 32, Padding = new Padding(0, 0, 0, 4) };
        var txt = new TextBox { Dock = DockStyle.Fill, BackColor = BgSlate, ForeColor = Color.White, PlaceholderText = placeholder };
        var btnAdd = MakeButton("+ Add", AccentPurple, new Size(64, 28));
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
            BackColor = BgSlate,
            AutoScroll = true,
            WrapContents = true,
            Padding = new Padding(4)
        };

        // Dock.Fill first, then Dock.Top in reverse visual order so lblTitle stays at the very top
        card.Controls.Add(flp);
        card.Controls.Add(inputRow);
        card.Controls.Add(lblTitle);
        parent.Controls.Add(card, col, 0);
        return (lblTitle, flp);
    }

    private static Label CreateHealthRow(Panel parent, int y, string label, string initialValue)
    {
        parent.Controls.Add(new Label { Text = label, Location = new Point(14, y), Size = new Size(210, 22), ForeColor = Color.FromArgb(148, 163, 184) });
        var val = new Label { Text = initialValue, Location = new Point(230, y), Size = new Size(640, 22), Font = new Font("Segoe UI", 9.5f, FontStyle.Bold), ForeColor = Color.FromArgb(74, 222, 128) };
        parent.Controls.Add(val);
        return val;
    }

    private static Button MakeButton(string text, Color bg, Size size)
    {
        var b = new Button
        {
            Text = text,
            BackColor = bg,
            ForeColor = Color.White,
            FlatStyle = FlatStyle.Flat,
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            Size = size,
            Cursor = Cursors.Hand
        };
        b.FlatAppearance.BorderSize = 0;
        return b;
    }
}
