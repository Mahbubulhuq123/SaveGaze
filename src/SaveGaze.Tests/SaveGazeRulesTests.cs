using System.IO.Pipes;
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

        // Mixed-gender explicit with 2 separate people triggers IsTwoPersonFullyNudeIntimate (v5.4+ requires genuine 2-person / identity evidence)
        var malePerson = new PersonGenderBox(PersonGender.Male, 0.82f, new BoundingBox(60, 80, 260, 620), OppositeConfidence: 0.04f);
        var femalePerson = new PersonGenderBox(PersonGender.Female, 0.85f, new BoundingBox(250, 90, 460, 640), OppositeConfidence: 0.04f);
        var maleChest = new Detection(NudeLabel.MaleBreastExposed, 0.65f, new BoundingBox(100, 200, 240, 350));
        var femBreast = new Detection(NudeLabel.FemaleBreastExposed, 0.72f, new BoundingBox(270, 210, 410, 360));
        var sig = IntimateSceneRules.Evaluate(
            [maleChest, femBreast], [malePerson, femalePerson], new SceneSafetyScores(0f, 0.60f, 0.40f), 0f, null, 1920, 1080);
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

    // ── SaveGaze Android v5.4 - v5.11 Ported Test Suites ───────────────────

    [Fact]
    public void SplitHeadTorsoAndTightShirtMuscularMaleRespectAllGenderFilters()
    {
        // Case 1: Split head-only male + headless FEMALE-mislabeled torso (v5.5)
        var headMale = new PersonGenderBox(PersonGender.Male, 0.72f, new BoundingBox(380, 120, 560, 310), OppositeConfidence: 0.04f);
        var mislabeledTorso = new PersonGenderBox(PersonGender.Female, 0.56f, new BoundingBox(320, 300, 640, 820), OppositeConfidence: 0.09f);
        var maleFace = new Detection(NudeLabel.FaceMale, 0.62f, new BoundingBox(410, 145, 530, 290));
        var bareChest = new Detection(NudeLabel.MaleBreastExposed, 0.58f, new BoundingBox(370, 360, 590, 520));
        var belly = new Detection(NudeLabel.BellyExposed, 0.54f, new BoundingBox(390, 530, 570, 690));

        var femOnly = NudeNetFilterEngine.FilterDetectionsPure(
            [maleFace, bareChest, belly], [headMale, mislabeledTorso], GenderFilter.FemaleOnly, blurFaces: false);
        Assert.False(femOnly.HasNsfwContent);
        Assert.Empty(femOnly.MergedBlurBoxes);

        var maleOnly = NudeNetFilterEngine.FilterDetectionsPure(
            [maleFace, bareChest, belly], [headMale, mislabeledTorso], GenderFilter.MaleOnly, blurFaces: false);
        Assert.True(maleOnly.HasNsfwContent);
        Assert.Single(maleOnly.MergedBlurBoxes);

        var both = NudeNetFilterEngine.FilterDetectionsPure(
            [maleFace, bareChest, belly], [headMale, mislabeledTorso], GenderFilter.Both, blurFaces: false);
        Assert.True(both.HasNsfwContent);
        Assert.Single(both.MergedBlurBoxes);

        // Case 2: Tight-shirt muscular male (Porda MALE 0.90 / opp 0.06 + biased FACE_FEMALE + dual FEMALE_BREAST_COVERED 0.72)
        // Stays clear in FemaleOnly & Both (v5.6), and blurs neck-to-ankle in MaleOnly (v5.16 full male body blur)
        var muscularMan = new PersonGenderBox(PersonGender.Male, 0.90f, new BoundingBox(300, 120, 680, 960), OppositeConfidence: 0.06f);
        var biasedFace = new Detection(NudeLabel.FaceFemale, 0.42f, new BoundingBox(420, 150, 560, 300));
        var pecLeft = new Detection(NudeLabel.FemaleBreastCovered, 0.72f, new BoundingBox(360, 360, 480, 490));
        var pecRight = new Detection(NudeLabel.FemaleBreastCovered, 0.72f, new BoundingBox(490, 360, 610, 490));

        foreach (var gf in new[] { GenderFilter.FemaleOnly, GenderFilter.Both })
        {
            var res = NudeNetFilterEngine.FilterDetectionsPure(
                [biasedFace, pecLeft, pecRight], [muscularMan], gf, blurFaces: false);
            Assert.False(res.HasNsfwContent, $"Expected 0 blur for tight-shirt muscular male in {gf}");
            Assert.Empty(res.MergedBlurBoxes);
        }
        var muscularMaleOnly = NudeNetFilterEngine.FilterDetectionsPure(
            [biasedFace, pecLeft, pecRight], [muscularMan], GenderFilter.MaleOnly, blurFaces: false);
        Assert.True(muscularMaleOnly.HasNsfwContent);
        Assert.Single(muscularMaleOnly.MergedBlurBoxes);

        // Case 3: All male semi-nude & full-nude labels blur in MaleOnly & Both, stay clear in FemaleOnly (v5.4)
        var semiAndFullMaleLabels = new[]
        {
            NudeLabel.MaleBreastExposed,
            NudeLabel.BellyExposed,
            NudeLabel.ButtocksCovered,
            NudeLabel.ArmpitsExposed,
            NudeLabel.MaleGenitaliaExposed,
            NudeLabel.ButtocksExposed,
            NudeLabel.AnusExposed
        };
        var clearMan = new PersonGenderBox(PersonGender.Male, 0.85f, new BoundingBox(300, 100, 650, 980), OppositeConfidence: 0.04f);
        var clearMaleFace = new Detection(NudeLabel.FaceMale, 0.76f, new BoundingBox(410, 120, 540, 260));
        foreach (var lbl in semiAndFullMaleLabels)
        {
            var det = new Detection(lbl, 0.78f, new BoundingBox(380, 380, 560, 540));
            Assert.False(NudeNetFilterEngine.FilterDetectionsPure([clearMaleFace, det], [clearMan], GenderFilter.FemaleOnly, blurFaces: false).HasNsfwContent);
            Assert.True(NudeNetFilterEngine.FilterDetectionsPure([clearMaleFace, det], [clearMan], GenderFilter.MaleOnly, blurFaces: false).HasNsfwContent, $"Expected blur in MaleOnly for {lbl}");
            Assert.True(NudeNetFilterEngine.FilterDetectionsPure([clearMaleFace, det], [clearMan], GenderFilter.Both, blurFaces: false).HasNsfwContent, $"Expected blur in Both for {lbl}");
        }
    }

    [Fact]
    public void CrowdedGroupPhotosNeverBleedOntoFlankingOrMiddleMen()
    {
        // Scenario A: Woman flanked by Center Man + cropped-tile Right Man (v5.7 / v5.8)
        var woman = new PersonGenderBox(PersonGender.Female, 0.84f, new BoundingBox(60, 260, 320, 980), OppositeConfidence: 0.04f);
        var centerMan = new PersonGenderBox(PersonGender.Male, 0.86f, new BoundingBox(350, 240, 640, 980), OppositeConfidence: 0.05f);
        var rightCroppedMan = new PersonGenderBox(PersonGender.Male, 0.319f, new BoundingBox(670, 250, 950, 980), OppositeConfidence: 0.071f, FromCroppedTile: true);

        var womanFace = new Detection(NudeLabel.FaceFemale, 0.80f, new BoundingBox(130, 290, 250, 420));
        var womanChest = new Detection(NudeLabel.FemaleBreastCovered, 0.68f, new BoundingBox(120, 460, 260, 590));
        var centerManFace = new Detection(NudeLabel.FaceMale, 0.74f, new BoundingBox(430, 270, 550, 400));
        var rightBiasedFace = new Detection(NudeLabel.FaceFemale, 0.35f, new BoundingBox(750, 280, 870, 410));

        var resA = NudeNetFilterEngine.FilterDetectionsPure(
            [womanFace, womanChest, centerManFace, rightBiasedFace],
            [woman, centerMan, rightCroppedMan],
            GenderFilter.FemaleOnly,
            blurFaces: false);

        Assert.Single(resA.MergedBlurBoxes);
        Assert.True(resA.MergedBlurBoxes[0].X2 <= centerMan.Box.CenterX, $"Blur bled onto center man: X2={resA.MergedBlurBoxes[0].X2}");
        Assert.Contains(resA.Faces, f => f.Box.CenterX > 700f && f.Label == NudeLabel.FaceMale);

        // Scenario B: Two women separated by Middle Man (M 0.782 / opp 0.063 / FromCroppedTile=true + biased FACE_FEMALE) (v5.9)
        var leftWoman = new PersonGenderBox(PersonGender.Female, 0.82f, new BoundingBox(40, 260, 300, 960), OppositeConfidence: 0.05f);
        var middleMan = new PersonGenderBox(PersonGender.Male, 0.782f, new BoundingBox(290, 240, 560, 960), OppositeConfidence: 0.063f, FromCroppedTile: true);
        var rightWoman = new PersonGenderBox(PersonGender.Female, 0.80f, new BoundingBox(550, 260, 810, 960), OppositeConfidence: 0.05f);
        var farRightMan = new PersonGenderBox(PersonGender.Male, 0.85f, new BoundingBox(805, 250, 1050, 960), OppositeConfidence: 0.04f);

        var lwFace = new Detection(NudeLabel.FaceFemale, 0.80f, new BoundingBox(110, 290, 220, 410));
        var lwChest = new Detection(NudeLabel.FemaleBreastCovered, 0.66f, new BoundingBox(115, 450, 275, 570));
        var mmBiasedFace = new Detection(NudeLabel.FaceFemale, 0.36f, new BoundingBox(370, 270, 480, 390));
        var rwFace = new Detection(NudeLabel.FaceFemale, 0.78f, new BoundingBox(625, 290, 735, 410));
        var rwChest = new Detection(NudeLabel.FemaleBreastCovered, 0.64f, new BoundingBox(580, 450, 740, 570));
        var frmFace = new Detection(NudeLabel.FaceMale, 0.72f, new BoundingBox(875, 280, 985, 400));

        var resB = NudeNetFilterEngine.FilterDetectionsPure(
            [lwFace, lwChest, mmBiasedFace, rwFace, rwChest, frmFace],
            [leftWoman, middleMan, rightWoman, farRightMan],
            GenderFilter.FemaleOnly,
            blurFaces: false);

        Assert.Equal(2, resB.MergedBlurBoxes.Count);
        var sorted = resB.MergedBlurBoxes.OrderBy(b => b.CenterX).ToList();
        Assert.True(sorted[0].X2 <= middleMan.Box.CenterX, "Left woman box must not cross middle man");
        Assert.True(sorted[1].X1 >= middleMan.Box.CenterX, "Right woman box must not cross middle man");
        Assert.Contains(resB.Faces, f => f.Box.CenterX > 850f && f.Label == NudeLabel.FaceMale);
    }

    [Fact]
    public void SevenPortraitCollageZoomCropBlursOnlyBottomRightSemiNudeWomanAboveFooter()
    {
        // 1080x2400 immersive collage: 3 men, 3 modest women, 1 semi-nude bottom-right woman (F 0.308 / opp 0.001) (v5.11)
        var persons = new List<PersonGenderBox>
        {
            new(PersonGender.Male, 0.78f, new BoundingBox(40, 280, 290, 720), OppositeConfidence: 0.03f),
            new(PersonGender.Female, 0.75f, new BoundingBox(380, 280, 640, 720), OppositeConfidence: 0.04f),
            new(PersonGender.Male, 0.76f, new BoundingBox(740, 280, 1000, 720), OppositeConfidence: 0.03f),
            new(PersonGender.Female, 0.74f, new BoundingBox(40, 820, 290, 1260), OppositeConfidence: 0.04f),
            new(PersonGender.Male, 0.77f, new BoundingBox(380, 820, 640, 1260), OppositeConfidence: 0.03f),
            new(PersonGender.Female, 0.73f, new BoundingBox(740, 820, 1000, 1260), OppositeConfidence: 0.04f),
            new(PersonGender.Female, 0.308f, new BoundingBox(740, 1320, 990, 1660), OppositeConfidence: 0.001f)
        };

        var zoomRegions = BlurTrackerRules.SelectCollageZoomRegions(persons, [], GenderFilter.FemaleOnly, 1080f, 2400f);
        Assert.Equal(4, zoomRegions.Count); // All 4 small female portraits selected (conf >= 0.25 & > 2x opp)

        var bottomRightFace = new Detection(NudeLabel.FaceFemale, 0.62f, new BoundingBox(810, 1345, 920, 1455));
        var zoomCropChest = new Detection(NudeLabel.FemaleBreastCovered, 0.424f, new BoundingBox(805, 1480, 930, 1585));

        var filtered = NudeNetFilterEngine.FilterDetectionsPure(
            [bottomRightFace, zoomCropChest], persons, GenderFilter.FemaleOnly, blurFaces: false);

        Assert.Single(filtered.MergedBlurBoxes);
        var box = filtered.MergedBlurBoxes[0];
        Assert.True(box.X1 >= 680f, $"Box should stay on bottom-right woman, got X1={box.X1}");
        Assert.True(box.Y2 <= 1760f, $"Waist-up bottom cap must prevent footer bleed, got Y2={box.Y2}");
    }

    [Fact]
    public void Synthetic3dOutstretchedArmRejectedRealFaceKeptAndShirtlessMaleNeverTriggersIntimate()
    {
        // Two-tone grey/white 3D CGI studio backdrop (no real face -> rejected; with real face >= 0.45 -> NOT rejected)
        Assert.True(SyntheticImageRules.IsLikelySynthetic(
            insideUniqueColors: 210,
            insideFlatRatio: 0.15f,
            outerDominantBgRatio: 0.30f,
            outerZeroDiffRatio: 0.40f,
            sideZeroDiffRatio: 0.88f,
            sideTop2BinRatio: 0.85f,
            sideUniqueColors: 8,
            hasConfidentRealFace: false));

        Assert.False(SyntheticImageRules.IsLikelySynthetic(
            insideUniqueColors: 210,
            insideFlatRatio: 0.15f,
            outerDominantBgRatio: 0.90f,
            outerZeroDiffRatio: 0.92f,
            sideZeroDiffRatio: 0.90f,
            sideTop2BinRatio: 0.90f,
            sideUniqueColors: 6,
            hasConfidentRealFace: true));

        // Frame-level outstretched-arm 3D CGI mannequin sampler:
        // Subject at x=[420..580], noisy outstretched arms in [340..420] & [580..660], clean two-tone studio wall+floor in far strips
        var cgiSampler = new SyntheticStudioSampler(1000, 1000);
        var subjectBox = new BoundingBox(420, 200, 580, 760);
        Assert.True(cgiSampler.IsLikelySyntheticOrAnimation(subjectBox, hasConfidentRealFace: false));
        Assert.False(cgiSampler.IsLikelySyntheticOrAnimation(subjectBox, hasConfidentRealFace: true));

        // Solo shirtless male dual-labeled MALE_BREAST_EXPOSED + FEMALE_BREAST_EXPOSED + SwiftFormer nsfw=0.88 -> triggered = false (v5.4)
        var manBox = new PersonGenderBox(PersonGender.Male, 0.84f, new BoundingBox(300, 120, 700, 960), OppositeConfidence: 0.04f);
        var manFace = new Detection(NudeLabel.FaceMale, 0.72f, new BoundingBox(430, 140, 570, 280));
        var maleChest = new Detection(NudeLabel.MaleBreastExposed, 0.64f, new BoundingBox(370, 350, 620, 500));
        var hallucinatedFemBreast = new Detection(NudeLabel.FemaleBreastExposed, 0.58f, new BoundingBox(385, 360, 605, 495));

        var intimate = IntimateSceneRules.Evaluate(
            detections: [manFace, maleChest, hallucinatedFemBreast],
            personBoxes: [manBox],
            sceneSafety: new SceneSafetyScores(Nsfl: 0.01f, Nsfw: 0.88f, Sfw: 0.11f),
            audioScore: 0f,
            audioLabel: "",
            screenW: 1000,
            screenH: 1000,
            sensitivity: 0.25f);
        Assert.False(intimate.Triggered);
        Assert.False(intimate.IsTwoPersonFullyNudeIntimate);

        // Media-context gating: utility app returns false; browser / VLC return true
        Assert.False(IntimateExitRules.ShouldEvaluateDesktopIntimateExit("notepad", MediaAppContext.BrowserOrGeneral, isFullscreenWindow: false, hasActiveMedia: false));
        Assert.True(IntimateExitRules.ShouldEvaluateDesktopIntimateExit("vlc", MediaAppContext.MovieSeriesPlayer, isFullscreenWindow: false, hasActiveMedia: true));
        Assert.True(IntimateExitRules.ShouldEvaluateDesktopIntimateExit("brave", MediaAppContext.BrowserOrGeneral, isFullscreenWindow: false, hasActiveMedia: false));
    }

    [Fact]
    public void LetterboxedGallerySceneCutCleanHoldAndInlineScrollFilterWork()
    {
        // 196-pixel signature: 45% dark gallery chrome (rgb 16,16,16 <= 26) unchanged, 55% photo pixels completely changed -> IsSceneCut = true
        var sig1 = new int[196];
        var sig2 = new int[196];
        int darkCount = 88; // ~45%
        for (int i = 0; i < 196; i++)
        {
            if (i < darkCount)
            {
                sig1[i] = (16 << 16) | (16 << 8) | 16;
                sig2[i] = sig1[i];
            }
            else
            {
                sig1[i] = (200 << 16) | (140 << 8) | 110;
                sig2[i] = (40 << 16) | (110 << 8) | 220;
            }
        }
        var change = BlurTrackerRules.AnalyzeScreenChange(sig1, sig2);
        Assert.True(change.IsSceneCut);
        Assert.False(change.IsStatic);

        // Clean capture static stale box expires after 350ms; scene cut drops unmatched immediately
        var tracked = new List<TrackedBoxState> { new(new BoundingBox(100, 100, 300, 500), lastSeenMs: 1000L) };
        var keptAt200 = BlurTrackerRules.UpdateTrackedBoxes(
            tracked, [], [], [], [], 0, 0, 1920, 1080,
            nowMs: 1200L, isStaticScreen: true, isSceneCut: false, didScroll: false, isCleanCapture: true);
        Assert.Single(keptAt200);

        var droppedAt1400 = BlurTrackerRules.UpdateTrackedBoxes(
            tracked, [], [], [], [], 0, 0, 1920, 1080,
            nowMs: 1400L, isStaticScreen: true, isSceneCut: false, didScroll: false, isCleanCapture: true);
        Assert.Empty(droppedAt1400);

        var trackedCut = new List<TrackedBoxState> { new(new BoundingBox(100, 100, 300, 500), lastSeenMs: 1000L) };
        var droppedOnCut = BlurTrackerRules.UpdateTrackedBoxes(
            trackedCut, [new BoundingBox(700, 100, 900, 500)], [], [], [], 0, 0, 1920, 1080,
            nowMs: 1050L, isStaticScreen: false, isSceneCut: true, didScroll: false, isCleanCapture: true);
        Assert.Single(droppedOnCut);
        Assert.Equal(700f, droppedOnCut[0].X1);

        // Inline marquee/ticker scroll (96px tall or <=20px micro-scroll) ignored; fullscreen horizontal swipe allowed (v5.10)
        Assert.True(BlurTrackerRules.ShouldIgnoreInlineScroll("HorizontalScrollView", sourceHeightPx: 96, screenHeightPx: 1080, scrollDeltaX: 60, scrollDeltaY: 0));
        Assert.True(BlurTrackerRules.ShouldIgnoreInlineScroll("RecyclerView", sourceHeightPx: 900, screenHeightPx: 1080, scrollDeltaX: 10, scrollDeltaY: 12));
        Assert.False(BlurTrackerRules.ShouldIgnoreInlineScroll("ViewPager2", sourceHeightPx: 1000, screenHeightPx: 1080, scrollDeltaX: 400, scrollDeltaY: 0, fromIndex: 0, toIndex: 1));
    }

    [Fact]
    public void ProcessGuardDaclAddAndRemoveRoundTripPreservesAllowedAces()
    {
        var userSid = new SecurityIdentifier(WellKnownSidType.BuiltinUsersSid, null);
        var worldSid = new SecurityIdentifier(WellKnownSidType.WorldSid, null);
        var origDacl = new RawAcl(2, 1);
        origDacl.InsertAce(0, new CommonAce(AceFlags.None, AceQualifier.AccessAllowed, 0x001FFFFF, userSid, false, null));
        var origSd = new RawSecurityDescriptor(ControlFlags.DiscretionaryAclPresent, null, null, null, origDacl);
        var origBytes = new byte[origSd.BinaryLength];
        origSd.GetBinaryForm(origBytes, 0);

        byte[] deniedBytes = ProcessGuard.BuildTerminateDenyDacl(origBytes);
        var deniedSd = new RawSecurityDescriptor(deniedBytes, 0);
        Assert.NotNull(deniedSd.DiscretionaryAcl);
        Assert.Equal(2, deniedSd.DiscretionaryAcl!.Count);
        var firstAce = Assert.IsType<CommonAce>(deniedSd.DiscretionaryAcl[0]);
        Assert.Equal(AceQualifier.AccessDenied, firstAce.AceQualifier);
        Assert.Equal(0x0001, firstAce.AccessMask);
        Assert.Equal(worldSid, firstAce.SecurityIdentifier);

        byte[] restoredBytes = ProcessGuard.RemoveTerminateDenyDacl(deniedBytes);
        var restoredSd = new RawSecurityDescriptor(restoredBytes, 0);
        Assert.NotNull(restoredSd.DiscretionaryAcl);
        Assert.Single(restoredSd.DiscretionaryAcl!);
        var remaining = Assert.IsType<CommonAce>(restoredSd.DiscretionaryAcl[0]);
        Assert.Equal(AceQualifier.AccessAllowed, remaining.AceQualifier);
        Assert.Equal(userSid, remaining.SecurityIdentifier);
    }

    [Fact]
    public void ExposureFacialHairAndPortraitLetterboxRulesMatchV522()
    {
        // Facial-hair flip thresholds: mustache+beard triggers, dark collar without mustache stays false
        Assert.True(ExposureAndFacialHairRules.HasLikelyMaleFacialHair(0.55f, mustacheHairRatio: 0.18f, beardHairRatio: 0.15f));
        Assert.True(ExposureAndFacialHairRules.HasLikelyMaleFacialHair(0.70f, mustacheHairRatio: 0.12f, beardHairRatio: 0.30f));
        Assert.False(ExposureAndFacialHairRules.HasLikelyMaleFacialHair(0.55f, mustacheHairRatio: 0.02f, beardHairRatio: 0.35f));
        Assert.False(ExposureAndFacialHairRules.HasLikelyMaleFacialHair(0.80f, mustacheHairRatio: 0.25f, beardHairRatio: 0.40f));

        // Neck-to-ankle exposure thresholds
        Assert.True(ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(0.25f, 0.38f, 0.18f, 0.05f, 0.00f));
        Assert.True(ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(0.24f, 0.52f, 0.05f, 0.00f, 0.00f));
        Assert.True(ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(0.05f, 0.05f, 0.00f, 0.36f, 0.00f));
        Assert.True(ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(0.05f, 0.05f, 0.00f, 0.00f, 0.20f));
        Assert.False(ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(0.25f, 0.30f, 0.10f, 0.20f, 0.10f));

        // Synthetic sampler: warm skin face + exposed V-neck skin triggers HasExposedFemaleNeckToAnkle
        var skinSampler = new SolidRegionSampler(
            width: 600, height: 1000,
            defaultRgb: (30, 35, 42),
            regions:
            [
                (new BoundingBox(220, 100, 340, 220), (218, 168, 138)), // warm face skin
                (new BoundingBox(245, 228, 315, 360), (214, 164, 134))  // contiguous neck + V-neck skin
            ]);
        Assert.True(skinSampler.HasExposedFemaleNeckToAnkle(
            new BoundingBox(220, 100, 340, 220),
            new BoundingBox(150, 90, 410, 750),
            []));

        // Synthetic sampler: male mustache + beard under warm cheeks flips FACE_FEMALE -> FACE_MALE
        var beardSampler = new SolidRegionSampler(
            width: 400, height: 400,
            defaultRgb: (215, 165, 135),
            regions:
            [
                (new BoundingBox(120, 155, 280, 196), (48, 42, 38)), // dark mustache
                (new BoundingBox(115, 190, 285, 240), (45, 40, 36))  // dark beard
            ]);
        Assert.True(beardSampler.HasLikelyMaleFacialHair(new BoundingBox(100, 100, 220, 220), faceConfidence: 0.55f));

        // Portrait letterboxed video detector (dark top & bottom bars, bright center video)
        var letterboxSampler = new SolidRegionSampler(
            width: 540, height: 1080,
            defaultRgb: (12, 12, 14),
            regions: [(new BoundingBox(0, 280, 540, 760), (190, 145, 120))]);
        Assert.True(letterboxSampler.IsPortraitLetterboxed());

        var fullPortraitSampler = new SolidRegionSampler(
            width: 540, height: 1080,
            defaultRgb: (180, 140, 115),
            regions: []);
        Assert.False(fullPortraitSampler.IsPortraitLetterboxed());
    }

    [Fact]
    public void SuppressContainedSameGenderFacesAndTileSeamClippingWork()
    {
        // Sheared top-tile half-face (>= 65% contained) dropped in favor of fuller face even with slightly higher score
        var shearedHalf = new Detection(NudeLabel.FaceFemale, 0.78f, new BoundingBox(200, 100, 300, 160));
        var fullFace = new Detection(NudeLabel.FaceFemale, 0.70f, new BoundingBox(195, 100, 305, 225));
        var deduped = NudeNetFilterEngine.SuppressContainedSameGenderFaces([shearedHalf, fullFace]);
        Assert.Single(deduped);
        Assert.Equal(fullFace.Box, deduped[0].Box);

        // Two distinct side-by-side faces both survive
        var leftFace = new Detection(NudeLabel.FaceFemale, 0.82f, new BoundingBox(100, 100, 200, 220));
        var rightFace = new Detection(NudeLabel.FaceFemale, 0.79f, new BoundingBox(320, 100, 420, 220));
        Assert.Equal(2, NudeNetFilterEngine.SuppressContainedSameGenderFaces([leftFace, rightFace]).Count);

        // Seam-sheared box inside partner tile overlap band dropped; genuine box outside overlap band kept
        var seamSheared = new BoundingBox(200, 480, 340, 575);
        Assert.True(NudeNetFilterEngine.IsTileSeamClipped(
            seamSheared, tileX: 0, tileY: 0, tileW: 600, tileH: 580, fullW: 600, fullH: 1000,
            overlapMinY: 420, overlapMaxY: 580));

        var genuineBox = new BoundingBox(200, 180, 340, 320);
        Assert.False(NudeNetFilterEngine.IsTileSeamClipped(
            genuineBox, tileX: 0, tileY: 0, tileW: 600, tileH: 580, fullW: 600, fullH: 1000,
            overlapMinY: 420, overlapMaxY: 580));
    }

    [Fact]
    public void BellyFloorHeadlessMascotLongHairedMaleAndMaleOnlyBodyBlurWork()
    {
        // BELLY_EXPOSED at max sensitivity 0.15: 0.22 conf shirt hallucination rejected by PostProcessScaled & FilterDetectionsPure
        var rawOut = Enumerable.Range(0, 4 + NudeNetFilterEngine.NumClasses)
            .Select(_ => new float[NudeNetFilterEngine.NumPredictions])
            .ToArray();
        rawOut[0][0] = 160f;
        rawOut[1][0] = 160f;
        rawOut[2][0] = 80f;
        rawOut[3][0] = 80f;
        rawOut[4 + (int)NudeLabel.BellyExposed][0] = 0.22f;
        var post = NudeNetFilterEngine.PostProcessScaled(rawOut, 1f, 1f, 0f, 0f, confidenceThreshold: 0.15f);
        Assert.Empty(post);

        var woman = new PersonGenderBox(PersonGender.Female, 0.85f, new BoundingBox(100, 80, 380, 900));
        var lowBelly = new Detection(NudeLabel.BellyExposed, 0.22f, new BoundingBox(170, 380, 300, 480));
        var bellyFiltered = NudeNetFilterEngine.FilterDetectionsPure([lowBelly], [woman], GenderFilter.FemaleOnly, blurFaces: false);
        Assert.Empty(bellyFiltered.MergedBlurBoxes);

        // Headless dressed mascot/prop with single weak FEMALE_BREAST_COVERED (0.45 < 0.60) rejected in FemaleOnly
        var mascotPerson = new PersonGenderBox(PersonGender.Female, 0.68f, new BoundingBox(200, 150, 450, 720), OppositeConfidence: 0.05f);
        var weakCovered = new Detection(NudeLabel.FemaleBreastCovered, 0.45f, new BoundingBox(260, 300, 390, 410));
        var mascotFiltered = NudeNetFilterEngine.FilterDetectionsPure([weakCovered], [mascotPerson], GenderFilter.FemaleOnly, blurFaces: false);
        Assert.Empty(mascotFiltered.MergedBlurBoxes);

        // Long-haired male with FACE_MALE (0.32) + misclassified strong Porda FEMALE (0.84) stays clear in FemaleOnly
        var misclassifiedFemaleBox = new PersonGenderBox(PersonGender.Female, 0.84f, new BoundingBox(200, 100, 500, 900), OppositeConfidence: 0.04f);
        var maleFace = new Detection(NudeLabel.FaceMale, 0.32f, new BoundingBox(290, 130, 410, 260));
        var shirtCue = new Detection(NudeLabel.FemaleBreastCovered, 0.50f, new BoundingBox(270, 330, 420, 440));
        var longHairFiltered = NudeNetFilterEngine.FilterDetectionsPure([maleFace, shirtCue], [misclassifiedFemaleBox], GenderFilter.FemaleOnly, blurFaces: false);
        Assert.Empty(longHairFiltered.MergedBlurBoxes);

        // MaleOnly blurs confirmed male body neck-to-ankle even without exposed anatomy, while keeping female clear
        var dressedMan = new PersonGenderBox(PersonGender.Male, 0.78f, new BoundingBox(100, 100, 360, 860), OppositeConfidence: 0.04f);
        var dressedManFace = new Detection(NudeLabel.FaceMale, 0.80f, new BoundingBox(175, 120, 285, 240));
        var dressedWoman = new PersonGenderBox(PersonGender.Female, 0.82f, new BoundingBox(520, 100, 780, 860), OppositeConfidence: 0.04f);
        var dressedWomanFace = new Detection(NudeLabel.FaceFemale, 0.85f, new BoundingBox(595, 120, 705, 240));
        var maleOnly = NudeNetFilterEngine.FilterDetectionsPure(
            [dressedManFace, dressedWomanFace], [dressedMan, dressedWoman], GenderFilter.MaleOnly, blurFaces: false);
        Assert.Single(maleOnly.MergedBlurBoxes);
        Assert.True(maleOnly.MergedBlurBoxes[0].X2 < 520f);
    }

    [Fact]
    public void TinyPipInsetAndFlatSeamSliversDoNotTruncateFullLengthPortrait()
    {
        // Standing full-length woman (face width 120px) + tiny circular PiP male inset face (< 45% width = 44px, high conf 0.79) below her
        var bgSampler = new SolidRegionSampler(1080, 1920, defaultRgb: (90, 95, 102), regions: []);
        var womanBox = new PersonGenderBox(PersonGender.Female, 0.90f, new BoundingBox(300, 140, 720, 1500), OppositeConfidence: 0.02f);
        var womanFace = new Detection(NudeLabel.FaceFemale, 0.88f, new BoundingBox(450, 180, 570, 310));
        var cleavage = new Detection(NudeLabel.FemaleBreastExposed, 0.75f, new BoundingBox(430, 440, 590, 580));
        var tinyPipMaleFace = new Detection(NudeLabel.FaceMale, 0.79f, new BoundingBox(490, 860, 534, 904));
        // Flat cropped-tile male seam sliver (height < width * 0.55) directly below must also be ignored
        var flatSliver = new PersonGenderBox(PersonGender.Male, 0.62f, new BoundingBox(350, 920, 650, 1020), OppositeConfidence: 0.05f, FromCroppedTile: true);

        var filtered = NudeNetFilterEngine.FilterDetectionsPure(
            [womanFace, cleavage, tinyPipMaleFace],
            [womanBox, flatSliver],
            GenderFilter.FemaleOnly,
            blurFaces: false,
            frame: bgSampler);

        Assert.Single(filtered.MergedBlurBoxes);
        Assert.True(filtered.MergedBlurBoxes[0].Y2 >= 1200f, $"Expected full-length reach past tiny PiP inset, got Y2={filtered.MergedBlurBoxes[0].Y2}");
    }

    [Fact]
    public void SceneCutDropsStaleTrackedBoxesImmediatelyInBothCaptureModes()
    {
        // Non-clean fallback capture with empty candidates on scene cut clears immediately
        var trackedFallbackEmpty = new List<TrackedBoxState> { new(new BoundingBox(100, 100, 300, 500), lastSeenMs: 1000L) };
        var resEmpty = BlurTrackerRules.UpdateTrackedBoxes(
            trackedFallbackEmpty, [], [], [], [], 0, 0, 1920, 1080,
            nowMs: 1050L, isStaticScreen: false, isSceneCut: true, didScroll: false, isCleanCapture: false);
        Assert.Empty(resEmpty);

        // Non-clean fallback capture with new candidate on scene cut drops unmatched old box immediately
        var trackedFallbackNew = new List<TrackedBoxState> { new(new BoundingBox(100, 100, 300, 500), lastSeenMs: 1000L) };
        var resNew = BlurTrackerRules.UpdateTrackedBoxes(
            trackedFallbackNew, [new BoundingBox(800, 120, 1050, 620)], [], [], [], 0, 0, 1920, 1080,
            nowMs: 1050L, isStaticScreen: false, isSceneCut: true, didScroll: false, isCleanCapture: false);
        Assert.Single(resNew);
        Assert.Equal(800f, resNew[0].X1);
    }

    [Fact]
    public void RefinedBlurLockRulesAndBlockedSoftwareDisplayNameMatchingWork()
    {
        // v5.22 blur lock rules: Sensitivity always free; radius < 5 and opacity < 50 gated iff tamper && filter != None
        Assert.False(ContentGuardRules.RequiresChallengeForSensitivityChange());

        Assert.False(ContentGuardRules.IsBlurProtectionActive(tamperEnabled: false, GenderFilter.FemaleOnly));
        Assert.False(ContentGuardRules.IsBlurProtectionActive(tamperEnabled: true, GenderFilter.None));
        Assert.True(ContentGuardRules.IsBlurProtectionActive(tamperEnabled: true, GenderFilter.FemaleOnly));
        Assert.True(ContentGuardRules.IsBlurProtectionActive(tamperEnabled: true, GenderFilter.MaleOnly));
        Assert.True(ContentGuardRules.IsBlurProtectionActive(tamperEnabled: true, GenderFilter.Both));

        Assert.True(ContentGuardRules.RequiresChallengeForBlurRadiusChange(true, GenderFilter.FemaleOnly, 4));
        Assert.False(ContentGuardRules.RequiresChallengeForBlurRadiusChange(true, GenderFilter.FemaleOnly, 5));
        Assert.False(ContentGuardRules.RequiresChallengeForBlurRadiusChange(true, GenderFilter.None, 0));
        Assert.False(ContentGuardRules.RequiresChallengeForBlurRadiusChange(false, GenderFilter.Both, 0));

        Assert.True(ContentGuardRules.RequiresChallengeForOpacityChange(true, GenderFilter.Both, 49));
        Assert.True(ContentGuardRules.RequiresChallengeForOpacityChange(true, GenderFilter.Both, 25));
        Assert.False(ContentGuardRules.RequiresChallengeForOpacityChange(true, GenderFilter.Both, 50));
        Assert.False(ContentGuardRules.RequiresChallengeForOpacityChange(true, GenderFilter.None, 10));
        Assert.False(ContentGuardRules.RequiresChallengeForOpacityChange(false, GenderFilter.FemaleOnly, 10));

        // Blocked Apps/Softwares display-name matching
        Assert.Equal("VLC media player", ContentGuardRules.NormalizeBlockedSoftwareEntry("  VLC   media player  "));
        Assert.Equal("discord", ContentGuardRules.NormalizeBlockedSoftwareEntry("discord.exe"));

        Assert.True(ContentGuardRules.MatchesBlockedSoftware("VLC media player", "vlc", "Movie.mkv - VLC media player", "VLC media player", "VLC media player"));
        Assert.True(ContentGuardRules.MatchesBlockedSoftware("Telegram Desktop", "Telegram", "Telegram (3)", "Telegram Desktop", "Telegram Desktop"));
        Assert.True(ContentGuardRules.MatchesBlockedSoftware("Google Chrome", "chrome", "New Tab - Google Chrome", "Google Chrome", "Google Chrome"));
        Assert.True(ContentGuardRules.MatchesBlockedSoftware("discord.exe", "Discord", "Discord", "Discord", "Discord"));
        Assert.True(ContentGuardRules.MatchesBlockedSoftware("WhatsApp", "ApplicationFrameHost", "WhatsApp"));

        // Browser tab title mentioning a blocked app must NOT kill the browser
        Assert.False(ContentGuardRules.MatchesBlockedSoftware("Discord", "chrome", "Discord - Google Chrome", "Google Chrome", "Google Chrome"));
        // SaveGaze self and Windows critical system processes must NEVER be matched
        Assert.False(ContentGuardRules.MatchesBlockedSoftware("SaveGaze PC", "SaveGaze", "SaveGaze PC", "SaveGaze", "SaveGaze"));
        Assert.False(ContentGuardRules.MatchesBlockedSoftware("Windows Explorer", "explorer", "Windows Explorer", "Windows Explorer", "Microsoft Windows"));
        Assert.False(ContentGuardRules.MatchesBlockedSoftware("svchost", "svchost", "", "Host Process for Windows Services", "Microsoft Windows"));
    }

    [Fact]
    public void StandaloneWebImageBlursHeadlessCleavageThumbnailWhileDesktopRejectsMascot()
    {
        // Headless 175x135 cleavage crop (0 faces, photographic warm-skin texture, FemaleBreastCovered 0.45f)
        var skinSampler = new TexturedSkinSampler(width: 175, height: 135);
        var coveredChest = new Detection(NudeLabel.FemaleBreastCovered, 0.45f, new BoundingBox(35, 30, 140, 115));

        // Ensure sampler represents a real photo (not flagged synthetic)
        Assert.False(skinSampler.IsLikelySyntheticOrAnimation(coveredChest.Box, hasConfidentRealFace: false));

        // Desktop full-screen mode (isStandaloneWebImage: false) keeps v5.12 mascot rejection
        var desktopRes = NudeNetFilterEngine.FilterDetectionsPure(
            [coveredChest], [], GenderFilter.FemaleOnly, blurFaces: false, frame: skinSampler, isStandaloneWebImage: false);
        Assert.Empty(desktopRes.MergedBlurBoxes);

        // Standalone web thumbnail mode blurs in FemaleOnly & Both, keeps clear in MaleOnly
        var webFemale = NudeNetFilterEngine.FilterDetectionsPure(
            [coveredChest], [], GenderFilter.FemaleOnly, blurFaces: false, frame: skinSampler, isStandaloneWebImage: true);
        Assert.Single(webFemale.MergedBlurBoxes);

        var webBoth = NudeNetFilterEngine.FilterDetectionsPure(
            [coveredChest], [], GenderFilter.Both, blurFaces: false, frame: skinSampler, isStandaloneWebImage: true);
        Assert.Single(webBoth.MergedBlurBoxes);

        var webMale = NudeNetFilterEngine.FilterDetectionsPure(
            [coveredChest], [], GenderFilter.MaleOnly, blurFaces: false, frame: skinSampler, isStandaloneWebImage: true);
        Assert.Empty(webMale.MergedBlurBoxes);

        // JPEG-compressed 175x135 cleavage crop (0.34f) still blurs in standalone web mode, rejected on desktop
        var compressedChest = new Detection(NudeLabel.FemaleBreastCovered, 0.34f, new BoundingBox(35, 30, 140, 115));
        Assert.Empty(NudeNetFilterEngine.FilterDetectionsPure(
            [compressedChest], [], GenderFilter.FemaleOnly, blurFaces: false, frame: skinSampler, isStandaloneWebImage: false).MergedBlurBoxes);
        Assert.Single(NudeNetFilterEngine.FilterDetectionsPure(
            [compressedChest], [], GenderFilter.FemaleOnly, blurFaces: false, frame: skinSampler, isStandaloneWebImage: true).MergedBlurBoxes);
    }

    [Fact]
    public void ExplorerNeverClassifiedAsFullscreenVideoOrIntimateExit()
    {
        var ctx = IntimateExitRules.ClassifyDesktopContext("explorer", "", null, isFullscreenWindow: true, hasActiveBrowserMedia: false);
        Assert.Equal(MediaAppContext.BrowserOrGeneral, ctx);
        Assert.False(IntimateExitRules.ShouldEvaluateDesktopIntimateExit("explorer", ctx, isFullscreenWindow: true, hasActiveMedia: false));
    }

    [Fact]
    public void ScanPipeFullControlAclAllowsMultipleConcurrentServerInstances()
    {
        string pipeName = $"SaveGazePipeAclTest_{Guid.NewGuid():N}";
        var sec = new PipeSecurity();
        var user = WindowsIdentity.GetCurrent().User;
        Assert.NotNull(user);
        sec.AddAccessRule(new PipeAccessRule(user!, PipeAccessRights.FullControl, AccessControlType.Allow));

        using var s1 = NamedPipeServerStreamAcl.Create(
            pipeName, PipeDirection.InOut, NamedPipeServerStream.MaxAllowedServerInstances,
            PipeTransmissionMode.Byte, PipeOptions.Asynchronous, 0, 0, sec);
        using var s2 = NamedPipeServerStreamAcl.Create(
            pipeName, PipeDirection.InOut, NamedPipeServerStream.MaxAllowedServerInstances,
            PipeTransmissionMode.Byte, PipeOptions.Asynchronous, 0, 0, sec);
        Assert.NotNull(s1);
        Assert.NotNull(s2);
    }

    [Fact]
    public void NativeHostWrapperGuardsUpdatingMarkerAndLockedFileRenameAsideSucceeds()
    {
        string cmd = InstallerEngine.BuildNativeHostCmd(@"K:\SaveGaze-PC\runtime\SaveGaze.exe");
        Assert.Contains("if exist \"%~dp0.updating\" exit /b 0", cmd);
        Assert.Contains("\"K:\\SaveGaze-PC\\runtime\\SaveGaze.exe\" --native-host %*", cmd);

        string tempDir = Path.Combine(@"K:\SaveGaze-PC\.tools\tmp", $"sg_upd_test_{Guid.NewGuid():N}");
        string trashDir = Path.Combine(tempDir, ".update-trash");
        string dllPath = Path.Combine(tempDir, "clrjit.dll");
        Directory.CreateDirectory(tempDir);
        try
        {
            File.WriteAllText(dllPath, "old-dll");
            using (var lockHandle = new FileStream(dllPath, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
            {
                Assert.Throws<IOException>(() => File.WriteAllText(dllPath, "new-dll-direct"));

                Directory.CreateDirectory(trashDir);
                string movedPath = Path.Combine(trashDir, "clrjit.dll." + Guid.NewGuid().ToString("N"));
                File.Move(dllPath, movedPath);
                File.WriteAllText(dllPath, "new-dll-replaced");
                Assert.Equal("new-dll-replaced", File.ReadAllText(dllPath));
            }
        }
        finally
        {
            try { if (Directory.Exists(tempDir)) Directory.Delete(tempDir, true); } catch { }
        }
    }

    private sealed class SolidRegionSampler(
        int width,
        int height,
        (byte R, byte G, byte B) defaultRgb,
        IReadOnlyList<(BoundingBox Box, (byte R, byte G, byte B) Color)> regions) : ISkinImageSampler
    {
        public int Width => width;
        public int Height => height;

        public (byte R, byte G, byte B) GetRgb(int x, int y)
        {
            for (int i = regions.Count - 1; i >= 0; i--)
            {
                var (box, color) = regions[i];
                if (x >= box.X1 && x <= box.X2 && y >= box.Y1 && y <= box.Y2)
                {
                    return color;
                }
            }
            return defaultRgb;
        }
    }

    private sealed class TexturedSkinSampler(int width, int height) : ISkinImageSampler
    {
        public int Width => width;
        public int Height => height;

        public (byte R, byte G, byte B) GetRgb(int x, int y)
        {
            // Photographic warm skin with natural grain so synthetic/flat-cartoon detector passes
            int n1 = (x * 37 + y * 17) % 35;
            int n2 = (x * 13 + y * 29) % 31;
            int n3 = (x * 19 + y * 43) % 27;
            byte r = (byte)Math.Clamp(188 + n1, 160, 238);
            byte g = (byte)Math.Clamp(136 + n2, 110, 182);
            byte b = (byte)Math.Clamp(106 + n3, 82, 150);
            return (r, g, b);
        }
    }

    private sealed class SyntheticStudioSampler(int width, int height) : ISkinImageSampler
    {
        public int Width => width;
        public int Height => height;

        public (byte R, byte G, byte B) GetRgb(int x, int y)
        {
            // Noisy subject + arm swing zone strictly inside (340..660), clean two-tone studio wall (top) + floor (bottom) in far strips
            if (x is > 340 and < 660)
            {
                byte r = (byte)(120 + ((x * 7 + y * 13) % 100));
                byte g = (byte)(80 + ((x * 11 + y * 5) % 90));
                byte b = (byte)(70 + ((x * 3 + y * 17) % 80));
                return (r, g, b);
            }
            return y < 600 ? ((byte)242, (byte)242, (byte)244) : ((byte)214, (byte)214, (byte)218);
        }
    }
}
