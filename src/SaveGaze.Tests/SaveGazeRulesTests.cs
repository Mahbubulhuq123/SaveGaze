using System.Security.AccessControl;
using System.Security.Principal;
using SaveGaze.Core;
using SaveGaze.Desktop;
using Xunit;

namespace SaveGaze.Tests;

public sealed class SaveGazeRulesTests
{
    [Fact]
    public void HybridGenderFilterCorrectsBiasedMaleFaceAndPreservesUpperFaceWhenFaceBlurOff()
    {
        var personMale = new PersonGenderBox(PersonGender.Male, 0.78f, new BoundingBox(100, 50, 350, 700));
        var wrongFace = new Detection(NudeLabel.FaceFemale, 0.45f, new BoundingBox(170, 70, 280, 190));
        var belly = new Detection(NudeLabel.BellyExposed, 0.60f, new BoundingBox(150, 220, 300, 400));

        var filtered = NudeNetFilterEngine.FilterDetectionsPure(
            [wrongFace, belly], [personMale], GenderFilter.FemaleOnly, blurFaces: true);

        Assert.False(filtered.HasNsfwContent);
        Assert.Empty(filtered.MergedBlurBoxes);
        Assert.Contains(filtered.Faces, f => f.Label == NudeLabel.FaceMale);
        Assert.Single(filtered.ProtectedFaces);
    }

    [Fact]
    public void SemiNudeTriggersWholeBodyBlurAndJawlineProtection()
    {
        var woman = new PersonGenderBox(PersonGender.Female, 0.85f, new BoundingBox(100, 80, 380, 920));
        var face = new Detection(NudeLabel.FaceFemale, 0.88f, new BoundingBox(180, 100, 300, 220));
        var cleavage = new Detection(NudeLabel.FemaleBreastCovered, 0.65f, new BoundingBox(170, 280, 310, 400));

        var bodyOnly = NudeNetFilterEngine.FilterDetectionsPure(
            [face, cleavage], [woman], GenderFilter.FemaleOnly, blurFaces: false);

        Assert.True(bodyOnly.HasNsfwContent);
        Assert.Single(bodyOnly.MergedBlurBoxes);
        var shield = bodyOnly.MergedBlurBoxes[0];
        Assert.True(shield.Y2 >= 900f);
        Assert.InRange(shield.Y1, 186f, 212f);
        Assert.Single(bodyOnly.ProtectedFaces);
        Assert.True(bodyOnly.ProtectedFaces[0].Y2 <= 212f);

        var bodyAndFace = NudeNetFilterEngine.FilterDetectionsPure(
            [face, cleavage], [woman], GenderFilter.FemaleOnly, blurFaces: true);

        Assert.True(bodyAndFace.HasNsfwContent);
        Assert.Single(bodyAndFace.MergedBlurBoxes);
        Assert.True(bodyAndFace.MergedBlurBoxes[0].Y1 <= 85f);
        Assert.Empty(bodyAndFace.ProtectedFaces);
    }

    [Fact]
    public void DecodeYoloHeadExtractsGenderAndBoxCoordinates()
    {
        int gridH = 10, gridW = 17;
        var tensor = Enumerable.Range(0, 21).Select(_ => Enumerable.Repeat(-10f, gridH * gridW).ToArray()).ToArray();
        int idx = 5 * gridW + 8;
        tensor[0][idx] = 0f;
        tensor[1][idx] = 0f;
        tensor[2][idx] = 0f;
        tensor[3][idx] = 0f;
        tensor[4][idx] = 5f;
        tensor[5][idx] = -5f;
        tensor[6][idx] = 5f;

        var decoded = GenderPersonDecoder.DecodeHead(tensor, gridH, gridW, 0, 1f, 1f, 0f, 0f, 544f, 320f, 0.25f);
        Assert.Single(decoded);
        Assert.Equal(PersonGender.Female, decoded[0].Gender);
        Assert.True(decoded[0].Confidence > 0.95f);
        Assert.InRange(decoded[0].Box.Width, 79.5f, 82.5f);
        Assert.InRange(decoded[0].Box.Height, 80.5f, 83.5f);
    }

    [Fact]
    public void IntimateSceneAndAudioRulesMatchAndroidThresholds()
    {
        var f1 = new Detection(NudeLabel.FaceMale, 0.85f, new BoundingBox(260, 380, 500, 650));
        var f2 = new Detection(NudeLabel.FaceFemale, 0.88f, new BoundingBox(490, 390, 730, 660));

        var kissHit = IntimateSceneRules.Evaluate([f1, f2], [], new SceneSafetyScores(0.01f, 0.36f, 0.63f), 0f, null, 1080, 1920);
        Assert.True(kissHit.Triggered);
        Assert.True(kissHit.IsKissOrBedCue);

        var talkingHeads = IntimateSceneRules.Evaluate([f1, f2], [], new SceneSafetyScores(0.01f, 0.06f, 0.93f), 0f, null, 1080, 1920);
        Assert.False(talkingHeads.Triggered);

        Assert.Equal("[moaning]", IntimateCaptionRules.DetectIntimateCaption("Please wait [moaning] now"));
        Assert.Null(IntimateCaptionRules.DetectIntimateCaption("Normal dialogue subtitle."));

        var probs = new float[521];
        probs[AudioIntimateRules.IdxWailMoan] = 0.38f;
        probs[AudioIntimateRules.IdxPant] = 0.22f;
        var moanRes = AudioIntimateRules.ScoreFrame(probs, rms: 0.12f);
        Assert.True(moanRes.Score >= 0.45f);
        Assert.Equal("Moan", moanRes.TopLabel);

        var silentRes = AudioIntimateRules.ScoreFrame(probs, rms: 0.002f);
        Assert.Equal(0f, silentRes.Score);

        var speechProbs = new float[521];
        speechProbs[AudioIntimateRules.IdxSpeech] = 0.85f;
        speechProbs[AudioIntimateRules.IdxBreathing] = 0.12f;
        var speechRes = AudioIntimateRules.ScoreFrame(speechProbs, rms: 0.12f);
        Assert.True(speechRes.DistractorDominant);
        Assert.True(speechRes.Score < 0.25f);
    }

    [Fact]
    public void DesktopContextExitAndContentGuardRulesWorkAccurately()
    {
        var reels = IntimateExitRules.ClassifyDesktopContext("chrome", "YouTube Shorts - Funny", "https://youtube.com/shorts/abc", false);
        Assert.Equal(MediaAppContext.ReelsShort, reels);
        Assert.Equal(ExitActionType.NextReelSwipe, IntimateExitRules.ChooseAction(reels, IntimateActionMode.SmartContext, 0));

        var vlc = IntimateExitRules.ClassifyDesktopContext("vlc", "Movie.mkv - VLC media player", "", true);
        Assert.Equal(MediaAppContext.MovieSeriesPlayer, vlc);
        Assert.Equal(ExitActionType.SkipSceneForward, IntimateExitRules.ChooseAction(vlc, IntimateActionMode.SmartContext, 0));
        Assert.Equal(ExitActionType.SkipSceneForward, IntimateExitRules.ChooseAction(vlc, IntimateActionMode.SmartContext, 5));
        Assert.Equal(ExitActionType.PauseAndBack, IntimateExitRules.ChooseAction(vlc, IntimateActionMode.BackOnly, 0));
        Assert.True(IntimateExitRules.IsSocialFeedBrowse("chrome", "Home - Facebook.com", null, false));
        Assert.False(IntimateExitRules.IsSocialFeedBrowse("chrome", "Reels - Facebook", "https://facebook.com/reel/123", false));

        // Windowed browser streaming sites (MLSBD, MovieBox, NetMirror) & active HTML5 media playback
        Assert.Equal(MediaAppContext.MovieSeriesPlayer, IntimateExitRules.ClassifyDesktopContext("brave", "Watch The Wolverine - MLSBD - Brave", null, false));
        Assert.Equal(MediaAppContext.MovieSeriesPlayer, IntimateExitRules.ClassifyDesktopContext("chrome", "MovieBox - Free Movies - Google Chrome", null, false));
        Assert.Equal(MediaAppContext.MovieSeriesPlayer, IntimateExitRules.ClassifyDesktopContext("msedge", "NetMirror - Watch Online - Edge", null, false));
        Assert.Equal(MediaAppContext.MovieSeriesPlayer, IntimateExitRules.ClassifyDesktopContext("brave", "The Wolverine (2013) - Brave", null, false, hasActiveBrowserMedia: true));
        Assert.Equal(MediaAppContext.BrowserOrGeneral, IntimateExitRules.ClassifyDesktopContext("brave", "The Wolverine (2013) - Brave", null, false, hasActiveBrowserMedia: false));
        Assert.Equal(MediaAppContext.BrowserOrGeneral, IntimateExitRules.ClassifyDesktopContext("brave", "Home - Facebook - Brave", null, false, hasActiveBrowserMedia: true));
        Assert.Equal(MediaAppContext.BrowserOrGeneral, IntimateExitRules.ClassifyDesktopContext("brave", "Spotify - Web Player - Brave", null, false, hasActiveBrowserMedia: true));
        Assert.Equal(MediaAppContext.ReelsShort, IntimateExitRules.ClassifyDesktopContext("chrome", "YouTube Shorts - Funny", "https://youtube.com/shorts/abc", false, hasActiveBrowserMedia: true));

        var active = ContentGuardRules.BuildActiveDomains(["https://www.CustomSite.org/path"]);
        Assert.Equal("pornhub.com", ContentGuardRules.IsDomainBlocked("m.pornhub.com", active));
        Assert.Null(ContentGuardRules.IsDomainBlocked("notpornhub.com", active));

        Assert.False(ContentGuardRules.MatchesWholeWordKeyword("data analyst report", "anal"));
        Assert.True(ContentGuardRules.MatchesWholeWordKeyword("porn", "porn"));
        Assert.True(ContentGuardRules.CheckSearchOrInputText("porn", active, []).Blocked);

        var hash = ContentGuardRules.HashPassword("Secret123");
        Assert.True(ContentGuardRules.VerifyPassword("Secret123", hash));
        Assert.False(ContentGuardRules.VerifyPassword("wrong", hash));
        Assert.True(ContentGuardRules.VerifyPassword("test", ContentGuardRules.HashLegacyUnsalted("test")));

        long baseMs = 1_700_000_000_000L;
        IReadOnlyList<long> ts = [];
        for (int i = 0; i < 4; i++)
        {
            var r = ContentGuardRules.RecordCrossBlockEvent(ts, baseMs + i * 1000L);
            Assert.False(r.TriggeredLockout);
            ts = r.Timestamps;
        }
        var fifth = ContentGuardRules.RecordCrossBlockEvent(ts, baseMs + 5000L);
        Assert.True(fifth.TriggeredLockout);

        // Mobile v4.6 parity: fresh installs default all protection toggles OFF, Uninstall Protection strictly blocks uninstall
        var fresh = new AppConfig();
        Assert.False(fresh.ProtectionEnabled);
        Assert.False(fresh.BlurFaces);
        Assert.False(fresh.IntimateGuardEnabled);
        Assert.False(fresh.IntimateAudioEnabled);
        Assert.False(fresh.AutoMovieAudioEnabled);
        Assert.False(fresh.CommunitySkipEnabled);
        Assert.False(fresh.WebsiteBlockerEnabled);
        Assert.False(fresh.KeywordBlockerEnabled);
        Assert.False(fresh.AppBlockerEnabled);
        Assert.False(fresh.BlockIncognito);
        Assert.False(fresh.CrossBlockLockoutEnabled);
        Assert.False(fresh.BlockSocialDistractions);
        Assert.False(fresh.TamperGuardEnabled);
        Assert.False(fresh.BlockHostsFile);
        Assert.False(fresh.SevereNudityBlockerEnabled);
        Assert.Equal(UnlockMethod.PasswordAndSentence, fresh.UnlockMethod);
        Assert.True(fresh.AutoCheckUpdates);

        Assert.False(ContentGuardRules.RequiresProtectionChallenge(uninstallProtectionEnabled: false));
        Assert.True(ContentGuardRules.RequiresProtectionChallenge(uninstallProtectionEnabled: true));
        Assert.True(ContentGuardRules.RequiresProtectionChallenge(uninstallProtectionEnabled: false, isDisablingUninstallProtection: true));
        Assert.True(ContentGuardRules.RequiresProtectionChallenge(uninstallProtectionEnabled: true, isDisablingUninstallProtection: true));
        Assert.True(ContentGuardRules.CanUninstallApp(uninstallProtectionEnabled: false));
        Assert.False(ContentGuardRules.CanUninstallApp(uninstallProtectionEnabled: true));
        Assert.True(ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess("SaveGaze-Setup-win-x64.exe"));
        Assert.True(ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess("SaveGaze"));
        Assert.False(ContentGuardRules.IsSaveGazeSelfOrUpdaterProcess("chrome"));
        Assert.True(ContentGuardRules.IsWindowsUninstallTamperWindow("mmc", "Task Scheduler"));
        Assert.True(ContentGuardRules.IsWindowsUninstallTamperWindow("systemsettings", "Uninstall SaveGaze"));
        Assert.False(ContentGuardRules.IsWindowsUninstallTamperWindow("SaveGaze-Setup-win-x64", "SaveGaze PC Setup"));

        // Extension tamper guard protects ONLY SaveGaze's own extension, never the general extensions page or other extensions
        Assert.False(ContentGuardRules.IsSaveGazeExtensionPage("brave", "Extensions - Brave", "brave://extensions/"));
        Assert.False(ContentGuardRules.IsSaveGazeExtensionPage("chrome", "Extensions - Google Chrome", "chrome://extensions/"));
        Assert.False(ContentGuardRules.IsSaveGazeExtensionPage("brave", "Extensions - Brave", "brave://extensions/?id=otherextensionid123456"));
        Assert.True(ContentGuardRules.IsSaveGazeExtensionPage("brave", "Extensions - Brave", $"brave://extensions/?id={BrandConfig.DefaultExtensionId}"));
        Assert.True(ContentGuardRules.IsSaveGazeExtensionPage("chrome", "Extensions - Google Chrome", "chrome://extensions/?id=customsavegazeid", "customsavegazeid"));
    }

    [Fact]
    public void UpdateCheckerFiltersPcTagsAndIgnoresAndroidReleases()
    {
        const string json = """
        [
          { "tag_name": "v2.2", "draft": false, "assets": [{ "name": "SaveGaze.apk", "browser_download_url": "https://example.com/SaveGaze.apk", "size": 100 }] },
          { "tag_name": "pc-v1.1.0", "draft": false, "body": "Older PC release", "assets": [{ "name": "SaveGaze-Setup.exe", "browser_download_url": "https://example.com/SaveGaze-Setup-110.exe", "size": 500 }] },
          { "tag_name": "pc-v1.1.5", "draft": false, "body": "Latest PC release", "assets": [{ "name": "SaveGaze-Setup-win-x64.exe", "browser_download_url": "https://example.com/SaveGaze-Setup-115.exe", "size": 600 }] }
        ]
        """;
        var parsed = UpdateChecker.ParsePcReleaseFromGitHubArray(json);
        Assert.NotNull(parsed);
        Assert.Equal("1.1.5", parsed!.VersionName);
        Assert.True(UpdateChecker.IsNewerVersion(parsed.VersionName, "1.1.2"));
        Assert.False(UpdateChecker.IsNewerVersion("1.1.5", "1.1.5"));
    }

    [Fact]
    public void MobileClipScoringVisualAudioGateAndSafePostSkipHoldWorkCleanly()
    {
        var emb = new float[] { 1f, 0f, 0f, 0f };
        var prompts = new[]
        {
            new[] { 0.90f, 0.10f, 0f, 0f }, // positive kiss/intimate
            new[] { 0.20f, 0.98f, 0f, 0f }  // negative normal scene
        };
        var score = MobileClipIntimateRules.Score(emb, prompts, positiveCount: 1);
        Assert.True(score.IntimateProb > 0.85f);
        Assert.True(score.Margin > 0.50f);

        Assert.False(MobileClipIntimateRules.HasVisualContent([2f, 2f, 2f, 2f]));
        Assert.True(MobileClipIntimateRules.HasVisualContent([10f, 80f, 45f, 120f]));

        // Safe CLIP blocks noisy low SwiftFormer scores from looping after a skip
        var f1 = new Detection(NudeLabel.FaceMale, 0.85f, new BoundingBox(260, 380, 500, 650));
        var f2 = new Detection(NudeLabel.FaceFemale, 0.88f, new BoundingBox(490, 390, 730, 660));
        var safePostSkip = IntimateSceneRules.Evaluate(
            [f1, f2], [], new SceneSafetyScores(0.01f, 0.44f, 0.55f), 0f, null, 1920, 1080,
            clipKissProb: 0.30f, clipMargin: -0.02f, hasFreshVisualOverride: true);
        Assert.False(safePostSkip.Triggered);

        // Visual-first audio gate rejects audio triggers on clearly safe daylight scenes
        Assert.False(IntimateSceneRules.IsVisualUnclearForAudio(
            new SceneSafetyScores(0f, 0.05f, 0.95f), hasSemiNude: false, kissOrBedCue: false,
            clipKissProb: 0.15f, clipMargin: -0.02f, hasFreshVisual: true));
        Assert.True(IntimateSceneRules.IsVisualUnclearForAudio(
            new SceneSafetyScores(0f, 0.05f, 0.95f), hasSemiNude: false, kissOrBedCue: false,
            clipKissProb: 0f, clipMargin: -0.20f, hasFreshVisual: true));
    }

    [Fact]
    public void CommunitySkipNormalizationCleanStreamParsingAndCustomConfigRoundTripWork()
    {
        var oppen = CommunitySkipRules.NormalizeTitle("Oppenheimer.2023.1080p.BluRay.x264-GROUP.mkv");
        Assert.Equal("Oppenheimer", oppen.BaseTitle);
        Assert.Equal(2023, oppen.Year);
        Assert.Null(oppen.EpisodeTag);

        var ep = CommunitySkipRules.NormalizeTitle("The.Body.S01E06.720p.WEB-DL");
        Assert.Equal("The Body", ep.BaseTitle);
        Assert.Equal("S01E06", ep.EpisodeTag);
        Assert.Equal("the body|S01E06", CommunitySkipRules.NormalizeKey(ep.BaseTitle, ep.EpisodeTag));

        const string cleanJson = """
        {
          "skips": [
            {"startMs": 1392670, "endMs": 1487800, "category": "nudity", "severity": "high"},
            {"startMs": 2000000, "endMs": 2010000, "category": "violence", "severity": "high"},
            {"startMs": 4488570, "endMs": 4513630, "category": "sex", "severity": "medium"},
            {"startMs": 4514200, "endMs": 4620290, "category": "nudity", "severity": "high"}
          ]
        }
        """;
        var parsed = CommunitySkipRules.ParseCleanStreamSkipsJson(cleanJson);
        Assert.Equal(2, parsed.Count);
        Assert.Equal(4620290L, parsed[1].EndMs);

        var human = CommunitySkipRules.ParseCustomTimestampsInput("35:30-37:10, 01:14:48 -> 01:15:13");
        Assert.Equal(2, human.Count);
        Assert.Equal(2130000L, human[0].StartMs);

        var cfg = new AppConfig();
        Assert.True(cfg.SaveCustomSkipEntry("The Body S01E06", human));
        string tmp = Path.Combine(Path.GetTempPath(), $"sg_test_{Guid.NewGuid():N}.json");
        try
        {
            cfg.Save(tmp);
            var reloaded = AppConfig.Load(tmp);
            Assert.Single(reloaded.CustomSkipEntries);
            Assert.Equal("the body|S01E06", reloaded.CustomSkipEntries[0].Key);
        }
        finally
        {
            if (File.Exists(tmp)) File.Delete(tmp);
        }

        var segs = new List<SkipSegment> { new(60_000L, 95_000L, "nudity") };
        Assert.Null(CommunitySkipRules.FindActiveSkipWindow(58_000L, segs));
        var hit = CommunitySkipRules.FindActiveSkipWindow(59_650L, segs);
        Assert.NotNull(hit);
        Assert.Equal(95_400L, hit!.TargetEndMs);
    }

    [Fact]
    public void ProcessGuardBuildsTerminateDenyDaclAndExitMarkerRoundTrips()
    {
        var baseSd = new RawSecurityDescriptor("D:(A;;GA;;;BA)");
        byte[] orig = new byte[baseSd.BinaryLength];
        baseSd.GetBinaryForm(orig, 0);

        byte[] hardened = ProcessGuard.BuildTerminateDenyDacl(orig);
        var updatedSd = new RawSecurityDescriptor(hardened, 0);
        Assert.NotNull(updatedSd.DiscretionaryAcl);
        Assert.True(updatedSd.DiscretionaryAcl!.Count >= 2);

        var firstAce = Assert.IsType<CommonAce>(updatedSd.DiscretionaryAcl[0]);
        Assert.Equal(AceQualifier.AccessDenied, firstAce.AceQualifier);
        Assert.Equal(0x0001, firstAce.AccessMask);
        Assert.Equal(new SecurityIdentifier(WellKnownSidType.WorldSid, null), firstAce.SecurityIdentifier);

        string? prevDir = Environment.GetEnvironmentVariable("SAVEGAZE_DATA_DIR");
        string tmpDir = Path.Combine(Path.GetTempPath(), $"sg_pg_test_{Guid.NewGuid():N}");
        Directory.CreateDirectory(tmpDir);
        try
        {
            Environment.SetEnvironmentVariable("SAVEGAZE_DATA_DIR", tmpDir);
            Assert.False(File.Exists(ProcessGuard.ExitMarkerPath));
            ProcessGuard.MarkGracefulExit();
            Assert.True(File.Exists(ProcessGuard.ExitMarkerPath));
            ProcessGuard.ClearGracefulExitMarker();
            Assert.False(File.Exists(ProcessGuard.ExitMarkerPath));
        }
        finally
        {
            Environment.SetEnvironmentVariable("SAVEGAZE_DATA_DIR", prevDir);
            if (Directory.Exists(tmpDir)) Directory.Delete(tmpDir, recursive: true);
        }
    }

    private sealed class RgbArraySampler(int width, int height, Func<int, int, (byte R, byte G, byte B)> pixelFn) : ISkinImageSampler
    {
        public int Width { get; } = width;
        public int Height { get; } = height;
        public (byte R, byte G, byte B) GetRgb(int x, int y) => pixelFn(x, y);
    }

    [Fact]
    public void SkinAnalyzerV5DeepSkinContainerBottomLegTracingAndSyntheticRejectionWork()
    {
        // Deep melanin / dim indoor skin accepted; red onion & neutral gray rejected
        Assert.True(SkinAnalyzer.IsHumanSkinPixel(54, 38, 28));
        Assert.False(SkinAnalyzer.IsHumanSkinPixel(160, 40, 45)); // red onion
        Assert.False(SkinAnalyzer.IsHumanSkinPixel(80, 80, 80));  // neutral gray

        // FindMediaContainerBottom requires 3 consecutive uniform UI rows (ignores 1-2 stray rows)
        var uiImg = new RgbArraySampler(200, 300, (x, y) =>
            y is >= 140 and < 146 ? (byte.MinValue, byte.MinValue, byte.MinValue) // only 2 step-3 rows
            : y >= 200 ? ((byte)32, (byte)32, (byte)34) // sustained dark UI footer
            : ((byte)((x * 7 + y * 3) % 180 + 40), (byte)110, (byte)95));
        float bottom = uiImg.FindMediaContainerBottom(100f, new BoundingBox(50, 20, 150, 100));
        Assert.InRange(bottom, 198f, 206f);

        // FindExposedLegExtent traces diagonally extending bare leg skin and stops after 2 miss bands
        var legImg = new RgbArraySampler(300, 400, (x, y) =>
        {
            if (y is >= 100 and < 220 && x is >= 110 and < 210)
            {
                return (195, 145, 120); // warm skin extending right of torso
            }
            return (30, 35, 42);
        });
        var leg = legImg.FindExposedLegExtent(new BoundingBox(80, 20, 170, 100), 380f);
        Assert.NotNull(leg);
        Assert.True(leg!.Value.Bottom >= 210f);
        Assert.True(leg.Value.Right >= 195f);

        // Synthetic / CGI rejection: flat 2D cartoon and noiseless 3D CGI rejected; textured photo kept
        Assert.True(SyntheticImageRules.IsLikelySynthetic(0.80f, 18, 0.20f, 0.10f));
        Assert.True(SyntheticImageRules.IsLikelySynthetic(0.30f, 90, 0.85f, 0.80f));
        Assert.False(SyntheticImageRules.IsLikelySynthetic(0.35f, 110, 0.34f, 0.02f));

        var flatCartoon = new RgbArraySampler(200, 200, (x, y) =>
            x is >= 60 and < 140 && y is >= 60 and < 140 ? ((byte)210, (byte)160, (byte)130) : ((byte)240, (byte)240, (byte)245));
        Assert.True(flatCartoon.IsLikelySyntheticOrAnimation(new BoundingBox(60, 60, 140, 140)));

        var texturedPhoto = new RgbArraySampler(200, 200, (x, y) =>
            ((byte)((x * 37 + y * 17) % 200 + 30), (byte)((x * 13 + y * 29) % 180 + 30), (byte)((x * 53 + y * 11) % 160 + 30)));
        Assert.False(texturedPhoto.IsLikelySyntheticOrAnimation(new BoundingBox(60, 60, 140, 140)));

        // Strong explicit + face bypasses synthetic rejection in NudeNetFilterEngine
        var synthFace = new Detection(NudeLabel.FaceFemale, 0.82f, new BoundingBox(75, 40, 125, 85));
        var synthBreast = new Detection(NudeLabel.FemaleBreastExposed, 0.72f, new BoundingBox(70, 95, 130, 135));
        var bypassRes = NudeNetFilterEngine.FilterDetectionsPure([synthFace, synthBreast], [], GenderFilter.FemaleOnly, false, flatCartoon);
        Assert.True(bypassRes.HasNsfwContent);

        var mildCovered = new Detection(NudeLabel.FemaleBreastCovered, 0.62f, new BoundingBox(70, 95, 130, 135));
        var synthRejected = NudeNetFilterEngine.FilterDetectionsPure([synthFace, mildCovered], [], GenderFilter.FemaleOnly, false, flatCartoon);
        Assert.False(synthRejected.HasNsfwContent);
    }

    [Fact]
    public void PordaCroppedTileNmsAndNudeNetV5RulesBehaveAccurately()
    {
        // Cropped tile box loses NMS to full-frame box due to 0.75x sort weight
        var croppedMale = new PersonGenderBox(PersonGender.Male, 0.72f, new BoundingBox(100, 100, 300, 500), FromCroppedTile: true);
        var fullFemale = new PersonGenderBox(PersonGender.Female, 0.62f, new BoundingBox(105, 105, 295, 495), FromCroppedTile: false);
        var nms = GenderPersonDecoder.ApplyNms([croppedMale, fullFemale]);
        Assert.Single(nms);
        Assert.Equal(PersonGender.Female, nms[0].Gender);

        // GenderFilter.None returns empty immediately
        var fFace = new Detection(NudeLabel.FaceFemale, 0.90f, new BoundingBox(150, 50, 230, 130));
        var fBreast = new Detection(NudeLabel.FemaleBreastExposed, 0.85f, new BoundingBox(140, 180, 240, 260));
        var noneRes = NudeNetFilterEngine.FilterDetectionsPure([fFace, fBreast], [], GenderFilter.None, blurFaces: true);
        Assert.False(noneRes.HasNsfwContent);
        Assert.Empty(noneRes.MergedBlurBoxes);

        // Cross-class face NMS suppresses overlapping lower-confidence phantom face
        var faces = NudeNetFilterEngine.SuppressOverlappingOppositeFaces([
            new Detection(NudeLabel.FaceFemale, 0.85f, new BoundingBox(100, 100, 200, 200)),
            new Detection(NudeLabel.FaceMale, 0.40f, new BoundingBox(102, 102, 198, 198))
        ]);
        Assert.Single(faces);
        Assert.Equal(NudeLabel.FaceFemale, faces[0].Label);

        // Head-cropped pBox still attaches torso below face
        var headOnlyPBox = new PersonGenderBox(PersonGender.Female, 0.80f, new BoundingBox(130, 40, 250, 160));
        var bellyBelow = new Detection(NudeLabel.BellyExposed, 0.65f, new BoundingBox(150, 260, 230, 340));
        var headCropRes = NudeNetFilterEngine.FilterDetectionsPure([fFace, bellyBelow], [headOnlyPBox], GenderFilter.FemaleOnly);
        Assert.True(headCropRes.HasNsfwContent);
        Assert.Single(headCropRes.MergedBlurBoxes);

        // Strong female swimwear overrides noisy male person box
        var noisyMalePBox = new PersonGenderBox(PersonGender.Male, 0.52f, new BoundingBox(100, 40, 300, 600));
        var cov1 = new Detection(NudeLabel.FemaleBreastCovered, 0.65f, new BoundingBox(140, 180, 195, 240));
        var cov2 = new Detection(NudeLabel.FemaleBreastCovered, 0.62f, new BoundingBox(200, 180, 255, 240));
        var swimRes = NudeNetFilterEngine.FilterDetectionsPure([fFace, cov1, cov2], [noisyMalePBox], GenderFilter.FemaleOnly);
        Assert.True(swimRes.HasNsfwContent);

        // Isolated armpit < 0.72 and isolated feet never trigger blur
        var lowArmpit = new Detection(NudeLabel.ArmpitsExposed, 0.55f, new BoundingBox(140, 170, 190, 220));
        Assert.False(NudeNetFilterEngine.FilterDetectionsPure([fFace, lowArmpit], [], GenderFilter.FemaleOnly).HasNsfwContent);
        var feetOnly = new Detection(NudeLabel.FeetExposed, 0.80f, new BoundingBox(140, 500, 240, 560));
        Assert.False(NudeNetFilterEngine.FilterDetectionsPure([fFace, feetOnly], [], GenderFilter.FemaleOnly).HasNsfwContent);
    }

    [Fact]
    public void ProgressiveIntimateSkipAndTwoPersonNudeRulesWork()
    {
        // 6 positive prompts (indices 3 & 5 = explicit naked couple) + 1 negative
        var emb = new float[] { 0f, 1f, 0f, 0f };
        var prompts = new[]
        {
            new[] { 1f, 0f, 0f, 0f },
            new[] { 1f, 0f, 0f, 0f },
            new[] { 1f, 0f, 0f, 0f },
            new[] { 0f, 0.95f, 0f, 0f }, // index 3: naked couple
            new[] { 1f, 0f, 0f, 0f },
            new[] { 0f, 0.80f, 0f, 0f }, // index 5: naked lovers
            new[] { 0f, 0.20f, 0.98f, 0f } // negative
        };
        var score = MobileClipIntimateRules.Score(emb, prompts, positiveCount: 6);
        Assert.True(score.NakedCoupleSim > 0.90f);
        Assert.True(score.NakedCoupleMargin > 0.70f);

        // Progressive skip escalation: 10s -> 10s -> 20s; 2-person fully nude -> 30s immediately
        Assert.Equal(10, IntimateExitRules.ChooseSkipSeconds(0, false));
        Assert.Equal(10, IntimateExitRules.ChooseSkipSeconds(1, false));
        Assert.Equal(20, IntimateExitRules.ChooseSkipSeconds(2, false));
        Assert.Equal(30, IntimateExitRules.ChooseSkipSeconds(0, true));

        // Mixed-gender explicit triggers IsTwoPersonFullyNudeIntimate
        var maleChest = new Detection(NudeLabel.MaleBreastExposed, 0.65f, new BoundingBox(100, 200, 250, 350));
        var femBreast = new Detection(NudeLabel.FemaleBreastExposed, 0.72f, new BoundingBox(260, 210, 410, 360));
        var sig = IntimateSceneRules.Evaluate(
            [maleChest, femBreast], [], new SceneSafetyScores(0f, 0.60f, 0.40f), 0f, null, 1920, 1080);
        Assert.True(sig.Triggered);
        Assert.True(sig.IsTwoPersonFullyNudeIntimate);
        Assert.True(sig.Instant);

        // Single-person explicit without 2-person cues does NOT mark two-person fully nude
        var singleSig = IntimateSceneRules.Evaluate(
            [femBreast], [], new SceneSafetyScores(0f, 0.50f, 0.50f), 0f, null, 1920, 1080);
        Assert.True(singleSig.Triggered);
        Assert.False(singleSig.IsTwoPersonFullyNudeIntimate);
    }

    [Fact]
    public void SevereNudityDominantVoteAndTitleMatchingWork()
    {
        Assert.Equal(52, SevereNudityRules.DefaultSevereNudityTitles.Count);

        const string severeJson = """
        {"parentsGuide":[{"category":"SEXUAL_CONTENT","severityBreakdowns":[
          {"severityLevel":"none","voteCount":12},
          {"severityLevel":"moderate","voteCount":45},
          {"severityLevel":"severe","voteCount":310}
        ]}]}
        """;
        Assert.Equal(NuditySeverity.Severe, SevereNudityRules.ParseParentsGuideNuditySeverity(severeJson));
        Assert.True(NuditySeverity.Severe.IsBlocked());

        const string noneDominantJson = """
        {"parentsGuide":[{"category":"SEXUAL_CONTENT","severityBreakdowns":[
          {"severityLevel":"none","voteCount":120},
          {"severityLevel":"severe","voteCount":80}
        ]}]}
        """;
        Assert.Equal(NuditySeverity.None, SevereNudityRules.ParseParentsGuideNuditySeverity(noneDominantJson));

        const string moderateJson = """
        {"parentsGuide":[{"category":"NUDITY","severityBreakdowns":[
          {"severityLevel":"none","voteCount":5},
          {"severityLevel":"moderate","voteCount":90}
        ]}]}
        """;
        Assert.Equal(NuditySeverity.Moderate, SevereNudityRules.ParseParentsGuideNuditySeverity(moderateJson));
        Assert.False(NuditySeverity.Moderate.IsBlocked());

        const string searchJson = """
        {"titles":[
          {"id":"tt0000001","primaryTitle":"Euphoria","startYear":2017,"rating":{"voteCount":1200}},
          {"id":"tt8772296","primaryTitle":"Euphoria","startYear":2019,"rating":{"voteCount":250000}}
        ]}
        """;
        var cands = SevereNudityRules.ParseTiffaraSearchCandidates(searchJson);
        Assert.Equal("tt8772296", SevereNudityRules.MatchBestTiffaraCandidate("Euphoria", null, cands)?.Id);
        Assert.Equal("tt0000001", SevereNudityRules.MatchBestTiffaraCandidate("Euphoria", 2017, cands)?.Id);

        var active = SevereNudityRules.BuildActiveSevereTitles([]);
        // Multi-word matches anywhere; single-word matches only in media context; IMDb ID matches anywhere
        Assert.NotNull(SevereNudityRules.MatchesBlockedSevereTitle("Watch Game of Thrones online", active, isMediaContext: false));
        Assert.Null(SevereNudityRules.MatchesBlockedSevereTitle("Reading about euphoria in psychology", active, isMediaContext: false));
        Assert.NotNull(SevereNudityRules.MatchesBlockedSevereTitle("Euphoria S01E01 - VLC", active, isMediaContext: true));
        Assert.NotNull(SevereNudityRules.MatchesBlockedSevereTitle("https://www.imdb.com/title/tt0944947/", active, isMediaContext: false));
    }

    [Fact]
    public void OtpRulesRelayPayloadAndWindowsDpapiRoundTripWork()
    {
        string code = OtpRules.GenerateOtpCode();
        Assert.Equal(6, code.Length);
        Assert.True(code.All(char.IsDigit));

        long t0 = 1_700_000_000_000L;
        var session = OtpRules.CreateSession(code, t0);
        Assert.False(OtpRules.CanResend(session, t0 + 10_000));
        Assert.Equal(20, OtpRules.ResendCooldownRemainingSec(session, t0 + 10_000));
        Assert.True(OtpRules.CanResend(session, t0 + 30_000));

        // 4 bad tries -> Invalid; 5th bad try -> TooManyAttempts
        var cur = session;
        for (int i = 0; i < 4; i++)
        {
            var (r, next) = OtpRules.Verify("000000", cur, t0 + 5_000);
            Assert.Equal(OtpVerifyResult.Invalid, r);
            cur = next!;
        }
        var (lockedRes, _) = OtpRules.Verify("000000", cur, t0 + 5_000);
        Assert.Equal(OtpVerifyResult.TooManyAttempts, lockedRes);

        // Fresh session: valid within 5 min, expired after 5 min
        var s2 = OtpRules.CreateSession("123456", t0);
        Assert.Equal(OtpVerifyResult.Valid, OtpRules.Verify("123456", s2, t0 + 60_000).Result);
        Assert.Equal(OtpVerifyResult.Expired, OtpRules.Verify("123456", s2, t0 + OtpRules.OtpTtlMs + 1).Result);

        // Verified email change & removal always require current-email OTP
        var verifiedEmail = new EmailOtpConfig("user@example.com", Verified: true);
        Assert.True(OtpRules.RequiresCurrentEmailVerification(verifiedEmail, "other@example.com"));
        Assert.True(OtpRules.RequiresCurrentEmailVerification(verifiedEmail, ""));
        Assert.False(OtpRules.RequiresCurrentEmailVerification(verifiedEmail, "USER@example.com"));

        // Telegram config & relay JSON contract
        var validTg = new TelegramOtpConfig("123456789", "payloadpart12345678.signaturepart123456", "Alice", "alice");
        Assert.True(validTg.IsValid);
        Assert.False(new TelegramOtpConfig("abc", validTg.PartnerToken).IsValid);

        string json = OtpRules.BuildRelayOtpSendJson("telegram", "approval_otp", "uninstall", "654321", "123456789", validTg.PartnerToken);
        Assert.Contains("\"provider\":\"telegram\"", json);
        Assert.Contains("\"kind\":\"approval_otp\"", json);
        Assert.Contains("\"target\":\"123456789\"", json);
        Assert.Contains("\"partnerToken\":", json);

        // Windows DPAPI round-trip
        string enc = DpapiCrypto.Encrypt(validTg.PartnerToken);
        Assert.StartsWith("dpapi1:", enc);
        Assert.NotEqual(validTg.PartnerToken, enc);
        Assert.Equal(validTg.PartnerToken, DpapiCrypto.Decrypt(enc));
        Assert.Equal("", DpapiCrypto.Decrypt("dpapi1:not_valid_base64!!!"));
    }
}
