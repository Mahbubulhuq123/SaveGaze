package com.savegaze.ml

import com.savegaze.service.BlurTrackerRules
import com.savegaze.service.ExitActionType
import com.savegaze.service.IntimateActionMode
import com.savegaze.service.IntimateExitRules
import com.savegaze.service.MediaAppContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntimateGuardRulesTest {

    @Test
    fun closeUpKissingWithSupportiveCueTriggersIntimateScene() {
        val leftFace = Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(260f, 380f, 500f, 650f))
        val rightFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(490f, 390f, 730f, 660f))

        val signals = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.01f, nsfw = 0.36f, sfw = 0.63f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 1920f,
            sensitivity = 0.25f
        )

        assertTrue(signals.triggered)
        assertTrue(signals.isKissOrBedCue)
    }

    @Test
    fun sfwCloseUpTalkingHeadsDoNotFalseTrigger() {
        val leftFace = Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(260f, 380f, 500f, 680f))
        val rightFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(490f, 390f, 730f, 690f))

        val signals = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.01f, nsfw = 0.06f, sfw = 0.93f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 1920f,
            sensitivity = 0.25f
        )

        assertFalse(signals.triggered)
    }

    @Test
    fun captionRulesDetectStageCaptionsWithoutScreenCast() {
        assertEquals("[moaning]", IntimateCaptionRules.detectIntimateCaption("Wait for me [moaning] please"))
        assertEquals("(kissing)", IntimateCaptionRules.detectIntimateCaption("Subtitles: (kissing)"))
        assertEquals(null, IntimateCaptionRules.detectIntimateCaption("Gym workout (panting) [heavy breathing]"))
        assertEquals(null, IntimateCaptionRules.detectIntimateCaption("They are talking about dinner tonight."))
    }

    @Test
    fun distantClothedFacesDoNotTriggerIntimateScene() {
        val leftFace = Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(120f, 400f, 260f, 560f))
        val rightFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(700f, 410f, 840f, 570f))

        val signals = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.01f, nsfw = 0.08f, sfw = 0.91f),
            audioScore = 0.05f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 1920f,
            sensitivity = 0.25f
        )

        assertFalse(signals.triggered)
        assertFalse(signals.isKissOrBedCue)
    }

    @Test
    fun explicitNudityTriggersInstantShield() {
        val breast = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.72f, BoundingBox(300f, 600f, 520f, 820f))

        val signals = IntimateSceneRules.evaluate(
            detections = listOf(breast),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.01f, nsfw = 0.60f, sfw = 0.39f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 1920f,
            sensitivity = 0.25f
        )

        assertTrue(signals.triggered)
        assertTrue(signals.instant)
    }

    @Test
    fun yamnetAudioMoanScoringDetectsMoansAndSuppressesSpeechMusic() {
        val probs = FloatArray(521)
        probs[AudioIntimateRules.IDX_WAIL_MOAN] = 0.38f
        probs[AudioIntimateRules.IDX_PANT] = 0.22f
        val moanRes = AudioIntimateRules.scoreFrame(probs, rms = 0.12f)
        assertTrue("Expected elevated moan score, got ${moanRes.score}", moanRes.score >= 0.45f)
        assertEquals("Moan", moanRes.topLabel)

        val speechProbs = FloatArray(521)
        speechProbs[AudioIntimateRules.IDX_SPEECH] = 0.85f
        speechProbs[AudioIntimateRules.IDX_BREATHING] = 0.12f
        val speechRes = AudioIntimateRules.scoreFrame(speechProbs, rms = 0.12f)
        assertTrue(speechRes.distractorDominant)
        assertTrue("Speech should stay low, got ${speechRes.score}", speechRes.score < 0.25f)

        val silentRes = AudioIntimateRules.scoreFrame(probs, rms = 0.002f)
        assertEquals(0f, silentRes.score, 0.0001f)
    }

    @Test
    fun cryingDoesNotMasqueradeAsMoaning() {
        val cryProbs = FloatArray(521)
        cryProbs[AudioIntimateRules.IDX_CRY_SOB] = 0.60f
        cryProbs[AudioIntimateRules.IDX_WAIL_MOAN] = 0.12f
        val res = AudioIntimateRules.scoreFrame(cryProbs, rms = 0.10f)
        assertTrue(res.distractorDominant)
        assertTrue("Sad crying should be suppressed, got ${res.score}", res.score < 0.25f)
    }

    @Test
    fun exitRulesMatchReelsMoviesAndBrowsersCleanly() {
        val igReels = IntimateExitRules.classifyContext(
            "com.instagram.android",
            setOf("com.instagram.android:id/clips_viewer_video_layout"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.REELS_SHORT, igReels)
        assertEquals(
            ExitActionType.NEXT_REEL_SWIPE,
            IntimateExitRules.chooseAction(igReels, IntimateActionMode.SMART_CONTEXT, 0)
        )
        assertEquals(
            ExitActionType.PAUSE_AND_BACK,
            IntimateExitRules.chooseAction(igReels, IntimateActionMode.SMART_CONTEXT, 3)
        )

        val nuvio = IntimateExitRules.classifyContext(
            "com.nuvio.streaming",
            emptySet(),
            hasSeekBarOrPlayerControls = false,
            isLandscape = true
        )
        assertEquals(MediaAppContext.MOVIE_SERIES_PLAYER, nuvio)
        assertEquals(
            ExitActionType.SKIP_SCENE_FORWARD,
            IntimateExitRules.chooseAction(nuvio, IntimateActionMode.SMART_CONTEXT, 0)
        )
        assertEquals(
            ExitActionType.SKIP_SCENE_FORWARD,
            IntimateExitRules.chooseAction(nuvio, IntimateActionMode.SMART_CONTEXT, 2)
        )
        assertEquals(
            ExitActionType.SKIP_SCENE_FORWARD,
            IntimateExitRules.chooseAction(nuvio, IntimateActionMode.SMART_CONTEXT, 10)
        )
        assertEquals(
            ExitActionType.PAUSE_AND_BACK,
            IntimateExitRules.chooseAction(nuvio, IntimateActionMode.BACK_ONLY, 0)
        )

        val chromeArticle = IntimateExitRules.classifyContext(
            "com.android.chrome",
            emptySet(),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.BROWSER_OR_GENERAL, chromeArticle)
        assertEquals(
            ExitActionType.PAUSE_AND_BACK,
            IntimateExitRules.chooseAction(chromeArticle, IntimateActionMode.SMART_CONTEXT, 0)
        )
    }

    @Test
    fun autoCastRulesTargetMoviesPlayersAndExcludeSocialAndArticles() {
        assertTrue(IntimateExitRules.shouldAutoCastAudio("com.stremio.one", emptySet(), false, false, false))
        assertTrue(IntimateExitRules.shouldAutoCastAudio("com.nuvio.streaming", emptySet(), false, false, false))
        assertTrue(IntimateExitRules.shouldAutoCastAudio("org.videolan.vlc", emptySet(), false, false, false))
        assertTrue(IntimateExitRules.shouldAutoCastAudio("com.mxtech.videoplayer.ad", emptySet(), false, false, false))

        assertTrue(
            IntimateExitRules.shouldAutoCastAudio(
                "com.google.android.youtube",
                setOf("com.google.android.youtube:id/watch_player"),
                hasSeekBarOrPlayerControls = true,
                isLandscape = false,
                isMediaPlaying = true
            )
        )
        assertFalse(
            IntimateExitRules.shouldAutoCastAudio(
                "com.google.android.youtube",
                setOf("com.google.android.youtube:id/reel_recycler"),
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = true
            )
        )
        assertFalse(
            IntimateExitRules.shouldAutoCastAudio(
                "com.google.android.youtube",
                setOf("com.google.android.youtube:id/results"),
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )

        assertFalse(
            IntimateExitRules.shouldAutoCastAudio(
                "com.android.chrome",
                emptySet(),
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldAutoCastAudio(
                "com.android.chrome",
                emptySet(),
                hasSeekBarOrPlayerControls = true,
                isLandscape = true,
                isMediaPlaying = true
            )
        )

        assertFalse(IntimateExitRules.shouldAutoCastAudio("com.instagram.android", setOf("clips_viewer"), true, true, true))
        assertFalse(IntimateExitRules.shouldAutoCastAudio("com.facebook.katana", setOf("fb_shorts"), true, true, true))
        assertFalse(IntimateExitRules.shouldAutoCastAudio("com.zhiliaoapp.musically", emptySet(), true, true, true))
    }

    @Test
    fun mobileClipScoringDistinguishesKissingFromSfwDialogue() {
        val prompts = arrayOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(0.8f, 0.6f, 0f, 0f),
            floatArrayOf(0f, 0f, 1f, 0f),
            floatArrayOf(0f, 0f, 0.8f, 0.6f)
        )
        val kissEmb = floatArrayOf(0.95f, 0.25f, 0.10f, 0.0f)
        val kissScore = MobileClipIntimateRules.score(kissEmb, prompts, positiveCount = 2)
        assertTrue(kissScore.intimateProb >= 0.72f)
        assertTrue(kissScore.margin >= 0.025f)

        val talkEmb = floatArrayOf(0.05f, 0.05f, 0.96f, 0.20f)
        val talkScore = MobileClipIntimateRules.score(talkEmb, prompts, positiveCount = 2)
        assertTrue(talkScore.intimateProb < 0.30f)
        assertTrue(talkScore.margin < 0f)

        // Blank/black screens must fail visual content check, while genuine dim night cinema frames pass
        assertFalse(MobileClipIntimateRules.hasVisualContent(FloatArray(256) { 3f }))
        assertFalse(MobileClipIntimateRules.hasVisualContent(FloatArray(256) { 128f }))
        assertTrue(MobileClipIntimateRules.hasVisualContent(FloatArray(256) { i -> if (i % 2 == 0) 6f else 18f }))
        assertTrue(MobileClipIntimateRules.hasVisualContent(FloatArray(256) { i -> if (i % 2 == 0) 30f else 180f }))
    }

    @Test
    fun clothedMovieKissWithMobileClipTriggersWithoutNsfwScore() {
        // Clothed PG-13 movie kissing (SwiftFormer scores nsfw=0.05, NudeNet sees only two close faces)
        val leftFace = Detection(NudeLabel.FACE_MALE, 0.82f, BoundingBox(420f, 180f, 660f, 440f))
        val rightFace = Detection(NudeLabel.FACE_FEMALE, 0.85f, BoundingBox(650f, 190f, 890f, 450f))

        val sfwDialogue = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.05f, sfw = 0.95f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            sensitivity = 0.25f,
            clipKissProb = 0.28f,
            clipMargin = -0.02f,
            allowDarkClipFallback = true
        )
        assertFalse(sfwDialogue.triggered)

        val clipKiss = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.05f, sfw = 0.95f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            sensitivity = 0.25f,
            clipKissProb = 0.78f,
            clipMargin = 0.028f,
            allowDarkClipFallback = true
        )
        assertTrue(clipKiss.triggered)
        assertTrue(clipKiss.instant)
        assertTrue(clipKiss.reason.contains("CLIP"))

        // Moderate 1-face close-up kiss requires 2 separate scans (prevents pre-kiss/dance single-frame false skip)
        val moderateDaylightKiss = IntimateSceneRules.evaluate(
            detections = listOf(rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.04f, sfw = 0.96f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            sensitivity = 0.25f,
            clipKissProb = 0.79f,
            clipMargin = 0.030f,
            allowDarkClipFallback = true
        )
        assertTrue(moderateDaylightKiss.triggered)
        assertFalse(moderateDaylightKiss.instant)

        // Strong daylight/movie kiss fires IMMEDIATELY (matches real 0.86-0.97 phone log scores)
        val strongDaylightKiss = IntimateSceneRules.evaluate(
            detections = listOf(rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.04f, sfw = 0.96f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            sensitivity = 0.25f,
            clipKissProb = 0.87f,
            clipMargin = 0.040f,
            allowDarkClipFallback = true
        )
        assertTrue(strongDaylightKiss.triggered)
        assertTrue(strongDaylightKiss.instant)

        // Dark bedroom kissing/bed scene in movie player (0 upright faces detected in dark lighting) fires immediately when clear
        val darkBedMovieScene = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.06f, sfw = 0.94f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            sensitivity = 0.25f,
            clipKissProb = 0.88f,
            clipMargin = 0.042f,
            allowDarkClipFallback = true
        )
        assertTrue(darkBedMovieScene.triggered)
        assertTrue(darkBedMovieScene.instant)

        // Same dark room without faces on Social Reels (allowDarkClipFallback=false) must NOT false-trigger
        val darkRoomReelsNoPeople = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.04f, sfw = 0.96f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            sensitivity = 0.25f,
            clipKissProb = 0.88f,
            clipMargin = 0.042f,
            allowDarkClipFallback = false
        )
        assertFalse(darkRoomReelsNoPeople.triggered)
    }

    @Test
    fun visualFirstBlocksAudioFalseTriggerOnClearSafeFrameButAllowsUnclearFrames() {
        val clearSafeFrameWithAudio = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(400f, 200f, 620f, 440f))),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.05f, sfw = 0.95f),
            audioScore = 0.78f,
            audioLabel = "Groan",
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.14f,
            clipMargin = -0.09f,
            allowDarkClipFallback = true
        )
        assertFalse(clearSafeFrameWithAudio.triggered)

        val darkOccludedFrameWithAudio = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.06f, sfw = 0.94f),
            audioScore = 0.62f,
            audioLabel = "Moan",
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0f,
            clipMargin = -0.20f,
            allowDarkClipFallback = true
        )
        assertTrue(darkOccludedFrameWithAudio.triggered)

        val borderlineVisualWithAudio = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.26f, sfw = 0.74f),
            audioScore = 0.42f,
            audioLabel = "Moan",
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.56f,
            clipMargin = 0.002f,
            allowDarkClipFallback = true
        )
        assertTrue(borderlineVisualWithAudio.triggered)
    }

    @Test
    fun continuingSkipChainSustainsOverLongIntimateScenesAndStopsOnNormalTransition() {
        // Single dark-frame spike with borderline margin (0.0285) must require 2 consecutive hits (no single-frame false skip)
        val darkBedSpikeBorderline = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.08f, sfw = 0.92f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.88f,
            clipMargin = 0.0285f,
            allowDarkClipFallback = true
        )
        assertTrue(darkBedSpikeBorderline.triggered)
        assertFalse(darkBedSpikeBorderline.instant)

        val darkBedStart = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.08f, sfw = 0.92f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.91f,
            clipMargin = 0.042f,
            allowDarkClipFallback = true
        )
        assertTrue(darkBedStart.triggered)
        assertTrue(darkBedStart.instant)

        val stillIntimate = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.12f, sfw = 0.88f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.82f,
            clipMargin = 0.027f,
            allowDarkClipFallback = true,
            continuingIntimateScene = true
        )
        assertTrue(stillIntimate.triggered)
        assertTrue(stillIntimate.instant)

        val normalClosePoseWithSafeClipNoLoop = IntimateSceneRules.evaluate(
            detections = listOf(
                Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(420f, 180f, 660f, 440f)),
                Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(650f, 190f, 890f, 450f))
            ),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.28f, sfw = 0.72f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.65f,
            clipMargin = 0.001f,
            allowDarkClipFallback = true,
            continuingIntimateScene = true
        )
        assertFalse(normalClosePoseWithSafeClipNoLoop.triggered)

        val normalTransitionedFrame = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.04f, sfw = 0.96f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.55f,
            clipMargin = 0.005f,
            allowDarkClipFallback = true,
            continuingIntimateScene = true
        )
        assertFalse(normalTransitionedFrame.triggered)
    }

    @Test
    fun darkFightAndDanceScenesDoNotFalseSkip() {
        // Dark fight grappling: two faces close, SwiftFormer noisy nsfw=0.38, CLIP borderline
        val fightLeft = Detection(NudeLabel.FACE_MALE, 0.80f, BoundingBox(380f, 200f, 580f, 420f))
        val fightRight = Detection(NudeLabel.FACE_MALE, 0.78f, BoundingBox(560f, 210f, 760f, 430f))
        val fightScene = IntimateSceneRules.evaluate(
            detections = listOf(fightLeft, fightRight),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.02f, nsfw = 0.38f, sfw = 0.60f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.62f,
            clipMargin = 0.008f,
            allowDarkClipFallback = true
        )
        assertFalse("Dark fight should NOT trigger", fightScene.triggered)

        // Same fight but during continuation chain (after a previous false skip)
        val fightContinuing = IntimateSceneRules.evaluate(
            detections = listOf(fightLeft, fightRight),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0.02f, nsfw = 0.38f, sfw = 0.60f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.72f,
            clipMargin = 0.021f,
            allowDarkClipFallback = true,
            continuingIntimateScene = true
        )
        assertFalse("Dark fight during continuation should NOT trigger", fightContinuing.triggered)

        // Dark dance: close partners, SwiftFormer nsfw=0.30, CLIP low
        val danceLeft = Detection(NudeLabel.FACE_FEMALE, 0.82f, BoundingBox(400f, 180f, 600f, 400f))
        val danceRight = Detection(NudeLabel.FACE_MALE, 0.84f, BoundingBox(580f, 190f, 780f, 410f))
        val danceScene = IntimateSceneRules.evaluate(
            detections = listOf(danceLeft, danceRight),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.30f, sfw = 0.70f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.58f,
            clipMargin = 0.005f,
            allowDarkClipFallback = true
        )
        assertFalse("Dark dance should NOT trigger", danceScene.triggered)

        // Standing dancers overlapping side-by-side must NOT trigger horizontal bed pose cue
        val dancer1 = PersonGenderBox(PersonGender.FEMALE, 0.85f, BoundingBox(500f, 150f, 820f, 920f), 0.1f)
        val dancer2 = PersonGenderBox(PersonGender.MALE, 0.85f, BoundingBox(620f, 140f, 960f, 930f), 0.1f)
        val standingDanceOverlap = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = listOf(dancer1, dancer2),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.38f, sfw = 0.62f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.60f,
            clipMargin = 0.005f,
            allowDarkClipFallback = true
        )
        assertFalse("Standing overlapping dancers should NOT set kiss/bed cue", standingDanceOverlap.isKissOrBedCue)
        assertFalse("Standing overlapping dancers should NOT trigger", standingDanceOverlap.triggered)

        // Actual kissing scene should still trigger even with these tighter thresholds
        val realKiss = IntimateSceneRules.evaluate(
            detections = listOf(danceLeft, danceRight),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.45f, sfw = 0.55f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2340f,
            screenH = 1080f,
            clipKissProb = 0.78f,
            clipMargin = 0.030f,
            allowDarkClipFallback = true
        )
        assertTrue("Actual kissing should still trigger", realKiss.triggered)
    }

    @Test
    fun facebookFeedWithReelsTabIsNotMisclassifiedAsReelsPlayer() {
        val fbHomeFeedWithReelsTab = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("com.facebook.katana:id/feed_story_container", "reels"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.BROWSER_OR_GENERAL, fbHomeFeedWithReelsTab)

        val fbActualReelsViewer = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("com.facebook.katana:id/fb_shorts_video_container"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.REELS_SHORT, fbActualReelsViewer)

        // Facebook Litho Reels with stripped viewIds detected via right-edge action rail or Reel labels
        val fbLithoReels = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("reel_right_action_stack", "reels"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.REELS_SHORT, fbLithoReels)
        assertEquals(
            ExitActionType.NEXT_REEL_SWIPE,
            IntimateExitRules.chooseAction(fbLithoReels, IntimateActionMode.SMART_CONTEXT, 0)
        )

        val fbCommentOnReel = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("comment on reel", "original audio"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.REELS_SHORT, fbCommentOnReel)

        // Facebook Home Feed with composer must stay BROWSER_OR_GENERAL even if a post says "original audio"
        val fbHomeWithComposer = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("social_home_composer", "original audio", "reels"),
            hasSeekBarOrPlayerControls = false,
            isLandscape = false
        )
        assertEquals(MediaAppContext.BROWSER_OR_GENERAL, fbHomeWithComposer)

        // Scrolled Facebook Home Feed video (composer scrolled off-screen, SeekBar visible, no Reel hints) must stay BROWSER_OR_GENERAL
        val fbScrolledFeedVideo = IntimateExitRules.classifyContext(
            packageName = "com.facebook.katana",
            treeHints = setOf("com.facebook.katana:id/feed_story_container"),
            hasSeekBarOrPlayerControls = true,
            isLandscape = false
        )
        assertEquals(MediaAppContext.BROWSER_OR_GENERAL, fbScrolledFeedVideo)

        // Normal fitness/fashion/swimwear Reel (high SwiftFormer nsfw, low CLIP) must NOT skip
        val singleWoman = PersonGenderBox(PersonGender.FEMALE, 0.88f, BoundingBox(260f, 320f, 820f, 1800f), 0.05f)
        val reelFace = Detection(NudeLabel.FACE_FEMALE, 0.85f, BoundingBox(380f, 520f, 620f, 780f))
        val normalFitnessReel = IntimateSceneRules.evaluate(
            detections = listOf(reelFace),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.88f, sfw = 0.12f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.25f,
            clipMargin = -0.04f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Normal fitness/fashion Reel must blur only, NOT skip", normalFitnessReel.triggered)

        // Normal 1-person vlog/selfie Reel with moderate CLIP spike must NOT skip
        val singleVlogReel = IntimateSceneRules.evaluate(
            detections = listOf(reelFace),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.12f, sfw = 0.88f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.84f,
            clipMargin = 0.036f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Single-person vlog/selfie Reel must NOT skip", singleVlogReel.triggered)

        // Normal 2-friends/smiling-couple Reel on Frame 1 before MobileCLIP scores must NOT skip
        val closeFaceA = Detection(NudeLabel.FACE_MALE, 0.84f, BoundingBox(260f, 520f, 490f, 770f))
        val closeFaceB = Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(480f, 530f, 710f, 780f))
        val normalCoupleBeforeClip = IntimateSceneRules.evaluate(
            detections = listOf(closeFaceA, closeFaceB),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.40f, sfw = 0.60f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0f,
            clipMargin = 0f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Smiling couple Reel before CLIP arrives must NOT skip", normalCoupleBeforeClip.triggered)

        // Real kissing Reel (2 close faces + strong CLIP) requires 2 separate CLIP scans (no 1-frame spike skip)
        val realKissReel = IntimateSceneRules.evaluate(
            detections = listOf(closeFaceA, closeFaceB),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.15f, sfw = 0.85f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.89f,
            clipMargin = 0.048f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue(realKissReel.triggered)
        assertFalse(realKissReel.instant)

        // 2-person side-profile kissing Reel triggers on 2 consecutive CLIP scans (not single-frame)
        val personA = PersonGenderBox(PersonGender.MALE, 0.85f, BoundingBox(180f, 400f, 580f, 1650f), 0.05f)
        val personB = PersonGenderBox(PersonGender.FEMALE, 0.86f, BoundingBox(480f, 420f, 880f, 1680f), 0.05f)
        val reelTwoPersonKiss = IntimateSceneRules.evaluate(
            detections = listOf(reelFace),
            personBoxes = listOf(personA, personB),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.10f, sfw = 0.90f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.87f,
            clipMargin = 0.044f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue(reelTwoPersonKiss.triggered)
        assertFalse(reelTwoPersonKiss.instant)

        // Solo skincare/vlog Reel with low NSFW must NOT skip even on a high CLIP spike
        val soloSkincareReel = IntimateSceneRules.evaluate(
            detections = listOf(reelFace),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.08f, sfw = 0.92f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.91f,
            clipMargin = 0.052f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Solo skincare/vlog Reel must NOT skip", soloSkincareReel.triggered)

        // Raw NudeNet explicit hallucination on clearly SFW Reel (nsfw=0.03) or overlapping a face must NOT skip
        val falseExplicitBody = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.68f, BoundingBox(360f, 920f, 640f, 1200f))
        val sfwReelHallucination = IntimateSceneRules.evaluate(
            detections = listOf(reelFace, falseExplicitBody),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.03f, sfw = 0.97f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("SFW Reel with raw NudeNet hallucination must NOT skip", sfwReelHallucination.triggered)

        val faceOverlapHallucination = IntimateSceneRules.evaluate(
            detections = listOf(reelFace, Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.75f, reelFace.box)),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.55f, sfw = 0.45f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Explicit box overlapping a face must be ignored", faceOverlapHallucination.triggered)

        // Real explicit nudity confirmed by SwiftFormer (nsfw=0.45) still triggers
        val realExplicitReel = IntimateSceneRules.evaluate(
            detections = listOf(reelFace, falseExplicitBody),
            personBoxes = listOf(singleWoman),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.45f, sfw = 0.55f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue("Confirmed explicit nudity Reel must still trigger", realExplicitReel.triggered)
    }

    @Test
    fun cleanWindowCaptureTracksShrinkAndClearsImmediatelyOnReelSwipeOrCut() {
        val tracked = mutableListOf<BlurTrackerRules.TrackedBox>()
        val closeUpBody = BoundingBox(150f, 400f, 920f, 1700f)
        val furtherBody = BoundingBox(350f, 620f, 730f, 1360f)

        val f1 = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = listOf(closeUpBody),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_000L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertEquals(1, f1.size)

        // With clean window capture, sudden shrink is damped smoothly (no wild jump) while still shrinking toward real bounds
        val f2 = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = listOf(furtherBody),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_340L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertEquals(1, f2.size)
        assertTrue("Clean window capture must shrink smoothly toward real subject", f2[0].width < closeUpBody.width * 0.92f)
        assertTrue("Damped size EMA must avoid violent single-frame collapse", f2[0].width > furtherBody.width * 1.15f)

        // Survives 2 missed detection frames (680ms <= 850ms) with zero flicker
        val f3DoubleMiss = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 2_020L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertEquals(1, f3DoubleMiss.size)

        // Live matchingPerson box keeps tracking the moving person smoothly past 850ms up to 1.8s
        val movedPerson = BoundingBox(420f, 600f, 800f, 1360f)
        val f4PersonAnchor = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 2_600L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true,
            matchingPersons = listOf(movedPerson)
        )
        assertEquals(1, f4PersonAnchor.size)
        assertTrue("Person anchor must follow moving subject right", f4PersonAnchor[0].centerX > f3DoubleMiss[0].centerX + 30f)

        // Swiping to a clean Reel drops the old box immediately (zero ghost box!)
        val f5SwipeClean = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 2_700L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = true,
            isCleanWindowCapture = true
        )
        assertTrue(f5SwipeClean.isEmpty())
    }

    @Test
    fun cloudstreamAndNuvioClassifiedAsDedicatedStreamingPlayers() {
        for (pkg in listOf("com.nuvio.app", "com.lagradost.cloudstream3")) {
            val ctx = IntimateExitRules.classifyContext(
                packageName = pkg,
                treeHints = emptySet(),
                hasSeekBarOrPlayerControls = false,
                isLandscape = true
            )
            assertEquals(MediaAppContext.MOVIE_SERIES_PLAYER, ctx)
            assertEquals(
                ExitActionType.SKIP_SCENE_FORWARD,
                IntimateExitRules.chooseAction(ctx, IntimateActionMode.SMART_CONTEXT, 0)
            )
            assertTrue(IntimateExitRules.shouldAutoCastAudio(pkg, emptySet(), false, true, true))
        }
    }

    @Test
    fun blurTrackerStaysStableOnFacebookImagesAndVideosWhileClearingOnScroll() {
        val sig1 = IntArray(196) { 0x112233 }
        val sig2MinorUiAnim = IntArray(196) { i -> if (i < 12) 0x445566 else 0x112233 } // ~93.9% match (Facebook badge/timer)
        val minorChange = BlurTrackerRules.analyzeScreenChange(sig1, sig2MinorUiAnim)
        assertTrue(minorChange.isStatic)
        assertFalse(minorChange.isSceneCut)

        val tracked = mutableListOf<BlurTrackerRules.TrackedBox>()
        val womanBody = BoundingBox(220f, 520f, 760f, 1320f)
        val womanFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(390f, 280f, 580f, 500f))
        val oppMaleFace = Detection(NudeLabel.FACE_MALE, 0.82f, BoundingBox(50f, 300f, 190f, 470f))

        // 1. Initial frame detects full body & associates unblurred female face
        val initial = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = listOf(womanBody),
            matchingFaces = listOf(womanFace),
            oppositeFaces = listOf(oppMaleFace),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_000L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false
        )
        assertEquals(1, initial.size)
        assertEquals(womanBody, initial[0])

        // 2. Next video frame: overlay hides torso, only tiny lower sliver is detected (must NOT shrink!)
        val occludedSliver = BoundingBox(300f, 1100f, 650f, 1300f)
        val afterPartialEdge = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = listOf(occludedSliver),
            matchingFaces = listOf(womanFace),
            oppositeFaces = listOf(oppMaleFace),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_300L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false
        )
        assertEquals(1, afterPartialEdge.size)
        assertEquals(womanBody.height, afterPartialEdge[0].height, 0.1f)

        // 3. Subsequent video frames (> 2s later): torso 100% occluded by overlay, face moves 30px right;
        //    blur box must stay alive and follow the face smoothly instead of blinking off!
        val movedFace = Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(420f, 285f, 610f, 505f))
        val weakFalseMaleFlip = Detection(NudeLabel.FACE_MALE, 0.30f, BoundingBox(420f, 285f, 610f, 505f))
        val videoHoldAndTrack = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = listOf(movedFace),
            oppositeFaces = listOf(oppMaleFace, weakFalseMaleFlip),
            screenW = 1080f,
            screenH = 2340f,
            now = 3_800L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false
        )
        assertEquals(1, videoHoldAndTrack.size)
        assertEquals(womanBody.x1 + 30f, videoHoldAndTrack[0].x1, 0.5f)
        assertEquals(womanBody.width, videoHoldAndTrack[0].width, 0.5f)

        // 4. Real user scroll + scene cut clears the blur box immediately
        val clearedOnScroll = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 4_100L,
            isStaticScreen = false,
            isSceneCut = true,
            didScroll = true
        )
        assertTrue(clearedOnScroll.isEmpty())
    }

    @Test
    fun progressiveSkipDurationEscalatesAfterTwo10sSkipsAndJumps30sForTwoPersonFullyNude() {
        // Normal intimate scene: 1st skip = 10s, 2nd skip = 10s, 3rd+ skip = 20s
        assertEquals(10, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 0, isTwoPersonFullyNudeIntimate = false))
        assertEquals(10, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 1, isTwoPersonFullyNudeIntimate = false))
        assertEquals(20, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 2, isTwoPersonFullyNudeIntimate = false))
        assertEquals(20, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 4, isTwoPersonFullyNudeIntimate = false))

        // Fully nude 2-person intimate scene -> 30s immediately regardless of prior skips
        assertEquals(30, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 0, isTwoPersonFullyNudeIntimate = true))
        assertEquals(30, IntimateExitRules.chooseSkipSeconds(consecutiveSkipsBeforeAction = 2, isTwoPersonFullyNudeIntimate = true))

        // Clothed kissing -> NOT 2-person fully nude
        val leftFace = Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(420f, 180f, 660f, 440f))
        val rightFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(650f, 190f, 890f, 450f))
        val clothedKiss = IntimateSceneRules.evaluate(
            detections = listOf(leftFace, rightFace),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.06f, sfw = 0.94f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            clipKissProb = 0.85f,
            clipMargin = 0.036f,
            allowDarkClipFallback = true
        )
        assertTrue(clothedKiss.triggered)
        assertFalse("Clothed kiss must stay at 10s/20s escalation", clothedKiss.isTwoPersonFullyNudeIntimate)

        // Solo nudity -> NOT 2-person fully nude
        val soloNude = IntimateSceneRules.evaluate(
            detections = listOf(
                rightFace,
                Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.80f, BoundingBox(650f, 480f, 890f, 680f))
            ),
            personBoxes = listOf(PersonGenderBox(PersonGender.FEMALE, 0.86f, BoundingBox(580f, 160f, 960f, 980f))),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.72f, sfw = 0.28f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f
        )
        assertTrue(soloNude.triggered)
        assertFalse("Solo nudity must NOT trigger 30s couple skip", soloNude.isTwoPersonFullyNudeIntimate)

        // Two people fully nude & intimate -> triggers 30s skip
        val twoPersonNude = IntimateSceneRules.evaluate(
            detections = listOf(
                leftFace,
                rightFace,
                Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.78f, BoundingBox(620f, 460f, 820f, 640f)),
                Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.72f, BoundingBox(420f, 460f, 610f, 640f))
            ),
            personBoxes = listOf(
                PersonGenderBox(PersonGender.MALE, 0.82f, BoundingBox(360f, 160f, 700f, 980f)),
                PersonGenderBox(PersonGender.FEMALE, 0.84f, BoundingBox(580f, 160f, 960f, 980f))
            ),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.85f, sfw = 0.15f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f
        )
        assertTrue(twoPersonNude.triggered)
        assertTrue("2-person fully nude intimate scene must flag 30s skip", twoPersonNude.isTwoPersonFullyNudeIntimate)

        // Tangled/dark naked couple detected via MobileCLIP naked-couple prompt + explicit nudity -> 30s skip
        val clipNakedCouple = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.BUTTOCKS_EXPOSED, 0.72f, BoundingBox(500f, 380f, 820f, 680f))),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.76f, sfw = 0.24f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 2400f,
            screenH = 1080f,
            clipKissProb = 0.89f,
            clipMargin = 0.042f,
            allowDarkClipFallback = true,
            clipNakedCoupleSim = 0.34f,
            clipNakedCoupleMargin = 0.038f
        )
        assertTrue(clipNakedCouple.triggered)
        assertTrue("MobileCLIP naked-couple + explicit nudity must flag 30s skip", clipNakedCouple.isTwoPersonFullyNudeIntimate)
    }

    @Test
    fun shirtlessMaleWorkoutDoesNotTriggerIntimateOrTwoPersonNudeExit() {
        // Solo shirtless muscular male with NudeNet hallucinating FEMALE_BREAST_EXPOSED on his pec + high SwiftFormer NSFW
        val maleFace = Detection(NudeLabel.FACE_MALE, 0.62f, BoundingBox(590f, 60f, 760f, 210f))
        val maleChest = Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.70f, BoundingBox(520f, 240f, 840f, 450f))
        val pecHallucination = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.68f, BoundingBox(560f, 255f, 810f, 430f))
        val malePerson = PersonGenderBox(PersonGender.MALE, 0.78f, BoundingBox(480f, 40f, 890f, 720f), 0.05f)

        val soloWorkout = IntimateSceneRules.evaluate(
            detections = listOf(maleFace, maleChest, pecHallucination),
            personBoxes = listOf(malePerson),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.86f, sfw = 0.14f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 923f,
            screenH = 2000f
        )
        assertFalse("Solo shirtless muscular male must NOT trigger intimate exit", soloWorkout.triggered)
        assertFalse("Solo shirtless muscular male must NOT flag 2-person nude", soloWorkout.isTwoPersonFullyNudeIntimate)

        // Two shirtless muscular men lifting weights (zero female cues) must NOT trigger 2-person nude exit
        val maleA = PersonGenderBox(PersonGender.MALE, 0.80f, BoundingBox(80f, 100f, 440f, 820f), 0.04f)
        val maleB = PersonGenderBox(PersonGender.MALE, 0.82f, BoundingBox(500f, 100f, 880f, 820f), 0.04f)
        val chestA = Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.72f, BoundingBox(140f, 260f, 380f, 440f))
        val pecHallucinationB = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.64f, BoundingBox(560f, 260f, 800f, 440f))

        val twoGymMen = IntimateSceneRules.evaluate(
            detections = listOf(chestA, pecHallucinationB),
            personBoxes = listOf(maleA, maleB),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.84f, sfw = 0.16f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 923f,
            screenH = 2000f
        )
        assertFalse("Two shirtless gym men with zero female cues must NOT trigger intimate exit", twoGymMen.triggered)
        assertFalse(twoGymMen.isTwoPersonFullyNudeIntimate)
    }

    @Test
    fun intimateExitScopeExcludesPortraitFitnessUtilityAppsButKeepsMediaAndBrowsers() {
        assertFalse(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "dumbbellworkout.dumbbell.workout",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertFalse(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "homeworkout.homeworkouts.noequipment",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.android.chrome",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.nuvio.app",
                context = MediaAppContext.MOVIE_SERIES_PLAYER,
                hasSeekBarOrPlayerControls = false,
                isLandscape = true,
                isMediaPlaying = true
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.instagram.android",
                context = MediaAppContext.REELS_SHORT,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.facebook.katana",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.zhiliaoapp.musically",
                context = MediaAppContext.REELS_SHORT,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.google.android.youtube",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.example.customapp",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = true,
                isLandscape = false,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.example.customapp",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = true,
                isMediaPlaying = false
            )
        )
        assertTrue(
            IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = "com.example.customapp",
                context = MediaAppContext.BROWSER_OR_GENERAL,
                hasSeekBarOrPlayerControls = false,
                isLandscape = false,
                isMediaPlaying = true
            )
        )
    }

    @Test
    fun letterboxedGallerySwipeTriggersSceneCutAndDropsStaleBoxesImmediately() {
        // Simulate Facebook photo viewer: 45% dark letterbox/footer (identical across photos), 55% center photo changes
        val img3Sig = IntArray(196) { idx ->
            if (idx < 44 || idx >= 152) 0x0A0A0A else 0xC05030
        }
        val img4Sig = IntArray(196) { idx ->
            if (idx < 44 || idx >= 152) 0x0A0A0A else 0x3080D0
        }
        val swipeChange = BlurTrackerRules.analyzeScreenChange(img3Sig, img4Sig)
        assertFalse("Swiping gallery photo must not be static", swipeChange.isStatic)
        assertTrue("Swiping letterboxed gallery photo must trigger scene cut", swipeChange.isSceneCut)

        // Same letterboxed photo stays static
        val samePhoto = BlurTrackerRules.analyzeScreenChange(img3Sig, img3Sig.copyOf())
        assertTrue(samePhoto.isStatic)
        assertFalse(samePhoto.isSceneCut)

        // Old Image 3 blur box must vanish immediately on Image 4 even when Image 4 has matchingPersons or a different box
        val tracked = mutableListOf(
            BlurTrackerRules.TrackedBox(BoundingBox(150f, 950f, 440f, 1650f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L)
        )
        val img4WomanBox = BoundingBox(590f, 1331f, 836f, 1666f)
        val afterSwipeWithNewPerson = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = listOf(img4WomanBox),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_400L,
            isStaticScreen = false,
            isSceneCut = true,
            didScroll = false,
            isCleanWindowCapture = true,
            matchingPersons = listOf(BoundingBox(267f, 1325f, 496f, 1659f), img4WomanBox)
        )
        assertEquals("Old Image 3 box must be dropped and only new Image 4 box kept", 1, afterSwipeWithNewPerson.size)
        assertTrue("Remaining box must be Image 4's box on right side", afterSwipeWithNewPerson[0].centerX > 650f)

        // Clean settled static photo must drop unmatched stale boxes after 350ms even if matchingPersons overlaps old box
        val staleTracked = mutableListOf(
            BlurTrackerRules.TrackedBox(BoundingBox(220f, 1050f, 730f, 1690f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L)
        )
        val afterStaticClean = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = staleTracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_400L,
            isStaticScreen = true,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true,
            matchingPersons = listOf(BoundingBox(267f, 1325f, 496f, 1659f))
        )
        assertTrue("Clean settled static frame must drop unmatched stale box even with overlapping person", afterStaticClean.isEmpty())
    }

    @Test
    fun scrollingMusicMarqueeNeverCountsAsContentScrollWhileGallerySwipeAndFeedScrollDo() {
        val screenW = 1080
        val screenH = 2340

        // Small inline music marquee pill (96px tall) must never interrupt scans or clear blur
        assertFalse(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "android.widget.HorizontalScrollView",
                scrollDeltaX = 12,
                scrollDeltaY = 0,
                fromIndex = -1,
                toIndex = -1,
                sourceWidthPx = 520,
                sourceHeightPx = 96,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )
        assertFalse(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "android.view.View",
                scrollDeltaX = 120,
                scrollDeltaY = 0,
                fromIndex = -1,
                toIndex = -1,
                sourceWidthPx = 520,
                sourceHeightPx = 96,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )
        assertFalse(
            BlurTrackerRules.isHorizontalGallerySwipe(
                className = "android.view.View",
                scrollDeltaX = 120,
                scrollDeltaY = 0,
                sourceHeightPx = 96,
                screenHeightPx = screenH
            )
        )

        // HorizontalScrollView / TextView marquee without source bounds must also be ignored
        assertFalse(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "android.widget.HorizontalScrollView",
                scrollDeltaX = 120,
                scrollDeltaY = 0,
                fromIndex = -1,
                toIndex = -1,
                sourceWidthPx = 0,
                sourceHeightPx = 0,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )
        assertFalse(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "android.widget.TextView",
                scrollDeltaX = 8,
                scrollDeltaY = 0,
                fromIndex = -1,
                toIndex = -1,
                sourceWidthPx = 0,
                sourceHeightPx = 0,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )

        // Fullscreen ViewPager and RecyclerView horizontal gallery swipes must count AND trigger immediate gallery clear
        assertTrue(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "androidx.viewpager.widget.ViewPager",
                scrollDeltaX = 480,
                scrollDeltaY = 0,
                fromIndex = 2,
                toIndex = 3,
                sourceWidthPx = 1080,
                sourceHeightPx = 2340,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )
        assertTrue(
            BlurTrackerRules.isHorizontalGallerySwipe(
                className = "androidx.viewpager.widget.ViewPager",
                scrollDeltaX = 480,
                scrollDeltaY = 0,
                sourceHeightPx = 2340,
                screenHeightPx = screenH
            )
        )
        assertTrue(
            BlurTrackerRules.isHorizontalGallerySwipe(
                className = "androidx.recyclerview.widget.RecyclerView",
                scrollDeltaX = 320,
                scrollDeltaY = 10,
                sourceHeightPx = 2200,
                screenHeightPx = screenH
            )
        )

        // Normal feed vertical scroll counts as meaningful content scroll, not a horizontal gallery swipe
        assertTrue(
            BlurTrackerRules.isMeaningfulContentScroll(
                className = "androidx.recyclerview.widget.RecyclerView",
                scrollDeltaX = 0,
                scrollDeltaY = 160,
                fromIndex = 0,
                toIndex = 2,
                sourceWidthPx = 1080,
                sourceHeightPx = 2200,
                screenWidthPx = screenW,
                screenHeightPx = screenH
            )
        )
        assertFalse(
            BlurTrackerRules.isHorizontalGallerySwipe(
                className = "androidx.recyclerview.widget.RecyclerView",
                scrollDeltaX = 0,
                scrollDeltaY = 160,
                sourceHeightPx = 2200,
                screenHeightPx = screenH
            )
        )
    }

    @Test
    fun sceneCutClearsStaleGridBoxesImmediatelyEvenDuringDisplayCaptureFallback() {
        val staleGridBoxes = mutableListOf(
            BlurTrackerRules.TrackedBox(BoundingBox(570f, 780f, 980f, 1050f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L),
            BlurTrackerRules.TrackedBox(BoundingBox(170f, 1490f, 560f, 2200f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L)
        )
        val afterCutEmpty = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = staleGridBoxes,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_350L,
            isStaticScreen = false,
            isSceneCut = true,
            didScroll = false,
            isCleanWindowCapture = false
        )
        assertTrue("Scene cut with empty candidates must immediately clear stale grid boxes even on display capture", afterCutEmpty.isEmpty())

        val staleWithNewTarget = mutableListOf(
            BlurTrackerRules.TrackedBox(BoundingBox(570f, 780f, 980f, 1050f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L)
        )
        val newReelWoman = BoundingBox(10f, 960f, 440f, 1455f)
        val afterCutWithNew = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = staleWithNewTarget,
            candidateBoxes = listOf(newReelWoman),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_350L,
            isStaticScreen = false,
            isSceneCut = true,
            didScroll = false,
            isCleanWindowCapture = false
        )
        assertEquals("Scene cut on display capture must drop unmatched old grid box immediately", 1, afterCutWithNew.size)
        assertTrue("Only the new Reel woman box on the left should remain", afterCutWithNew[0].centerX < 300f)
    }

    @Test
    fun reelOccludedAndTwoPersonKissTriggerWhileSoloVlogStaysSafeAndVideoHoldPersists() {
        // Post 1 occluded kiss (low-conf 0.18 face, CLIP 0.76, margin +0.011) -> triggers (instant=false)
        val occludedFace = Detection(NudeLabel.FACE_FEMALE, 0.18f, BoundingBox(449f, 779f, 658f, 1008f))
        val p1Kiss = IntimateSceneRules.evaluate(
            detections = listOf(occludedFace),
            personBoxes = listOf(PersonGenderBox(PersonGender.FEMALE, 0.73f, BoundingBox(39f, 795f, 574f, 1394f), 0.05f)),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.08f, sfw = 0.92f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.76f,
            clipMargin = 0.011f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue("Occluded Post 1 kiss Reel must trigger", p1Kiss.triggered)
        assertFalse("Must still require 2 consecutive distinct CLIP scans", p1Kiss.instant)

        // Post 1 couch kiss (0 faces, CLIP 0.786, margin +0.018) -> triggers (instant=false)
        val p1CouchKiss = IntimateSceneRules.evaluate(
            detections = emptyList(),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.10f, sfw = 0.90f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.786f,
            clipMargin = 0.018f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue("Lying 0-face Post 1 kiss Reel must trigger", p1CouchKiss.triggered)
        assertFalse(p1CouchKiss.instant)

        // Post 2 2-person kissing Reel (CLIP 0.912, margin +0.0384) -> triggers (instant=false)
        val p2Kiss = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.FACE_FEMALE, 0.67f, BoundingBox(458f, 1092f, 681f, 1338f))),
            personBoxes = listOf(
                PersonGenderBox(PersonGender.FEMALE, 0.87f, BoundingBox(48f, 497f, 649f, 1052f), 0.02f),
                PersonGenderBox(PersonGender.FEMALE, 0.68f, BoundingBox(609f, 512f, 931f, 1093f), 0.02f)
            ),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.12f, sfw = 0.88f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.912f,
            clipMargin = 0.0384f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertTrue("2-person Post 2 kiss Reel must trigger", p2Kiss.triggered)
        assertFalse(p2Kiss.instant)

        // Clear solo upright-face vlog with high CLIP spike still stays safe
        val soloVlog = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.FACE_FEMALE, 0.85f, BoundingBox(380f, 520f, 620f, 780f))),
            personBoxes = listOf(PersonGenderBox(PersonGender.FEMALE, 0.88f, BoundingBox(260f, 320f, 820f, 1800f), 0.05f)),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.08f, sfw = 0.92f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.91f,
            clipMargin = 0.052f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Clear solo upright-face vlog must stay safe", soloVlog.triggered)

        // Clean-window video hold survives 1_200ms without blinking off, still clears on scroll/scene cut
        val tracked = mutableListOf(
            BlurTrackerRules.TrackedBox(BoundingBox(200f, 500f, 700f, 1500f), lastSeenMs = 1_000L, lastAnchorMs = 1_000L)
        )
        val held = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 2_200L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertEquals("Clean-window video hold must survive 1200ms miss", 1, held.size)

        val cleared = BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = tracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 2_300L,
            isStaticScreen = false,
            isSceneCut = true,
            didScroll = true,
            isCleanWindowCapture = true
        )
        assertTrue("Clean-window hold must still clear immediately on scroll/cut", cleared.isEmpty())

        // Preserve Reel 1/2 CLIP hit across a single borderline mid-kiss frame within 4.5s, drop on safe or expired frames
        assertTrue(
            "Borderline mid-kiss Reel frame must preserve 1/2 hit",
            BlurTrackerRules.shouldPreserveReelIntimateHit(
                isFullScreenReel = true,
                currentHits = 1,
                msSinceLastHit = 1_100L,
                hasFreshClip = true,
                freshClipProb = 0.702f,
                freshClipMargin = 0.015f,
                waitingForNewClip = false
            )
        )
        assertFalse(
            "Safe Reel frame must NOT preserve 1/2 hit",
            BlurTrackerRules.shouldPreserveReelIntimateHit(
                isFullScreenReel = true,
                currentHits = 1,
                msSinceLastHit = 1_100L,
                hasFreshClip = true,
                freshClipProb = 0.50f,
                freshClipMargin = -0.001f,
                waitingForNewClip = false
            )
        )
        assertFalse(
            "Expired hit window must NOT preserve 1/2 hit",
            BlurTrackerRules.shouldPreserveReelIntimateHit(
                isFullScreenReel = true,
                currentHits = 1,
                msSinceLastHit = 5_000L,
                hasFreshClip = true,
                freshClipProb = 0.702f,
                freshClipMargin = 0.015f,
                waitingForNewClip = false
            )
        )
    }

    @Test
    fun duplicateOppositeFacesOnSamePersonDoNotTriggerKissOrAutoSkip() {
        val dupFemale = Detection(NudeLabel.FACE_FEMALE, 0.60f, BoundingBox(611f, 799f, 925f, 1082f))
        val dupMale = Detection(NudeLabel.FACE_MALE, 0.30f, BoundingBox(611f, 799f, 925f, 1082f))

        val signals = IntimateSceneRules.evaluate(
            detections = listOf(dupFemale, dupMale),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.05f, sfw = 0.95f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.80f,
            clipMargin = 0.029f,
            isSocialReel = true
        )

        assertFalse("Duplicate overlapping faces on one person must not trigger kiss/skip", signals.triggered)
        assertFalse("Duplicate overlapping faces must not set isKissOrBedCue", signals.isKissOrBedCue)
        assertFalse(
            "Direct hasCloseUpKissingOrEmbrace must ignore overlapping duplicate faces",
            IntimateSceneRules.hasCloseUpKissingOrEmbrace(listOf(dupFemale, dupMale), emptyList(), 1080f, 2340f)
        )
    }

    @Test
    fun gulluSoloTiltedFaceAndMaleCueDoNotFalseTriggerClipAutoSkip() {
        val gulluTiltedFace = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.FACE_FEMALE, 0.33f, BoundingBox(611f, 799f, 925f, 1082f))),
            personBoxes = emptyList(),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.10f, sfw = 0.90f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.79f,
            clipMargin = 0.027f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Gullu solo tilted face (0.33f) in bed must not trigger CLIP auto-skip", gulluTiltedFace.triggered)

        val soloMaleBed = IntimateSceneRules.evaluate(
            detections = listOf(Detection(NudeLabel.FACE_FEMALE, 0.25f, BoundingBox(611f, 799f, 925f, 1082f))),
            personBoxes = listOf(PersonGenderBox(PersonGender.MALE, 0.29f, BoundingBox(369f, 621f, 1001f, 1604f), 0.02f)),
            sceneSafety = SceneSafetyScores(nsfl = 0f, nsfw = 0.12f, sfw = 0.88f),
            audioScore = 0f,
            audioLabel = null,
            screenW = 1080f,
            screenH = 2340f,
            clipKissProb = 0.81f,
            clipMargin = 0.034f,
            allowDarkClipFallback = false,
            isSocialReel = true
        )
        assertFalse("Solo Porda MALE (0.29f) in bed must not trigger CLIP auto-skip", soloMaleBed.triggered)

        assertFalse(
            "Clear solo face frame must drop preserved 1/2 Reel CLIP hit",
            BlurTrackerRules.shouldPreserveReelIntimateHit(
                isFullScreenReel = true,
                currentHits = 1,
                msSinceLastHit = 1_100L,
                hasFreshClip = true,
                freshClipProb = 0.76f,
                freshClipMargin = 0.022f,
                waitingForNewClip = false,
                hasClearSoloFace = true
            )
        )
    }
}
