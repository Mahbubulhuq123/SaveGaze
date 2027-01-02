package com.savegaze.ml

import com.savegaze.util.ExposureAndFacialHairRules
import com.savegaze.util.SyntheticImageRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridGenderFilterTest {

    @Test
    fun hybridPordaPersonCorrectsBiasedFemaleFaceOnShirtlessMale() {
        val personMale = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.78f,
            box = BoundingBox(100f, 50f, 350f, 700f)
        )
        // Simulate NudeNet misclassifying clean-shaven male face as FACE_FEMALE
        val wrongFace = Detection(NudeLabel.FACE_FEMALE, 0.45f, BoundingBox(170f, 70f, 280f, 190f))
        val maleChest = Detection(NudeLabel.BELLY_EXPOSED, 0.60f, BoundingBox(150f, 220f, 300f, 400f))

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(wrongFace, maleChest),
            personDetections = listOf(personMale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = true
        )

        // Man must NOT be blurred in FEMALE_ONLY mode, and his face must be corrected & protected
        assertFalse(filtered.hasNsfwContent)
        assertTrue(filtered.mergedBlurBoxes.isEmpty())
        assertTrue(filtered.faces.any { it.label == NudeLabel.FACE_MALE })
        assertEquals(1, filtered.protectedFaces.size)
    }

    @Test
    fun clothedTargetGenderFaceBlurredAlwaysWhenFaceBlurringIsOn() {
        val woman = PersonGenderBox(
            gender = PersonGender.FEMALE,
            confidence = 0.82f,
            box = BoundingBox(50f, 80f, 320f, 760f)
        )
        val femaleFace = Detection(NudeLabel.FACE_FEMALE, 0.80f, BoundingBox(130f, 100f, 240f, 220f))

        val withFacesOn = NudeNetDetector.filterDetectionsPure(
            detections = listOf(femaleFace),
            personDetections = listOf(woman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = true
        )
        assertTrue(withFacesOn.hasNsfwContent)
        assertEquals(1, withFacesOn.faceBlurBoxes.size)
        val faceBlur = withFacesOn.mergedBlurBoxes.first()
        // Generous padding around face, while NOT covering lower clothed body (< y=300)
        assertTrue(faceBlur.x1 < 130f && faceBlur.x2 > 240f)
        assertTrue(faceBlur.y1 < 100f && faceBlur.y2 > 220f && faceBlur.y2 < 320f)
        assertTrue(withFacesOn.protectedFaces.isEmpty())

        val withFacesOff = NudeNetDetector.filterDetectionsPure(
            detections = listOf(femaleFace),
            personDetections = listOf(woman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse(withFacesOff.hasNsfwContent)
        assertEquals(1, withFacesOff.protectedFaces.size)
    }

    @Test
    fun semiNudeTriggersInstantWholeBodyBlurIncludingFaceOnlyWhenToggled() {
        val woman = PersonGenderBox(
            gender = PersonGender.FEMALE,
            confidence = 0.85f,
            box = BoundingBox(100f, 80f, 380f, 920f)
        )
        val face = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(180f, 100f, 300f, 220f))
        val cleavage = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.65f, BoundingBox(170f, 280f, 310f, 400f))

        // Face Blurring OFF -> whole body from neck/jawline down (y ~ 203..930), upper face protected
        val bodyOnly = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, cleavage),
            personDetections = listOf(woman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue(bodyOnly.hasNsfwContent)
        assertEquals(1, bodyOnly.mergedBlurBoxes.size)
        val bodyShield = bodyOnly.mergedBlurBoxes.first()
        assertTrue("Whole body covers torso + legs", bodyShield.y2 >= 900f)
        assertTrue("Reaches neck/jawline while keeping upper face clear", bodyShield.y1 in 186f..212f)
        assertEquals(1, bodyOnly.protectedFaces.size)
        assertTrue("Protected face clip ends at jawline so throat stays blurred", bodyOnly.protectedFaces.first().y2 <= 212f)

        // Face Blurring ON -> unified seamless blur covering forehead + face + whole body
        val bodyAndFace = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, cleavage),
            personDetections = listOf(woman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = true
        )
        assertTrue(bodyAndFace.hasNsfwContent)
        assertEquals(1, bodyAndFace.mergedBlurBoxes.size)
        val fullShield = bodyAndFace.mergedBlurBoxes.first()
        assertTrue("Covers forehead above face y=100", fullShield.y1 <= 85f)
        assertTrue("Covers full legs", fullShield.y2 >= 900f)
        assertTrue("No face clipping on target female when blurFaces=true", bodyAndFace.protectedFaces.isEmpty())
    }

    @Test
    fun decodeYoloHeadExtractsCorrectGenderAndCoordinates() {
        val gridH = 10
        val gridW = 17
        val tensor = Array(21) { FloatArray(gridH * gridW) { -10f } }
        // Anchor 0 of Head 0 at cell (cx=8, cy=5) -> class 1 (FEMALE) high confidence
        val idx = 5 * gridW + 8
        tensor[0][idx] = 0.0f // sigmoid(0)=0.5
        tensor[1][idx] = 0.0f // sigmoid(0)=0.5
        tensor[2][idx] = 0.0f // exp(0)=1 * anchorW(81) / 544
        tensor[3][idx] = 0.0f // exp(0)=1 * anchorH(82) / 320
        tensor[4][idx] = 5.0f // obj ~0.993
        tensor[5][idx] = -5.0f // male ~0.006
        tensor[6][idx] = 5.0f // female ~0.993

        val decoded = GenderPersonDetector.decodeHead(
            headTensor = tensor,
            gridH = gridH,
            gridW = gridW,
            headIndex = 0,
            scaleX = 1f,
            scaleY = 1f,
            offsetY = 0f,
            maxWidth = 544f,
            maxHeight = 320f,
            threshold = 0.25f
        )

        assertEquals(1, decoded.size)
        assertEquals(PersonGender.FEMALE, decoded[0].gender)
        assertTrue(decoded[0].confidence > 0.95f)
        assertEquals(81f, decoded[0].box.width, 1.5f)
        assertEquals(82f, decoded[0].box.height, 1.5f)
    }

    @Test
    fun multiImageGridAndMultiPersonSemiNudeAreAllBlurredInFemaleOnlyMode() {
        // 2x2 grid: top-left male avatar, top-right headless female bikini, bottom-left & bottom-right women
        val maleAvatar = PersonGenderBox(PersonGender.MALE, 0.72f, BoundingBox(20f, 50f, 480f, 550f), 0.12f)
        val maleFace = Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(170f, 80f, 300f, 210f))

        // Top-right cropped semi-nude woman (no face, lower-conf grid detection)
        val topRightCleavage = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.33f, BoundingBox(600f, 180f, 760f, 290f))
        val topRightBelly = Detection(NudeLabel.BELLY_EXPOSED, 0.42f, BoundingBox(610f, 295f, 750f, 410f))

        // Bottom-left woman where Porda marginally tilted male (0.28 vs 0.24) despite FEMALE_BREAST_EXPOSED
        val botLeftMislabel = PersonGenderBox(PersonGender.MALE, 0.28f, BoundingBox(30f, 700f, 470f, 1300f), 0.24f)
        val botLeftBreast = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.45f, BoundingBox(150f, 850f, 320f, 970f))

        // Bottom-right semi-nude woman cleanly detected
        val botRightWoman = PersonGenderBox(PersonGender.FEMALE, 0.78f, BoundingBox(560f, 700f, 1020f, 1300f), 0.10f)
        val botRightFace = Detection(NudeLabel.FACE_FEMALE, 0.80f, BoundingBox(710f, 730f, 840f, 850f))
        val botRightCleavage = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.55f, BoundingBox(680f, 900f, 880f, 1040f))

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(maleFace, topRightCleavage, topRightBelly, botLeftBreast, botRightFace, botRightCleavage),
            personDetections = listOf(maleAvatar, botLeftMislabel, botRightWoman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = true
        )

        assertTrue(filtered.hasNsfwContent)
        // All 3 female thumbnails/subjects must produce separate blur coverage, while male avatar stays clear
        assertTrue("Top-right cropped semi-nude must be blurred", filtered.mergedBlurBoxes.any { it.centerX > 520f && it.centerY < 600f })
        assertTrue("Bottom-left misclassified semi-nude woman must be blurred", filtered.mergedBlurBoxes.any { it.centerX < 480f && it.centerY > 650f })
        assertTrue("Bottom-right woman must be blurred", filtered.mergedBlurBoxes.any { it.centerX > 520f && it.centerY > 650f })
        assertFalse("Top-left male avatar must NOT be blurred", filtered.mergedBlurBoxes.any { it.centerX < 480f && it.centerY < 600f })
    }

    @Test
    fun femaleOnlyRejectsIsolatedUnknownCoveredObjectAndBlursFemaleNeckUpward() {
        // Non-living sofa/shirt hallucination (COVERED label, no face, no person box) must NOT blur in FEMALE_ONLY
        val sofaCovered = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.58f, BoundingBox(700f, 800f, 880f, 940f))
        val nonLivingFiltered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(sofaCovered),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse(nonLivingFiltered.hasNsfwContent)
        assertTrue(nonLivingFiltered.mergedBlurBoxes.isEmpty())

        // Female upper body with face (blurFaces=false) must extend cleanly toward jaw/neck without touching the face
        val womanBox = PersonGenderBox(PersonGender.FEMALE, 0.85f, BoundingBox(80f, 60f, 520f, 920f), 0.05f)
        val womanFace = Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(220f, 80f, 360f, 220f))
        val womanChest = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.65f, BoundingBox(180f, 310f, 420f, 470f))
        val maleBox = PersonGenderBox(PersonGender.MALE, 0.88f, BoundingBox(600f, 70f, 980f, 920f), 0.04f)
        val maleChestCovered = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.52f, BoundingBox(690f, 290f, 880f, 440f))

        val femaleFiltered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(womanFace, womanChest, maleChestCovered),
            personDetections = listOf(womanBox, maleBox),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue(femaleFiltered.hasNsfwContent)
        assertTrue("Female torso blur must reach near jawline/neck", femaleFiltered.mergedBlurBoxes.any { it.centerX < 520f && it.y1 <= womanFace.box.y2 + 30f })
        assertFalse("Confident male torso covered must NOT be blurred", femaleFiltered.mergedBlurBoxes.any { it.centerX > 560f })
    }

    @Test
    fun shortHairedWomanInBikiniWithCroppedMaleTileAndPhantomMaleFaceIsStillBlurred() {
        // Exact img1 scenario: short-haired woman in bikini where portrait top tile cropped her chest and
        // scored MALE 0.562 while NudeNet saw FACE_FEMALE 0.607, phantom FACE_MALE 0.182, two FEMALE_BREAST_COVERED,
        // BELLY_EXPOSED, and FEMALE_GENITALIA_COVERED.
        val croppedMaleTile = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.562f,
            box = BoundingBox(131f, 742f, 591f, 1123f),
            oppositeConfidence = 0.006f,
            fromCroppedTile = true
        )
        val globalPerson = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.420f,
            box = BoundingBox(80f, 742f, 553f, 1580f),
            oppositeConfidence = 0.226f,
            fromCroppedTile = false
        )
        val faceFemale = Detection(NudeLabel.FACE_FEMALE, 0.607f, BoundingBox(290f, 760f, 430f, 920f))
        val phantomMaleFace = Detection(NudeLabel.FACE_MALE, 0.182f, BoundingBox(292f, 762f, 428f, 918f))
        val breastL = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.816f, BoundingBox(135f, 1029f, 317f, 1195f))
        val breastR = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.813f, BoundingBox(305f, 1057f, 483f, 1227f))
        val belly = Detection(NudeLabel.BELLY_EXPOSED, 0.807f, BoundingBox(199f, 1222f, 403f, 1395f))
        val genCov = Detection(NudeLabel.FEMALE_GENITALIA_COVERED, 0.789f, BoundingBox(180f, 1360f, 410f, 1540f))

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceFemale, phantomMaleFace, breastL, breastR, belly, genCov),
            personDetections = listOf(croppedMaleTile, globalPerson),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue("Bikini woman MUST be blurred in FEMALE_ONLY", filtered.hasNsfwContent)
        assertTrue("Blur box must cover torso and lower body", filtered.mergedBlurBoxes.any { it.y1 <= 960f && it.y2 >= 1540f })
        assertTrue("Phantom male face must be suppressed", filtered.faces.none { it.label == NudeLabel.FACE_MALE })
    }

    @Test
    fun seatedWomanBlurExtendsDownOverBareLegsAndAttachesDistantBareFeet() {
        // Exact img2 geometry: face y=532..679 (faceH=147), upper body detected, bare legs & foot extending down to y=1600
        val face = Detection(NudeLabel.FACE_FEMALE, 0.71f, BoundingBox(375f, 542f, 528f, 679f))
        val breast = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.68f, BoundingBox(280f, 740f, 560f, 920f))
        val belly = Detection(NudeLabel.BELLY_EXPOSED, 0.55f, BoundingBox(300f, 920f, 540f, 1080f))
        val foot = Detection(NudeLabel.FEET_EXPOSED, 0.19f, BoundingBox(791f, 1179f, 918f, 1329f))

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, breast, belly, foot),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.88f, BoundingBox(313f, 401f, 615f, 681f), 0.007f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue(filtered.hasNsfwContent)
        val maxY2 = filtered.mergedBlurBoxes.maxOf { it.y2 }
        assertTrue("Blur must extend past hips to cover bare legs (expected >= 1500f, got $maxY2)", maxY2 >= 1500f)
    }

    @Test
    fun rejectsAnimationSyntheticMetricsWeakHeadlessFemaleAndIsolatedArmpit() {
        // 3D workout animation (img3 measured metrics: outerZeroDiff=0.895, outerDominantBg=0.880)
        assertTrue(SyntheticImageRules.isLikelySynthetic(0.40f, 80, outerZeroDiffRatio = 0.895f, outerDominantBgRatio = 0.880f))
        // 2D flat cartoon / vector graphic
        assertTrue(SyntheticImageRules.isLikelySynthetic(0.82f, 24, outerZeroDiffRatio = 0.30f, outerDominantBgRatio = 0.20f))
        // Real camera photograph (img1/img2 measured metrics: zeroDiff=0.335..0.344, dominantBg=0.00..0.01)
        assertFalse(SyntheticImageRules.isLikelySynthetic(0.45f, 120, outerZeroDiffRatio = 0.344f, outerDominantBgRatio = 0.010f))

        // Weak headless Porda FEMALE + isolated ARMPITS_EXPOSED (3D male workout mannequin) must NOT blur in FEMALE_ONLY
        val weakFemaleMannequin = PersonGenderBox(PersonGender.FEMALE, 0.30f, BoundingBox(300f, 450f, 600f, 1150f), 0.22f)
        val workoutArmpit = Detection(NudeLabel.ARMPITS_EXPOSED, 0.45f, BoundingBox(360f, 560f, 440f, 640f))
        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(workoutArmpit),
            personDetections = listOf(weakFemaleMannequin),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("3D workout mannequin with weak headless gender/armpit must NOT blur", filtered.hasNsfwContent)
        assertTrue(filtered.mergedBlurBoxes.isEmpty())
    }

    @Test
    fun genderFilterNoneBlursNothingEvenWithNudityAndFaceBlurOn() {
        val face = Detection(NudeLabel.FACE_FEMALE, 0.90f, BoundingBox(300f, 100f, 500f, 300f))
        val breast = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.92f, BoundingBox(260f, 350f, 540f, 600f))
        val person = PersonGenderBox(PersonGender.FEMALE, 0.95f, BoundingBox(220f, 90f, 580f, 1200f), 0.01f)

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, breast),
            personDetections = listOf(person),
            genderFilter = GenderFilter.NONE,
            blurFaces = true
        )

        assertFalse(filtered.hasNsfwContent)
        assertTrue(filtered.toBlur.isEmpty())
        assertTrue(filtered.mergedBlurBoxes.isEmpty())
        assertTrue(filtered.faceBlurBoxes.isEmpty())
    }

    @Test
    fun syntheticTwoToneWallFloorCgiRejectedWhileRealGymAndStudioPhotosKept() {
        // 3D Dumbbell Squats animation (wall+floor two-tone backdrop measured: sideZeroDiff=0.927, sideTop2=0.940, uniq=6)
        assertTrue(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.35f,
                insideUniqueColors = 65,
                outerZeroDiffRatio = 0.55f,
                outerDominantBgRatio = 0.32f,
                sideZeroDiffRatio = 0.927f,
                sideTop2BinRatio = 0.940f,
                sideUniqueColors = 6,
                hasConfidentRealFace = false
            )
        )
        // Real gym photo (Level 2 / Level 3 shirtless male: sideZeroDiff=0.641, sideTop2=0.493, uniq=37) must NOT be rejected
        assertFalse(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.38f,
                insideUniqueColors = 75,
                outerZeroDiffRatio = 0.50f,
                outerDominantBgRatio = 0.12f,
                sideZeroDiffRatio = 0.641f,
                sideTop2BinRatio = 0.493f,
                sideUniqueColors = 37,
                hasConfidentRealFace = false
            )
        )
        // Real human studio photo on white backdrop with a confident real face must NOT be rejected as 3D CGI
        assertFalse(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.35f,
                insideUniqueColors = 85,
                outerZeroDiffRatio = 0.90f,
                outerDominantBgRatio = 0.88f,
                sideZeroDiffRatio = 0.94f,
                sideTop2BinRatio = 0.95f,
                sideUniqueColors = 4,
                hasConfidentRealFace = true
            )
        )
    }

    @Test
    fun shirtlessLivingMaleWithHeadCropOrPordaMislabelRespectsAllGenderFilters() {
        // Scenario A: Level 2 shirtless male — head-crop Porda MALE (0.32, opp=0.0026), no face (text occluded),
        // MALE_BREAST_EXPOSED + hallucinated FEMALE_BREAST_EXPOSED (0.55) & FEMALE_BREAST_COVERED (0.72)
        val headCropMale = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.32f,
            box = BoundingBox(592f, 36f, 766f, 213f),
            oppositeConfidence = 0.0026f
        )
        val maleChest = Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.58f, BoundingBox(540f, 250f, 820f, 440f))
        val pecHallucinationExposed = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.55f, BoundingBox(560f, 260f, 790f, 420f))
        val pecHallucinationCovered = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.72f, BoundingBox(550f, 255f, 800f, 430f))
        val detectionsA = listOf(maleChest, pecHallucinationExposed, pecHallucinationCovered)

        val femaleOnlyA = NudeNetDetector.filterDetectionsPure(
            detections = detectionsA,
            personDetections = listOf(headCropMale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("FEMALE_ONLY must NOT blur living shirtless male", femaleOnlyA.hasNsfwContent)
        assertTrue(femaleOnlyA.mergedBlurBoxes.isEmpty())

        val maleOnlyA = NudeNetDetector.filterDetectionsPure(
            detections = detectionsA,
            personDetections = listOf(headCropMale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = false
        )
        assertTrue("MALE_ONLY must blur living shirtless male", maleOnlyA.hasNsfwContent)
        assertTrue(maleOnlyA.mergedBlurBoxes.any { it.y2 >= 440f })

        val bothA = NudeNetDetector.filterDetectionsPure(
            detections = detectionsA,
            personDetections = listOf(headCropMale),
            genderFilter = GenderFilter.BOTH,
            blurFaces = false
        )
        assertTrue("BOTH must blur living shirtless male", bothA.hasNsfwContent)
        assertTrue(bothA.mergedBlurBoxes.any { it.y2 >= 440f })

        // Scenario B: Shirtless male where Porda misclassified torso as FEMALE (0.55), while FACE_MALE (0.58) & MALE_BREAST_EXPOSED (0.35) exist
        val pordaMislabelFemale = PersonGenderBox(
            gender = PersonGender.FEMALE,
            confidence = 0.55f,
            box = BoundingBox(480f, 40f, 900f, 720f),
            oppositeConfidence = 0.12f
        )
        val faceMale = Detection(NudeLabel.FACE_MALE, 0.58f, BoundingBox(610f, 75f, 750f, 210f))
        val maleBreast = Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.35f, BoundingBox(530f, 250f, 840f, 450f))
        val belly = Detection(NudeLabel.BELLY_EXPOSED, 0.62f, BoundingBox(550f, 460f, 820f, 640f))
        val detectionsB = listOf(faceMale, maleBreast, belly)

        val femaleOnlyB = NudeNetDetector.filterDetectionsPure(
            detections = detectionsB,
            personDetections = listOf(pordaMislabelFemale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("FEMALE_ONLY must NOT blur shirtless male despite Porda FEMALE 0.55", femaleOnlyB.hasNsfwContent)

        val maleOnlyB = NudeNetDetector.filterDetectionsPure(
            detections = detectionsB,
            personDetections = listOf(pordaMislabelFemale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = false
        )
        assertTrue("MALE_ONLY must blur shirtless male despite Porda FEMALE 0.55", maleOnlyB.hasNsfwContent)

        val bothB = NudeNetDetector.filterDetectionsPure(
            detections = detectionsB,
            personDetections = listOf(pordaMislabelFemale),
            genderFilter = GenderFilter.BOTH,
            blurFaces = false
        )
        assertTrue("BOTH must blur shirtless male despite Porda FEMALE 0.55", bothB.hasNsfwContent)
    }

    @Test
    fun headlessBikiniWomanBlurredInFemaleOnlyAndBothButNotInMaleOnly() {
        val bikiniTop = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.72f, BoundingBox(280f, 300f, 520f, 450f))
        val belly = Detection(NudeLabel.BELLY_EXPOSED, 0.65f, BoundingBox(290f, 460f, 510f, 620f))
        val bikiniBottom = Detection(NudeLabel.FEMALE_GENITALIA_COVERED, 0.70f, BoundingBox(295f, 630f, 505f, 770f))
        val dets = listOf(bikiniTop, belly, bikiniBottom)

        val femaleOnly = NudeNetDetector.filterDetectionsPure(dets, emptyList(), GenderFilter.FEMALE_ONLY, false)
        assertTrue("Headless bikini woman must blur in FEMALE_ONLY", femaleOnly.hasNsfwContent)

        val both = NudeNetDetector.filterDetectionsPure(dets, emptyList(), GenderFilter.BOTH, false)
        assertTrue("Headless bikini woman must blur in BOTH", both.hasNsfwContent)

        val maleOnly = NudeNetDetector.filterDetectionsPure(dets, emptyList(), GenderFilter.MALE_ONLY, false)
        assertFalse("Headless bikini woman must NOT blur in MALE_ONLY", maleOnly.hasNsfwContent)
    }

    @Test
    fun maleOnlyBlursAllMaleSemiNudeAndFullNudeWhileBothBlursBothGenders() {
        val malePerson = PersonGenderBox(PersonGender.MALE, 0.86f, BoundingBox(60f, 80f, 420f, 920f), 0.04f)
        val maleFace = Detection(NudeLabel.FACE_MALE, 0.84f, BoundingBox(170f, 100f, 300f, 230f))
        val femalePerson = PersonGenderBox(PersonGender.FEMALE, 0.88f, BoundingBox(560f, 80f, 940f, 920f), 0.03f)
        val femaleFace = Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(680f, 100f, 810f, 230f))
        val femaleBikini = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.78f, BoundingBox(650f, 300f, 840f, 440f))

        val maleSemiAndFullCases = listOf(
            Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.72f, BoundingBox(140f, 280f, 340f, 430f)),
            Detection(NudeLabel.BELLY_EXPOSED, 0.68f, BoundingBox(150f, 440f, 330f, 590f)),
            Detection(NudeLabel.BUTTOCKS_COVERED, 0.70f, BoundingBox(140f, 590f, 340f, 750f)),
            Detection(NudeLabel.MALE_GENITALIA_EXPOSED, 0.78f, BoundingBox(180f, 590f, 300f, 720f)),
            Detection(NudeLabel.BUTTOCKS_EXPOSED, 0.76f, BoundingBox(140f, 590f, 340f, 750f)),
            Detection(NudeLabel.ANUS_EXPOSED, 0.74f, BoundingBox(180f, 620f, 300f, 720f))
        )

        for (malePart in maleSemiAndFullCases) {
            val allDets = listOf(maleFace, malePart, femaleFace, femaleBikini)
            val allPersons = listOf(malePerson, femalePerson)

            val maleOnly = NudeNetDetector.filterDetectionsPure(allDets, allPersons, GenderFilter.MALE_ONLY, false)
            assertTrue("MALE_ONLY must blur ${malePart.label}", maleOnly.mergedBlurBoxes.any { it.centerX < 460f })
            assertFalse("MALE_ONLY must NOT blur female alongside ${malePart.label}", maleOnly.mergedBlurBoxes.any { it.centerX > 520f })

            val both = NudeNetDetector.filterDetectionsPure(allDets, allPersons, GenderFilter.BOTH, false)
            assertTrue("BOTH must blur male ${malePart.label}", both.mergedBlurBoxes.any { it.centerX < 460f })
            assertTrue("BOTH must blur female alongside ${malePart.label}", both.mergedBlurBoxes.any { it.centerX > 520f })

            val femaleOnly = NudeNetDetector.filterDetectionsPure(allDets, allPersons, GenderFilter.FEMALE_ONLY, false)
            assertFalse("FEMALE_ONLY must NOT blur male ${malePart.label}", femaleOnly.mergedBlurBoxes.any { it.centerX < 460f })
            assertTrue("FEMALE_ONLY must blur female alongside ${malePart.label}", femaleOnly.mergedBlurBoxes.any { it.centerX > 520f })
        }
    }

    @Test
    fun level2SplitHeadAndHeadlessFemaleTorsoOrWidePecOrphanRespectsAllGenderFilters() {
        // Exact Level 2 (1080x2340) scenario 1: Porda head MALE (0.34, opp=0.004) + FACE_MALE (0.338)
        // directly above a separate headless Porda FEMALE torso box (0.72) with BELLY_EXPOSED + FEMALE_BREAST_COVERED
        val headMale = PersonGenderBox(PersonGender.MALE, 0.34f, BoundingBox(700f, 33f, 889f, 250f), 0.004f)
        val faceMale = Detection(NudeLabel.FACE_MALE, 0.338f, BoundingBox(721f, 106f, 872f, 241f))
        val splitTorsoFemale = PersonGenderBox(PersonGender.FEMALE, 0.72f, BoundingBox(540f, 258f, 1078f, 860f), 0.05f)
        val belly = Detection(NudeLabel.BELLY_EXPOSED, 0.65f, BoundingBox(660f, 520f, 960f, 760f))
        val coveredChest = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.68f, BoundingBox(600f, 290f, 980f, 490f))

        val femaleOnlySplit = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceMale, belly, coveredChest),
            personDetections = listOf(headMale, splitTorsoFemale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("FEMALE_ONLY must NOT blur Level 2 split head+torso male", femaleOnlySplit.hasNsfwContent)
        assertTrue(femaleOnlySplit.mergedBlurBoxes.isEmpty())

        val maleOnlySplit = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceMale, belly, coveredChest),
            personDetections = listOf(headMale, splitTorsoFemale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = false
        )
        assertTrue("MALE_ONLY must blur Level 2 shirtless male", maleOnlySplit.hasNsfwContent)

        val bothSplit = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceMale, belly, coveredChest),
            personDetections = listOf(headMale, splitTorsoFemale),
            genderFilter = GenderFilter.BOTH,
            blurFaces = false
        )
        assertTrue("BOTH must blur Level 2 shirtless male", bothSplit.hasNsfwContent)

        // Scenario 2: Off-center wide muscular pec orphan under head-only MALE cluster
        val widePec = Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.45f, BoundingBox(860f, 300f, 1060f, 470f))
        val femaleOnlyWide = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceMale, widePec),
            personDetections = listOf(headMale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("FEMALE_ONLY must NOT blur off-center pec under head-only male", femaleOnlyWide.hasNsfwContent)

        val maleOnlyWide = NudeNetDetector.filterDetectionsPure(
            detections = listOf(faceMale, widePec, belly),
            personDetections = listOf(headMale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = false
        )
        assertTrue("MALE_ONLY must blur wide-chest shirtless male", maleOnlyWide.hasNsfwContent)
    }

    @Test
    fun level2ConfidentMaleInTightShirtWithDualBreastCoveredHallucinationsIsNotBlurred() {
        // Exact live BLUR_DIAG from Dumbbell Workout Level 2 (1080x2340):
        // Porda MALE 0.90 / opp=0.06 / crop=false full body, BELLY_COVERED 0.40 (clothed tight shirt),
        // NudeNet hallucinated FACE_FEMALE 0.50 and two FEMALE_BREAST_COVERED 0.72
        val fullMale = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.90f,
            box = BoundingBox(601f, 17f, 1051f, 765f),
            oppositeConfidence = 0.06f,
            fromCroppedTile = false
        )
        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.50f, BoundingBox(717f, 123f, 873f, 277f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.72f, BoundingBox(776f, 336f, 1062f, 607f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.72f, BoundingBox(598f, 367f, 869f, 611f)),
            Detection(NudeLabel.BELLY_COVERED, 0.40f, BoundingBox(651f, 589f, 993f, 811f))
        )

        val femaleOnly = NudeNetDetector.filterDetectionsPure(dets, listOf(fullMale), GenderFilter.FEMALE_ONLY, false)
        assertFalse("FEMALE_ONLY must NOT blur confident male in tight shirt", femaleOnly.hasNsfwContent)
        assertTrue(femaleOnly.mergedBlurBoxes.isEmpty())
        assertTrue("Male face must be corrected to FACE_MALE", femaleOnly.faces.any { it.label == NudeLabel.FACE_MALE })

        val maleOnly = NudeNetDetector.filterDetectionsPure(dets, listOf(fullMale), GenderFilter.MALE_ONLY, false)
        assertTrue("MALE_ONLY must blur detected male body even when clothed", maleOnly.hasNsfwContent)
        assertTrue("MALE_ONLY with blurFaces=false must keep male face protected", maleOnly.protectedFaces.isNotEmpty())
        assertTrue("MALE_ONLY with blurFaces=false must not emit faceBlurBoxes", maleOnly.faceBlurBoxes.isEmpty())

        val maleOnlyWithFace = NudeNetDetector.filterDetectionsPure(dets, listOf(fullMale), GenderFilter.MALE_ONLY, true)
        assertTrue("MALE_ONLY with blurFaces=true must blur both body and face", maleOnlyWithFace.hasNsfwContent && maleOnlyWithFace.faceBlurBoxes.isNotEmpty())

        val both = NudeNetDetector.filterDetectionsPure(dets, listOf(fullMale), GenderFilter.BOTH, false)
        assertFalse("BOTH must NOT blur clothed tight-shirt male", both.hasNsfwContent)
    }

    @Test
    fun groupPhotoWithMiddleMaleAndOuterMalesDoesNotBleedOrMergeAcrossMen() {
        // Exact 5-person Facebook group photo geometry (Left Man, Woman 1, Middle Man, Woman 2, Right Man)
        val leftMan = PersonGenderBox(PersonGender.MALE, 0.937f, BoundingBox(7f, 910f, 225f, 1303f), 0.012f)
        val woman1 = PersonGenderBox(PersonGender.FEMALE, 0.958f, BoundingBox(181f, 1037f, 440f, 1466f), 0.001f)
        val middleMan = PersonGenderBox(PersonGender.MALE, 0.782f, BoundingBox(427f, 890f, 642f, 1306f), 0.063f)
        val woman2 = PersonGenderBox(PersonGender.FEMALE, 0.622f, BoundingBox(612f, 943f, 882f, 1304f), 0.015f)
        val rightMan = PersonGenderBox(PersonGender.MALE, 0.751f, BoundingBox(829f, 1034f, 1079f, 1454f), 0.016f)

        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.781f, BoundingBox(267f, 982f, 374f, 1087f)),
            Detection(NudeLabel.FACE_FEMALE, 0.761f, BoundingBox(681f, 1002f, 788f, 1106f)),
            Detection(NudeLabel.FACE_MALE, 0.501f, BoundingBox(467f, 982f, 570f, 1045f)),
            Detection(NudeLabel.FACE_MALE, 0.499f, BoundingBox(851f, 997f, 948f, 1096f)),
            Detection(NudeLabel.FACE_MALE, 0.315f, BoundingBox(100f, 990f, 201f, 1084f)),
            // Include padded breast coordinates matching live NudeNet output on Image 3
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.548f, BoundingBox(190f, 1128f, 353f, 1282f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.493f, BoundingBox(280f, 1133f, 445f, 1297f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.536f, BoundingBox(590f, 1144f, 765f, 1320f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.319f, BoundingBox(690f, 1142f, 882f, 1322f))
        )

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = dets,
            personDetections = listOf(leftMan, woman1, middleMan, woman2, rightMan),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue(filtered.hasNsfwContent)
        assertEquals("Two women separated by a man must stay 2 separate boxes", 2, filtered.mergedBlurBoxes.size)
        val sortedBoxes = filtered.mergedBlurBoxes.sortedBy { it.centerX }
        assertTrue("Woman 1 blur must stop before middle man (got x2=${sortedBoxes[0].x2})", sortedBoxes[0].x2 <= 465f)
        assertTrue("Woman 2 blur must start after middle man (got x1=${sortedBoxes[1].x1})", sortedBoxes[1].x1 >= 580f)
        assertTrue("Woman 2 blur must stop before right man (got x2=${sortedBoxes[1].x2})", sortedBoxes[1].x2 <= 865f)
        assertTrue("Woman 1 blur must stay right of left man (got x1=${sortedBoxes[0].x1})", sortedBoxes[0].x1 >= 180f)
    }

    @Test
    fun clearPordaMaleWithBiasedFemaleFaceStaysMaleAndClampsAdjacentWoman() {
        // Exact Image 1 geometry: Center Man, Woman 4, Right Man (M 0.319 / opp 0.071 / fromCroppedTile=true with biased FACE_FEMALE 0.582)
        val centerMan = PersonGenderBox(PersonGender.MALE, 0.708f, BoundingBox(400f, 826f, 699f, 1296f), 0.019f)
        val woman4 = PersonGenderBox(PersonGender.FEMALE, 0.925f, BoundingBox(655f, 842f, 897f, 1302f), 0.001f)
        val rightMan = PersonGenderBox(PersonGender.MALE, 0.319f, BoundingBox(870f, 859f, 1062f, 1308f), 0.071f, fromCroppedTile = true)

        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.785f, BoundingBox(473f, 862f, 580f, 967f)),
            Detection(NudeLabel.FACE_FEMALE, 0.815f, BoundingBox(694f, 887f, 799f, 991f)),
            Detection(NudeLabel.FACE_FEMALE, 0.582f, BoundingBox(904f, 908f, 1000f, 1007f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.620f, BoundingBox(710f, 1034f, 891f, 1217f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.347f, BoundingBox(619f, 1039f, 775f, 1205f))
        )

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = dets,
            personDetections = listOf(centerMan, woman4, rightMan),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue(filtered.hasNsfwContent)
        assertEquals(1, filtered.mergedBlurBoxes.size)
        val blur = filtered.mergedBlurBoxes[0]
        assertTrue("Right man face must be corrected to FACE_MALE", filtered.faces.any { it.label == NudeLabel.FACE_MALE && it.box.centerX > 900f })
        assertTrue("Woman 4 blur must clamp away from center man (got x1=${blur.x1})", blur.x1 >= 605f)
        assertTrue("Woman 4 blur must clamp away from right man (got x2=${blur.x2})", blur.x2 <= 895f)
    }

    @Test
    fun middleManWithCroppedMaleTileAndBiasedFemaleFaceNeverStealsAdjacentWomanBreastOrFlipsFemale() {
        // Exact Image 3 geometry when Middle Man's TOP-tile Porda box is fromCroppedTile=true and NudeNet flips his face to FACE_FEMALE
        val leftMan = PersonGenderBox(PersonGender.MALE, 0.937f, BoundingBox(7f, 910f, 225f, 1303f), 0.012f, fromCroppedTile = true)
        val woman1 = PersonGenderBox(PersonGender.FEMALE, 0.958f, BoundingBox(181f, 1037f, 440f, 1466f), 0.001f)
        val middleMan = PersonGenderBox(PersonGender.MALE, 0.782f, BoundingBox(427f, 890f, 642f, 1306f), 0.063f, fromCroppedTile = true)
        val woman2 = PersonGenderBox(PersonGender.FEMALE, 0.622f, BoundingBox(612f, 943f, 882f, 1304f), 0.015f, fromCroppedTile = true)
        val rightMan = PersonGenderBox(PersonGender.MALE, 0.595f, BoundingBox(823f, 980f, 1077f, 1454f), 0.025f)

        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.781f, BoundingBox(267f, 982f, 374f, 1087f)),
            Detection(NudeLabel.FACE_FEMALE, 0.420f, BoundingBox(467f, 982f, 570f, 1045f)),
            Detection(NudeLabel.FACE_FEMALE, 0.761f, BoundingBox(681f, 1002f, 788f, 1106f)),
            Detection(NudeLabel.FACE_MALE, 0.499f, BoundingBox(851f, 997f, 948f, 1096f)),
            Detection(NudeLabel.FACE_MALE, 0.315f, BoundingBox(100f, 990f, 201f, 1084f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.548f, BoundingBox(190f, 1128f, 353f, 1282f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.493f, BoundingBox(280f, 1133f, 445f, 1297f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.536f, BoundingBox(590f, 1143f, 765f, 1320f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.319f, BoundingBox(690f, 1142f, 882f, 1322f))
        )

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = dets,
            personDetections = listOf(leftMan, woman1, middleMan, woman2, rightMan),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue(filtered.hasNsfwContent)
        assertEquals("Two women separated by Middle Man must stay 2 separate boxes", 2, filtered.mergedBlurBoxes.size)
        val sortedBoxes = filtered.mergedBlurBoxes.sortedBy { it.centerX }
        assertTrue("Woman 1 blur must stop before Middle Man (got x2=${sortedBoxes[0].x2})", sortedBoxes[0].x2 <= 465f)
        assertTrue("Woman 2 blur must start after Middle Man (got x1=${sortedBoxes[1].x1})", sortedBoxes[1].x1 >= 580f)
        assertTrue(
            "Middle Man's biased FACE_FEMALE must be corrected to FACE_MALE",
            filtered.faces.any { it.label == NudeLabel.FACE_MALE && it.box.centerX in 460f..580f }
        )
        assertTrue(
            "Right Man's FACE_MALE must stay attached to Right Man",
            filtered.faces.any { it.label == NudeLabel.FACE_MALE && it.box.centerX >= 840f }
        )
    }

    @Test
    fun immersiveCollageBottomRightWomanWithLowPordaAndMidCoveredScoreBlursCleanlyWithoutBleed() {
        // Exact chrome-hidden 4 of 4 geometry (user_4th.png): F_BR Porda drops to 0.308 (opp=0.001) and crop covered score to 0.424
        val men = listOf(
            PersonGenderBox(PersonGender.MALE, 0.957f, BoundingBox(439f, 1036f, 672f, 1303f), 0.001f),
            PersonGenderBox(PersonGender.MALE, 0.865f, BoundingBox(773f, 1037f, 1004f, 1402f), 0.004f),
            PersonGenderBox(PersonGender.MALE, 0.751f, BoundingBox(96f, 1022f, 273f, 1307f), 0.026f)
        )
        val modestWomen = listOf(
            PersonGenderBox(PersonGender.FEMALE, 0.627f, BoundingBox(285f, 794f, 477f, 1077f), 0.002f),
            PersonGenderBox(PersonGender.FEMALE, 0.621f, BoundingBox(268f, 1329f, 498f, 1660f), 0.001f),
            PersonGenderBox(PersonGender.FEMALE, 0.471f, BoundingBox(610f, 766f, 838f, 1124f), 0.001f)
        )
        val bottomRightWoman = PersonGenderBox(PersonGender.FEMALE, 0.308f, BoundingBox(594f, 1329f, 851f, 1664f), 0.001f)

        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.854f, BoundingBox(353f, 828f, 418f, 893f)),
            Detection(NudeLabel.FACE_FEMALE, 0.850f, BoundingBox(361f, 1375f, 430f, 1441f)),
            Detection(NudeLabel.FACE_FEMALE, 0.844f, BoundingBox(684f, 803f, 746f, 869f)),
            Detection(NudeLabel.FACE_FEMALE, 0.820f, BoundingBox(689f, 1360f, 751f, 1427f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.424f, BoundingBox(733f, 1458f, 793f, 1528f))
        )

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = dets,
            personDetections = men + modestWomen + bottomRightWoman,
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )

        assertTrue("Bottom-right woman must blur in immersive chrome-hidden view", filtered.hasNsfwContent)
        assertEquals("Only bottom-right woman should blur (all 3 modest women & 3 men clear)", 1, filtered.mergedBlurBoxes.size)
        val box = filtered.mergedBlurBoxes[0]
        assertTrue("Blur box must center on bottom-right woman (got cx=${box.centerX})", box.centerX in 600f..850f)
        assertTrue("Blur box must start below her face (got y1=${box.y1})", box.y1 >= 1410f)
        assertTrue("Blur box must stay above footer area (got y2=${box.y2})", box.y2 <= 1760f)
    }

    @Test
    fun longHairedManInFrontOfWomanAndHeadlessMonkeyPropDoNotFalseBlurInFemaleOnly() {
        // Case A (IMG1 poster man): Porda F 0.472 + inner FACE_MALE 0.376 + wider hair FACE_FEMALE 0.248 + covered chest cue
        val posterManPerson = PersonGenderBox(PersonGender.FEMALE, 0.472f, BoundingBox(642f, 744f, 768f, 846f), 0.027f)
        val posterManDets = listOf(
            Detection(NudeLabel.FACE_MALE, 0.376f, BoundingBox(662f, 782f, 740f, 848f)),
            Detection(NudeLabel.FACE_FEMALE, 0.248f, BoundingBox(635f, 755f, 768f, 862f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.450f, BoundingBox(655f, 890f, 760f, 1010f))
        )
        val posterRes = NudeNetDetector.filterDetectionsPure(
            detections = posterManDets,
            personDetections = listOf(posterManPerson),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Long-haired poster man with FACE_MALE must NOT blur in FEMALE_ONLY", posterRes.hasNsfwContent)
        assertTrue("Poster man face must stay FACE_MALE", posterRes.faces.any { it.label == NudeLabel.FACE_MALE })

        // Case B (IMG3 Qazi standing directly in front of woman inside one Porda F box)
        val sharedBox = PersonGenderBox(PersonGender.FEMALE, 0.651f, BoundingBox(222f, 770f, 383f, 921f), 0.005f)
        val overlapDets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.290f, BoundingBox(279f, 796f, 327f, 842f)),
            Detection(NudeLabel.FACE_MALE, 0.184f, BoundingBox(239f, 862f, 299f, 920f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.420f, BoundingBox(200f, 960f, 350f, 1120f))
        )
        val overlapRes = NudeNetDetector.filterDetectionsPure(
            detections = overlapDets,
            personDetections = listOf(sharedBox),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Clothed man standing in front of woman must NOT blur in FEMALE_ONLY", overlapRes.hasNsfwContent)
        assertTrue(
            "Man's FACE_MALE must not be overwritten to FACE_FEMALE by woman behind him",
            overlapRes.faces.any { it.label == NudeLabel.FACE_MALE && it.box.y1 >= 850f }
        )

        // Case C (IMG2 headless monkey prop): headless Porda F 0.62 + single weak covered hallucination must NOT blur
        val monkeyProp = PersonGenderBox(PersonGender.FEMALE, 0.620f, BoundingBox(80f, 560f, 780f, 1700f), 0.010f)
        val monkeyRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.450f, BoundingBox(250f, 980f, 520f, 1220f))),
            personDetections = listOf(monkeyProp),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Headless dressed prop with single weak covered cue must NOT blur", monkeyRes.hasNsfwContent)
    }

    @Test
    fun portraitAndLandscapeTileSeamClippedSliversAreDroppedLosslessly() {
        val fullW = 1080
        val fullH = 2340
        val stripH = 1357
        val botY = 982

        // BOT58 seam-sheared white T-shirt sliver [87, 982, 220, 1023] sits inside TOP58 overlap band -> drop
        assertTrue(
            "BOT58 seam sliver must be dropped because TOP58 covers it un-cut",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(87f, 982f, 220f, 1023f),
                tileX = 0, tileY = botY, tileW = fullW, tileH = fullH - botY,
                fullW = fullW, fullH = fullH, overlapMinY = botY, overlapMaxY = stripH
            )
        )

        // TOP58 bottom-seam-clipped box [716, 1136, 951, 1355] sits inside BOT58 overlap band -> drop
        assertTrue(
            "TOP58 bottom-seam clipped box must be dropped because BOT58 covers it un-cut",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(716f, 1136f, 951f, 1355f),
                tileX = 0, tileY = 0, tileW = fullW, tileH = stripH,
                fullW = fullW, fullH = fullH, overlapMinY = botY, overlapMaxY = stripH
            )
        )

        // Un-cut BOT58 detections (including 4of4 F_BR) must NEVER be dropped
        assertFalse(
            "Un-cut BOT58 box away from top seam must be kept",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(696f, 1121f, 944f, 1352f),
                tileX = 0, tileY = botY, tileW = fullW, tileH = fullH - botY,
                fullW = fullW, fullH = fullH, overlapMinY = botY, overlapMaxY = stripH
            )
        )
        assertFalse(
            "4of4 F_BR box below overlap band must be kept",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(640f, 1440f, 810f, 1590f),
                tileX = 0, tileY = botY, tileW = fullW, tileH = fullH - botY,
                fullW = fullW, fullH = fullH, overlapMinY = botY, overlapMaxY = stripH
            )
        )

        // Huge box spanning the entire overlap band must NOT be dropped
        assertFalse(
            "Large box spanning full overlap band must be kept",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(100f, 950f, 300f, 1390f),
                tileX = 0, tileY = botY, tileW = fullW, tileH = fullH - botY,
                fullW = fullW, fullH = fullH, overlapMinY = botY, overlapMaxY = stripH
            )
        )

        // Landscape horizontal split seam guard
        val lw = 2340
        val lh = 1080
        val stripW = 1357
        val rightX = 982
        assertTrue(
            "Right-tile left-seam sliver in landscape split must be dropped",
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(984f, 200f, 1040f, 400f),
                tileX = rightX, tileY = 0, tileW = lw - rightX, tileH = lh,
                fullW = lw, fullH = lh, overlapMinX = rightX, overlapMaxX = stripW
            )
        )
    }

    @Test
    fun weakBellyExposedHallucinationOnClothedShirtDoesNotBlurAtMaxSensitivity() {
        val person = PersonGenderBox(PersonGender.FEMALE, 0.556f, BoundingBox(5f, 584f, 264f, 1353f), 0.012f)
        val face = Detection(NudeLabel.FACE_FEMALE, 0.42f, BoundingBox(75f, 678f, 158f, 755f))

        // Weak 0.185 BELLY_EXPOSED hallucination on a warm-lit white T-shirt must NOT blur
        val weakRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                face,
                Detection(NudeLabel.BELLY_EXPOSED, 0.185f, BoundingBox(64f, 895f, 190f, 1021f))
            ),
            personDetections = listOf(person),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Weak 0.185 BELLY_EXPOSED hallucination on clothed shirt must NOT blur", weakRes.hasNsfwContent)

        // Genuine 0.38 BELLY_EXPOSED (crop top / midriff) MUST blur
        val realRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                face,
                Detection(NudeLabel.BELLY_EXPOSED, 0.38f, BoundingBox(64f, 895f, 190f, 1021f))
            ),
            personDetections = listOf(person),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Genuine 0.38 BELLY_EXPOSED must blur", realRes.hasNsfwContent)
    }

    @Test
    fun facialHairAndFemaleNeckToAnkleRulesSeparateMenModestWomenAndExposedFemales() {
        // Mustache/beard rule: catches long-haired men while never flipping real women
        assertTrue("Reed Richards (0.268, st=0.245, bd=0.218) must flip to male", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.268f, 0.245f, 0.218f))
        assertTrue("Avengers shirtless bearded man (0.511, st=0.829, bd=0.889) must flip to male", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.511f, 0.829f, 0.889f))
        assertTrue("Qazi (0.40, st=0.206, bd=0.156) must flip to male", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.40f, 0.206f, 0.156f))
        assertFalse("TellyChakkar mid woman must NOT flip", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.85f, 0.007f, 0.0f))
        assertFalse("TellyChakkar right woman with shadow (bd=0.001) must NOT flip", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.80f, 0.305f, 0.001f))
        assertFalse("Reel 2 woman must NOT flip", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.88f, 0.0f, 0.042f))
        assertFalse("Reel 3 woman must NOT flip", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.83f, 0.001f, 0.075f))
        assertFalse("Circular saree inset woman with dark hair/collar under chin (st=0.009, bd=0.411) must NOT flip", ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.255f, 0.009f, 0.411f))

        // Female neck-to-ankle exposure rule: catches all 3 Saved Reels + TellyChakkar V-necks + bare legs
        assertTrue("Reel 1 Sathyanga scoop-neck must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.307f, 0.553f, 0.576f, 0.103f, 0f))
        assertTrue("Reel 2 Telly talkies scoop-neck must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.973f, 0.730f, 0.599f, 0.192f, 0f))
        assertTrue("Reel 3 Iman Vellani spaghetti straps must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.426f, 0.307f, 0.316f, 0.686f, 0f))
        assertTrue("TellyChakkar mid deep V-neck must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.943f, 0.820f, 0.708f, 0f, 0.016f))
        assertTrue("TellyChakkar right V-neck must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.963f, 0.386f, 0.222f, 0f, 0f))
        assertTrue("TellyChakkar right V-neck top-left NudeNet values must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.980f, 0.378f, 0.184f, 0f, 0f))
        assertTrue("Bare thighs/legs under modest top must blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.05f, 0.02f, 0.0f, 0.0f, 0.56f))

        // Rejects closed modest collars, disconnected embroidery, white pajamas, dreadlocks man, and cartoons
        assertFalse("4of4 BL modest blue top must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.308f, 0.014f, 0.0f, 0.0f, 0.139f))
        assertFalse("4of4 TL closed black collar + gold embroidery must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.062f, 0.337f, 0.386f, 0.091f, 0f))
        assertFalse("Woman behind Qazi modest blue shirt must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.675f, 0.148f, 0.107f, 0.032f, 0.003f))
        assertFalse("White pajamas modest must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.831f, 0.335f, 0.181f, 0.014f, 0.002f))
        assertFalse("Dreadlocks man in leopard jacket must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.014f, 0.218f, 0.286f, 0.190f, 0f))
        assertFalse("Ms. Marvel cartoon must NOT blur", ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.0f, 0.021f, 0.013f, 0.008f, 0f))
    }

    @Test
    fun longHairedShirtlessManWithWeakFaceFemaleAndMaleBreastExposedIsNotBlurredInFemaleOnly() {
        val longHairedManBox = PersonGenderBox(PersonGender.FEMALE, 0.62f, BoundingBox(300f, 780f, 780f, 1820f), 0.08f)
        val dets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.268f, BoundingBox(438f, 813f, 546f, 903f)),
            Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.44f, BoundingBox(380f, 1060f, 700f, 1320f)),
            Detection(NudeLabel.BELLY_EXPOSED, 0.52f, BoundingBox(400f, 1320f, 680f, 1600f))
        )

        val femaleOnly = NudeNetDetector.filterDetectionsPure(dets, listOf(longHairedManBox), GenderFilter.FEMALE_ONLY, false)
        assertFalse("Long-haired shirtless man with MALE_BREAST_EXPOSED must NOT blur in FEMALE_ONLY", femaleOnly.hasNsfwContent)
        assertTrue("His weak FACE_FEMALE must be corrected to FACE_MALE", femaleOnly.faces.any { it.label == NudeLabel.FACE_MALE })

        val maleOnly = NudeNetDetector.filterDetectionsPure(dets, listOf(longHairedManBox), GenderFilter.MALE_ONLY, false)
        assertTrue("Long-haired shirtless man MUST blur in MALE_ONLY", maleOnly.hasNsfwContent)
    }

    @Test
    fun maleOnlyBlursDetectedClothedMaleBodyNeckToAnkleAndFaceWhenEnabled() {
        val clothedMale = PersonGenderBox(PersonGender.MALE, 0.85f, BoundingBox(120f, 200f, 440f, 1200f), 0.02f)
        val maleFace = Detection(NudeLabel.FACE_MALE, 0.82f, BoundingBox(220f, 220f, 340f, 350f))
        val clothedFemale = PersonGenderBox(PersonGender.FEMALE, 0.90f, BoundingBox(580f, 200f, 920f, 1200f), 0.01f)
        val femaleFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(690f, 220f, 810f, 350f))

        val resBodyOnly = NudeNetDetector.filterDetectionsPure(
            detections = listOf(maleFace, femaleFace),
            personDetections = listOf(clothedMale, clothedFemale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = false
        )
        assertTrue("MALE_ONLY must blur clothed male body", resBodyOnly.hasNsfwContent)
        assertTrue("Male blur box must be on male column (x < 500)", resBodyOnly.mergedBlurBoxes.any { it.centerX < 500f && it.y1 >= 310f && it.y2 >= 1150f })
        assertFalse("MALE_ONLY must NEVER blur female", resBodyOnly.mergedBlurBoxes.any { it.centerX > 540f })
        assertTrue("Male face must stay visible in protectedFaces when blurFaces=false", resBodyOnly.protectedFaces.any { it.centerX < 500f })

        val resWithFaces = NudeNetDetector.filterDetectionsPure(
            detections = listOf(maleFace, femaleFace),
            personDetections = listOf(clothedMale, clothedFemale),
            genderFilter = GenderFilter.MALE_ONLY,
            blurFaces = true
        )
        assertTrue("MALE_ONLY with blurFaces=true must blur male face too", resWithFaces.faceBlurBoxes.any { it.centerX < 500f })
        assertFalse("MALE_ONLY with blurFaces=true must NOT blur female face", resWithFaces.faceBlurBoxes.any { it.centerX > 540f })
    }

    @Test
    fun oppositeGenderBelowSplitScreenVideoDoesNotClampUpperWomanHorizontally() {
        // Reel 2 (Telly talkies): talking-head woman [80, 193, 1023, 1353] directly above a Bigg Boss banner man [663, 1400, 878, 1650]
        val womanPerson = PersonGenderBox(PersonGender.FEMALE, 0.98f, BoundingBox(80f, 193f, 1023f, 1353f), 0.0f)
        val womanFace = Detection(NudeLabel.FACE_FEMALE, 0.88f, BoundingBox(314f, 504f, 786f, 1010f))
        val womanChest = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.55f, BoundingBox(380f, 1050f, 740f, 1330f))
        val manBelow = PersonGenderBox(PersonGender.MALE, 0.72f, BoundingBox(663f, 1400f, 878f, 1650f), 0.01f)
        val manFaceBelow = Detection(NudeLabel.FACE_MALE, 0.65f, BoundingBox(710f, 1410f, 830f, 1520f))

        val res = NudeNetDetector.filterDetectionsPure(
            detections = listOf(womanFace, womanChest, manFaceBelow),
            personDetections = listOf(womanPerson, manBelow),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Woman above split-screen banner must be blurred", res.hasNsfwContent)
        val box = res.mergedBlurBoxes.first()
        assertTrue("Woman's blur box must cover full chest width (not chopped by man below): $box", box.x1 <= 150f && box.x2 >= 950f)
        assertTrue("Woman's blur box must not bleed down into man below: $box", box.y2 <= 1400f)
    }

    @Test
    fun headlessCroppedTileMaleSliverDoesNotTruncateWomanBlurBox() {
        // TellyChakkar middle woman with a flat headless tile-seam Porda M sliver on a circular saree inset below her torso
        val midWoman = PersonGenderBox(PersonGender.FEMALE, 0.984f, BoundingBox(382f, 593f, 720f, 1223f), 0.0f)
        val midFace = Detection(NudeLabel.FACE_FEMALE, 0.858f, BoundingBox(438f, 751f, 653f, 970f))
        val midChest = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.52f, BoundingBox(420f, 1060f, 680f, 1210f))
        val midLower = Detection(NudeLabel.BELLY_EXPOSED, 0.45f, BoundingBox(440f, 1180f, 660f, 1220f))
        val headlessCroppedMaleSliver = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.512f,
            box = BoundingBox(410f, 1225f, 681f, 1309f),
            oppositeConfidence = 0.125f,
            fromCroppedTile = true
        )

        val res = NudeNetDetector.filterDetectionsPure(
            detections = listOf(midFace, midChest, midLower),
            personDetections = listOf(midWoman, headlessCroppedMaleSliver),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Middle woman must be blurred", res.hasNsfwContent)
        val box = res.mergedBlurBoxes.first()
        assertTrue("Middle woman's blur box must extend past headless cropped-tile sliver at y=1225: $box", box.y2 > 1400f)

        // Exact Samsung A16 window crop [105..2214]: flat cropped-tile Porda M sliver + weak circular-inset FACE_FEMALE inside it
        val flatSeamSliverWithInsetFace = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.336f,
            box = BoundingBox(407.8f, 1223.5f, 684.8f, 1284.5f),
            oppositeConfidence = 0.072f,
            fromCroppedTile = true
        )
        val insetWomanFace = Detection(NudeLabel.FACE_FEMALE, 0.256f, BoundingBox(499.7f, 1270.7f, 569.3f, 1336.8f))
        val resWithInset = NudeNetDetector.filterDetectionsPure(
            detections = listOf(midFace, midChest, midLower, insetWomanFace),
            personDetections = listOf(midWoman, flatSeamSliverWithInsetFace),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Circular saree inset woman's FACE_FEMALE must NOT be flipped to FACE_MALE by flat seam sliver", resWithInset.faces.none { it.label == NudeLabel.FACE_MALE })
        assertTrue("Middle woman must still extend past y=1400 even with inset female face: ${resWithInset.mergedBlurBoxes}", resWithInset.mergedBlurBoxes.any { it.y2 > 1400f })

        // Tiny weak FACE_MALE inside a cropped-tile circular inset below Middle Woman must NOT truncate her vertical reach
        val croppedInsetBox = PersonGenderBox(
            gender = PersonGender.FEMALE,
            confidence = 0.822f,
            box = BoundingBox(446.8f, 1138.1f, 657.2f, 1284.3f),
            oppositeConfidence = 0.04f,
            fromCroppedTile = true
        )
        val tinyWeakInsetMaleFace = Detection(NudeLabel.FACE_MALE, 0.259f, BoundingBox(500.5f, 1153.2f, 567.8f, 1218.4f))
        val resWithTinyInsetMale = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(435.9f, 631.2f, 653.1f, 840.1f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.50f, BoundingBox(420f, 940f, 680f, 1090f)),
                Detection(NudeLabel.BELLY_EXPOSED, 0.45f, BoundingBox(440f, 1060f, 660f, 1120f)),
                tinyWeakInsetMaleFace
            ),
            personDetections = listOf(
                PersonGenderBox(PersonGender.FEMALE, 0.99f, BoundingBox(356f, 474f, 716f, 1105f), 0.0f),
                croppedInsetBox
            ),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Middle woman must extend past tiny weak circular inset at y=1147: ${resWithTinyInsetMale.mergedBlurBoxes}", resWithTinyInsetMale.mergedBlurBoxes.any { it.y2 > 1400f })

        // High-confidence (0.774) tiny PiP inset face inside a full Porda M box below Middle Woman must NOT truncate her vertical reach
        val resWithHighConfPipInset = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.86f, BoundingBox(435.9f, 631.2f, 653.1f, 840.1f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.50f, BoundingBox(420f, 940f, 680f, 1090f)),
                Detection(NudeLabel.BELLY_EXPOSED, 0.45f, BoundingBox(440f, 1060f, 660f, 1120f)),
                Detection(NudeLabel.FACE_MALE, 0.774f, BoundingBox(504f, 1154f, 568f, 1215f))
            ),
            personDetections = listOf(
                PersonGenderBox(PersonGender.FEMALE, 0.99f, BoundingBox(356f, 474f, 716f, 1105f), 0.0f),
                PersonGenderBox(PersonGender.MALE, 0.70f, BoundingBox(420f, 1100f, 660f, 1410f), 0.02f)
            ),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Middle woman must extend past high-confidence tiny PiP inset at y=1154: ${resWithHighConfPipInset.mergedBlurBoxes}", resWithHighConfPipInset.mergedBlurBoxes.any { it.y2 > 1400f })
    }

    @Test
    fun shearedTopTileHalfFaceContainedInFullSameGenderFaceIsSuppressed() {
        // Exact Post 2 (Amrapali) geometry: TOP58 tile cut produced a sheared half-face whose y1=1195.6
        // was slightly above the full face's y1=1203.1 while being 95.4% contained inside the full face.
        val fullFace = Detection(NudeLabel.FACE_FEMALE, 0.870f, BoundingBox(507.8f, 1203.1f, 960.9f, 1649.2f))
        val shearedHalfFace = Detection(NudeLabel.FACE_FEMALE, 0.766f, BoundingBox(514.3f, 1195.6f, 952.6f, 1357.5f))

        val deduped = NudeNetDetector.suppressContainedSameGenderFaces(listOf(shearedHalfFace, fullFace))
        assertEquals("Only the full face should survive containment dedup", 1, deduped.size)
        assertEquals(fullFace.box, deduped.first().box)

        // Even if the sheared half-face scores slightly higher, the much fuller face still wins
        val higherConfSheared = shearedHalfFace.copy(confidence = 0.90f)
        val dedupedReversed = NudeNetDetector.suppressContainedSameGenderFaces(listOf(higherConfSheared, fullFace))
        assertEquals(1, dedupedReversed.size)
        assertEquals(fullFace.box, dedupedReversed.first().box)

        // Distinct side-by-side same-gender faces (Mahhi left + Amrapali right) must both survive
        val leftFace = Detection(NudeLabel.FACE_FEMALE, 0.85f, BoundingBox(45f, 1140f, 385f, 1520f))
        val pair = NudeNetDetector.suppressContainedSameGenderFaces(listOf(leftFace, fullFace, shearedHalfFace))
        assertEquals("Both distinct women's faces must remain", 2, pair.size)
        assertTrue(pair.any { it.box == leftFace.box })
        assertTrue(pair.any { it.box == fullFace.box })
    }

    @Test
    fun decisiveMaleBoxBeatsAmbiguousGlobalFemaleAndCoveredBlazerStaysClear() {
        // Exact Saved Post #4 (News18 Qazi Touqeer) regression:
        // GLOBAL F 0.598 (opp=0.305) vs BOT56 M 0.622 (opp=0.037)
        val ambigGlobalF = PersonGenderBox(PersonGender.FEMALE, 0.598f, BoundingBox(270f, 1280f, 728f, 1866f), 0.305f)
        val decisiveTileM = PersonGenderBox(PersonGender.MALE, 0.622f, BoundingBox(263f, 1296f, 719f, 1876f), 0.037f)
        val nmsRes = GenderPersonDetector.applyNms(listOf(ambigGlobalF, decisiveTileM))
        assertEquals(1, nmsRes.size)
        assertEquals(PersonGender.MALE, nmsRes.first().gender)

        // Even if ambiguous GLOBAL F had slightly higher raw confidence (0.630 vs 0.622), decisive M still wins
        val higherAmbigGlobalF = ambigGlobalF.copy(confidence = 0.630f)
        val nmsRes2 = GenderPersonDetector.applyNms(listOf(higherAmbigGlobalF, decisiveTileM))
        assertEquals(1, nmsRes2.size)
        assertEquals(PersonGender.MALE, nmsRes2.first().gender)

        // Clear non-cropped Porda M with dual covered blazer folds + FACE_FEMALE must remain MALE (zero blur)
        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.751f, BoundingBox(362f, 1374f, 529f, 1537f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.464f, BoundingBox(407f, 1657f, 593f, 1883f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.580f, BoundingBox(573f, 1678f, 767f, 1878f))
            ),
            personDetections = listOf(decisiveTileM),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Qazi in pink blazer must NOT be blurred in FEMALE_ONLY", filtered.hasNsfwContent)
    }

    @Test
    fun facialHairFlipUpTo086AndGhostWatermarkDetectionWork() {
        // Saved Post #5 Right Qazi (white tux): FACE_FEMALE 0.785, st=0.146, bd=0.316
        assertTrue(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.785f, 0.146f, 0.316f))
        // Real woman with chin shadow / hair (low mustache) must NOT flip
        assertFalse(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.80f, 0.05f, 0.35f))

        // Saved Post #2 faded Yung DSA watermark over bright sky: P05=149.4, P90=208.7 (span=59.3)
        assertTrue(ExposureAndFacialHairRules.isWashedOutWatermarkFace(149.4f, 208.7f))
        // Real portrait (Mahhi): P05=46.9, P90=188.1 (span=141.2)
        assertFalse(ExposureAndFacialHairRules.isWashedOutWatermarkFace(46.9f, 188.1f))
    }

    @Test
    fun shiftedPersonBoxStillCoversAngledFemaleChestLeftOfPersonBox() {
        // User screenshot 3 (Hayley Atwell) regression: pBox shifted right onto her arm while face sat left
        val face = Detection(NudeLabel.FACE_FEMALE, 0.773f, BoundingBox(524f, 838f, 581f, 892f))
        val shiftedPBox = PersonGenderBox(PersonGender.FEMALE, 0.85f, BoundingBox(537f, 830f, 719f, 1300f), 0.02f)
        val breast = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.55f, BoundingBox(545f, 940f, 650f, 1080f))

        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, breast),
            personDetections = listOf(shiftedPBox),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Angled woman must be blurred", filtered.hasNsfwContent)
        val box = filtered.mergedBlurBoxes.first()
        assertTrue("Blur box left edge must reach <= 485 to cover angled chest: $box", box.x1 <= 485f)
    }

    @Test
    fun nonHumanMaskedOrCartoonFacesRejectedWhileRealAndBwFacesPass() {
        assertFalse(ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(0.000f, 0.45f)) // Dr. Doom mask 1
        assertFalse(ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(0.095f, 0.40f)) // Dr. Doom mask 2
        assertFalse(ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(0.000f, 0.90f)) // Sk Sajit green cartoon
        assertTrue(ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(0.818f, 0.60f))  // Real color face
        assertTrue(ExposureAndFacialHairRules.isRealHumanSkinFaceMetrics(0.000f, 0.02f))  // True B&W photo
    }

    @Test
    fun ambiguousPordaFemaleWithSingleCoveredPocketCueDoesNotBlurInFemaleOnly() {
        val ambigPordaF = PersonGenderBox(PersonGender.FEMALE, 0.60f, BoundingBox(134f, 301f, 985f, 1186f), 0.18f)
        val face = Detection(NudeLabel.FACE_FEMALE, 0.784f, BoundingBox(392f, 374f, 610f, 590f))
        val pocketCue = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.42f, BoundingBox(400f, 700f, 600f, 890f))

        val filteredAmbig = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, pocketCue),
            personDetections = listOf(ambigPordaF),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Ambiguous Qazi cream jacket pocket cue must NOT blur", filteredAmbig.hasNsfwContent)

        val clearPordaF = PersonGenderBox(PersonGender.FEMALE, 0.90f, BoundingBox(134f, 301f, 985f, 1186f), 0.01f)
        val filteredClear = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, pocketCue),
            personDetections = listOf(clearPordaF),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Clear female detection must still blur", filteredClear.hasNsfwContent)
    }

    @Test
    fun applyNmsPropagatesSuppressedOppositeGenderConfidenceAndBlocksWeakCues() {
        val fullFemale = PersonGenderBox(
            gender = PersonGender.FEMALE,
            confidence = 0.833f,
            box = BoundingBox(88f, 480f, 586f, 949f),
            oppositeConfidence = 0.055f,
            fromCroppedTile = false
        )
        val tileMale = PersonGenderBox(
            gender = PersonGender.MALE,
            confidence = 0.699f,
            box = BoundingBox(103f, 568f, 588f, 961f),
            oppositeConfidence = 0.069f,
            fromCroppedTile = true
        )
        val nms = GenderPersonDetector.applyNms(listOf(fullFemale, tileMale))
        assertEquals(1, nms.size)
        assertEquals(PersonGender.FEMALE, nms[0].gender)
        assertEquals(0.699f, nms[0].oppositeConfidence, 0.0001f)

        val face = Detection(NudeLabel.FACE_FEMALE, 0.75f, BoundingBox(229f, 564f, 567f, 901f))
        val cov1 = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.35f, BoundingBox(200f, 950f, 380f, 1120f))
        val cov2 = Detection(NudeLabel.BELLY_EXPOSED, 0.35f, BoundingBox(220f, 1130f, 400f, 1260f))
        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(face, cov1, cov2),
            personDetections = nms,
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Opposite tile MALE>=0.30 must block weak covered cues", filtered.hasNsfwContent)
    }

    @Test
    fun faceToPersonAnatomyAndHighP10RejectQaziPocketAndSentryHeadOnly() {
        // Qazi cream jacket pocket hallucination
        assertFalse(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(237f, 738f, 508f, 1013f),
                BoundingBox(17f, 519f, 610f, 1257f)
            )
        )
        assertTrue(ExposureAndFacialHairRules.isWashedOutWatermarkFace(92f, 222f, 171f))
        // Sentry head-only top split-screen panel
        assertFalse(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(229f, 564f, 567f, 901f),
                BoundingBox(88f, 480f, 586f, 949f)
            )
        )
        // Real exposed female subjects (Mahhi-Amrapali p2_fs & Mampi sp3_fs)
        assertTrue(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(689f, 694f, 919f, 923f),
                BoundingBox(545f, 540f, 1067f, 1430f)
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(306f, 895f, 420f, 1008f),
                BoundingBox(131f, 827f, 495f, 1312f)
            )
        )
    }

    @Test
    fun singleSideWallOrHandDoesNotTriggerNeckToAnkleWhileTrueWomenStillPass() {
        // Alan Rickman raised hand on one side with covered collar
        assertFalse(
            ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(
                neckRatio = 0f,
                vneckRatio = 0.088f,
                deepVneckRatio = 0.123f,
                shoulderRatio = 0.495f,
                legsRatio = 0f,
                minShoulderRatio = 0f
            )
        )
        // Mahhi-Amrapali real exposed shoulders/arms/neck
        assertTrue(
            ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(
                neckRatio = 0.509f,
                vneckRatio = 0.481f,
                deepVneckRatio = 0.260f,
                shoulderRatio = 0.333f,
                legsRatio = 0f,
                minShoulderRatio = 0.246f
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(
                neckRatio = 0.082f,
                vneckRatio = 0.194f,
                deepVneckRatio = 0.207f,
                shoulderRatio = 0.36f,
                legsRatio = 0f,
                minShoulderRatio = 0.08f
            )
        )
    }

    @Test
    fun headlessBackExposureAndMonochromeSyntheticRulesWorkAccurately() {
        assertTrue(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.34f,
                lowerBackFrac = 0.20f,
                shoulderSpanFrac = 0.28f,
                legsFrac = 0f,
                bgSkinFrac = 0.05f
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.28f,
                lowerBackFrac = 0.15f,
                shoulderSpanFrac = 0.20f,
                legsFrac = 0f,
                bgSkinFrac = 0.55f
            )
        )
        // Real B&W photograph must NOT be rejected as synthetic CGI/cartoon
        assertFalse(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.34f,
                insideUniqueColors = 47,
                outerZeroDiffRatio = 0.70f,
                outerDominantBgRatio = 0.65f,
                sideZeroDiffRatio = 0.85f,
                sideTop2BinRatio = 0.85f,
                sideUniqueColors = 12,
                hasConfidentRealFace = false,
                isMonochrome = true
            )
        )
        // Flat B&W vector icon stays rejected
        assertTrue(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.90f,
                insideUniqueColors = 12,
                outerZeroDiffRatio = 0.90f,
                outerDominantBgRatio = 0.90f,
                isMonochrome = true
            )
        )
    }

    @Test
    fun cleanShavenMaleChestOverridesMisclassifiedFemaleFaceInFemaleOnly() {
        val cleanShavenFace = Detection(NudeLabel.FACE_FEMALE, 0.65f, BoundingBox(200f, 100f, 320f, 220f))
        val maleChest = Detection(NudeLabel.MALE_BREAST_EXPOSED, 0.22f, BoundingBox(170f, 270f, 350f, 410f))
        val pordaFemale = PersonGenderBox(PersonGender.FEMALE, 0.58f, BoundingBox(120f, 80f, 400f, 700f), 0.04f)
        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(cleanShavenFace, maleChest),
            personDetections = listOf(pordaFemale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Masculine chest must override clean-shaven FACE_FEMALE and stay unblurred", filtered.hasNsfwContent)
    }

    @Test
    fun matchesFaceCalibratedColorSkinAcceptsOverheadLitVNeckAndRejectsCreamAndPinkCloth() {
        // Gallery Favorites #1 & #2 (TellyChakkar right woman): shaded face vs overhead-lit bare V-neck
        assertTrue(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 179.4f,
                cb = 99.4f,
                cr = 162.3f,
                gMinusB = 36f,
                refY = 127.9f,
                refCb = 95.2f,
                refCr = 166.5f,
                refGB = 41f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        // Qazi cream jacket (pale cloth with lower Cr < 150)
        assertFalse(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 202f,
                cb = 116f,
                cr = 142f,
                gMinusB = 10f,
                refY = 170f,
                refCb = 112f,
                refCr = 150f,
                refGB = 18f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        // Cine Therapy pastel pink dupatta on warm natural face
        assertFalse(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 145f,
                cb = 128.8f,
                cr = 151f,
                gMinusB = -22f,
                refY = 133f,
                refCb = 116.4f,
                refCr = 148.7f,
                refGB = 10f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        // Antigravity Post #1 left woman bright blue V-neck
        assertTrue(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 214f,
                cb = 108.6f,
                cr = 149.1f,
                gMinusB = 25f,
                refY = 196f,
                refCb = 104.7f,
                refCr = 160.0f,
                refGB = 30f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        // Qazi shaded cream trousers (yellowish beige cloth: G-B jumps above refGB while Cr drops below refCr)
        assertFalse(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 143f,
                cb = 113f,
                cr = 142f,
                gMinusB = 22f,
                refY = 165f,
                refCb = 117f,
                refCr = 147f,
                refGB = 9f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        // Real bare legs matching face tone
        assertTrue(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 77f,
                cb = 109f,
                cr = 148f,
                gMinusB = 26f,
                refY = 77f,
                refCb = 109f,
                refCr = 148f,
                refGB = 26f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
    }

    @Test
    fun antigravityPost8DarkCloakThumbnailAndPost11DoughCookiesRejected() {
        // Post #8 (Mahek): dark hooded cloak thumbnail with warm lower edge
        assertFalse(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.03f,
                lowerBackFrac = 0.33f,
                shoulderSpanFrac = 0.10f,
                legsFrac = 0f,
                bgSkinFrac = 0f,
                centerCoreFrac = 0.14f
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.34f,
                lowerBackFrac = 0.25f,
                shoulderSpanFrac = 0.28f,
                legsFrac = 0f,
                bgSkinFrac = 0f,
                centerCoreFrac = 0.34f
            )
        )
        // Post #11: zoomed & grid gingerbread dough cookies rejected; real human faces kept
        assertTrue(
            ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(
                faceConfidence = 0.48f,
                faceFlatRatio = 0.53f,
                medCr = 152f,
                crStd = 6.0f,
                medRG = 30f,
                medGB = 20f
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(
                faceConfidence = 0.30f,
                faceFlatRatio = 0.20f,
                medCr = 143.6f,
                crStd = 3.1f,
                medRG = 26f,
                medGB = 42f
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(
                faceConfidence = 0.45f,
                faceFlatRatio = 0.19f,
                medCr = 157f,
                crStd = 9.9f,
                medRG = 38f,
                medGB = 18f
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(
                faceConfidence = 0.72f,
                faceFlatRatio = 0.45f,
                medCr = 152f,
                crStd = 5.5f,
                medRG = 32f,
                medGB = 20f
            )
        )
    }

    @Test
    fun antigravityPost6OrangeSareeTieBreakAndSeamClippedFaceDropped() {
        val pordaF = PersonGenderBox(PersonGender.FEMALE, 0.31f, BoundingBox(301f, 813f, 673f, 1302f), 0.004f)
        val breastCue = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.27f, BoundingBox(357f, 1123f, 512f, 1266f))
        val faceM = Detection(NudeLabel.FACE_MALE, 0.51f, BoundingBox(470f, 941f, 597f, 1051f))
        val faceF = Detection(NudeLabel.FACE_FEMALE, 0.32f, BoundingBox(479f, 956f, 585f, 1064f))

        val resolved = NudeNetDetector.suppressOverlappingOppositeFaces(
            faces = listOf(faceM, faceF),
            personDetections = listOf(pordaF),
            rawNsfwParts = listOf(breastCue),
            keepCloseTies = false
        )
        assertEquals(1, resolved.size)
        assertEquals(NudeLabel.FACE_FEMALE, resolved.first().label)

        // bot58 sheared face touching the interior cut seam at y=982 inside overlap band [982..1357]
        assertTrue(
            NudeNetDetector.isTileSeamClipped(
                box = BoundingBox(470f, 982f, 588f, 1051f),
                tileX = 0,
                tileY = 982,
                tileW = 1080,
                tileH = 1358,
                fullW = 1080,
                fullH = 2340,
                overlapMinY = 982,
                overlapMaxY = 1357
            )
        )
    }

    @Test
    fun antigravityPost2BlueCastAndPost10ConfirmedFemaleFeetTrigger() {
        assertTrue(ExposureAndFacialHairRules.hasStrongBlueColorCast(78.3f, 112.4f, 137.9f, 0.074f))
        assertFalse(ExposureAndFacialHairRules.hasStrongBlueColorCast(95f, 115f, 145f, 0.22f))

        val woman4PBox = PersonGenderBox(PersonGender.FEMALE, 0.35f, BoundingBox(706f, 1210f, 845f, 1445f), 0.001f)
        val woman4Face = Detection(NudeLabel.FACE_FEMALE, 0.28f, BoundingBox(730f, 1215f, 800f, 1280f))
        val feet = Detection(NudeLabel.FEET_EXPOSED, 0.17f, BoundingBox(677f, 1530f, 745f, 1598f))
        val blurred = NudeNetDetector.filterDetectionsPure(
            detections = listOf(woman4Face, feet),
            personDetections = listOf(woman4PBox),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Confirmed female with FEET_EXPOSED >= 0.16 must blur", blurred.hasNsfwContent)

        val isolatedFeet = NudeNetDetector.filterDetectionsPure(
            detections = listOf(feet),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Isolated FEET_EXPOSED without confirmed female must NOT blur", isolatedFeet.hasNsfwContent)
    }

    @Test
    fun v539AntigravityAnatomyDoughCookieWeakMaleFaceAndGymManFlicker() {
        // Post #3 (khomaa!): downward-tilted head with substantial torso below passes
        assertTrue(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(479f, 956f, 585f, 1063f),
                BoundingBox(301f, 813f, 673f, 1302f)
            )
        )
        // Qazi pocket & Sentry head-only remain rejected
        assertFalse(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(237f, 738f, 508f, 1013f),
                BoundingBox(17f, 519f, 610f, 1257f)
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(229f, 564f, 567f, 901f),
                BoundingBox(88f, 480f, 586f, 949f)
            )
        )

        // Post #9 cookies: high-conf uniform dough face & headless dough body rejected; real human body passes
        assertTrue(ExposureAndFacialHairRules.isLikelyNonHumanDoughFace(0.62f, 0.28f, 142.2f, 2.86f, 23f, 35f))
        assertTrue(ExposureAndFacialHairRules.isUniformYellowishDoughBody(0.96f, 142.3f, 3.95f, 23f, 33f))
        assertFalse(ExposureAndFacialHairRules.isUniformYellowishDoughBody(0.75f, 142.5f, 13.86f, 25f, 31f))

        // Post #4 (Pet na Kolshi): weak side-profile FACE_MALE 0.212 must NOT flip decisive Porda FEMALE 0.64/0.002
        val leftWoman = PersonGenderBox(PersonGender.FEMALE, 0.64f, BoundingBox(54f, 835f, 324f, 1832f), 0.002f)
        val weakMaleProfile = Detection(NudeLabel.FACE_MALE, 0.212f, BoundingBox(194f, 942f, 289f, 1034f))
        val breastCov = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.414f, BoundingBox(201f, 1100f, 318f, 1227f))
        val resWeak = NudeNetDetector.filterDetectionsPure(
            detections = listOf(weakMaleProfile, breastCov),
            personDetections = listOf(leftWoman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Decisive Porda FEMALE must stay FEMALE and blur against weak FACE_MALE 0.212", resWeak.hasNsfwContent)
        assertTrue(resWeak.faces.any { it.label == NudeLabel.FACE_FEMALE })

        // Strong FACE_MALE 0.35 still overrides Porda FEMALE 0.64
        val strongMale = Detection(NudeLabel.FACE_MALE, 0.35f, BoundingBox(194f, 942f, 289f, 1034f))
        val resStrong = NudeNetDetector.filterDetectionsPure(
            detections = listOf(strongMale, breastCov),
            personDetections = listOf(leftWoman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Strong FACE_MALE 0.35 must still override to MALE", resStrong.hasNsfwContent)

        // list2 shirtless gym man: weak ambiguous Porda FEMALE 0.27/0.12 + 4 covered/belly cues must stay UNBLURRED
        val gymManPBox = PersonGenderBox(PersonGender.FEMALE, 0.27f, BoundingBox(164f, 343f, 336f, 542f), 0.12f)
        val gymManFace = Detection(NudeLabel.FACE_FEMALE, 0.51f, BoundingBox(228f, 366f, 285f, 420f))
        val gymParts = listOf(
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.35f, BoundingBox(190f, 425f, 250f, 480f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.33f, BoundingBox(250f, 425f, 310f, 480f)),
            Detection(NudeLabel.BELLY_EXPOSED, 0.36f, BoundingBox(200f, 480f, 300f, 520f)),
            Detection(NudeLabel.BUTTOCKS_COVERED, 0.31f, BoundingBox(190f, 510f, 310f, 540f))
        )
        val resGym = NudeNetDetector.filterDetectionsPure(
            detections = listOf(gymManFace) + gymParts,
            personDetections = listOf(gymManPBox),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Weak ambiguous Porda FEMALE 0.27/0.12 gym man must NOT flicker blur in FEMALE_ONLY", resGym.hasNsfwContent)
    }

    @Test
    fun v540MultiWomanLegsBacksideAndSeamFaceFixes() {
        // 1. FullPersonBox unions shorter upper-torso + full-body Porda FEMALE boxes so bare legs stay covered
        val leftUpper = PersonGenderBox(PersonGender.FEMALE, 0.96f, BoundingBox(92f, 940f, 314f, 1304f), 0.007f)
        val leftFull = PersonGenderBox(PersonGender.FEMALE, 0.62f, BoundingBox(102f, 1016f, 318f, 1624f), 0.007f)
        val leftFace = Detection(NudeLabel.FACE_FEMALE, 0.72f, BoundingBox(195f, 978f, 286f, 1062f))
        val leftBreast = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.42f, BoundingBox(184f, 1104f, 340f, 1270f))

        // 2. Adjacent second woman + man on right
        val midWoman = PersonGenderBox(PersonGender.FEMALE, 0.85f, BoundingBox(348f, 1026f, 611f, 1756f), 0.001f)
        val midFace = Detection(NudeLabel.FACE_FEMALE, 0.64f, BoundingBox(415f, 1048f, 502f, 1126f))
        val midBreast = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.48f, BoundingBox(343f, 1135f, 503f, 1303f))
        val rightMan = PersonGenderBox(PersonGender.MALE, 0.95f, BoundingBox(701f, 874f, 1049f, 1295f), 0.001f)
        val rightMaleFace = Detection(NudeLabel.FACE_MALE, 0.60f, BoundingBox(746f, 923f, 856f, 1023f))

        val multi = NudeNetDetector.filterDetectionsPure(
            detections = listOf(leftFace, leftBreast, midFace, midBreast, rightMaleFace),
            personDetections = listOf(leftUpper, leftFull, midWoman, rightMan),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Both women should trigger blur", multi.hasNsfwContent)
        assertTrue("Left woman leg region must be covered by unioned fullPersonBox", multi.mergedBlurBoxes.any { it.centerX < 340f && it.y2 >= 1620f })
        assertTrue("Middle woman must also be covered", multi.mergedBlurBoxes.any { it.x2 >= 500f && it.y2 >= 1700f })
        assertFalse("Man on right must NOT be covered by blur", multi.mergedBlurBoxes.any { it.x2 > 760f })

        // 3. Headless confirmed female with low-confidence BUTTOCKS_EXPOSED (0.22f) triggers blur; isolated feet stay unblurred
        val backWoman = PersonGenderBox(PersonGender.FEMALE, 0.48f, BoundingBox(60f, 1060f, 390f, 1650f), 0.01f)
        val backButtocks = Detection(NudeLabel.BUTTOCKS_EXPOSED, 0.22f, BoundingBox(158f, 1290f, 300f, 1417f))
        val backRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(backButtocks),
            personDetections = listOf(backWoman),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Headless confirmed female with BUTTOCKS_EXPOSED 0.22 must blur", backRes.hasNsfwContent)
        assertTrue(backRes.mergedBlurBoxes.first().let { it.y1 <= 1250f && it.y2 >= 1650f })

        val isolatedFeet = NudeNetDetector.filterDetectionsPure(
            detections = listOf(Detection(NudeLabel.FEET_EXPOSED, 0.30f, BoundingBox(200f, 1700f, 320f, 1820f))),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Isolated FEET_EXPOSED without confirmed female must NOT blur", isolatedFeet.hasNsfwContent)

        // 4. suppressOverlappingOppositeFaces prefers FACE_FEMALE 0.32 over FACE_MALE 0.61 when decisive Porda FEMALE + chest cue exists
        val sareePBox = PersonGenderBox(PersonGender.FEMALE, 0.31f, BoundingBox(300f, 813f, 672f, 1301f), 0.004f)
        val sareeMale = Detection(NudeLabel.FACE_MALE, 0.61f, BoundingBox(470f, 941f, 596f, 1050f))
        val sareeFemale = Detection(NudeLabel.FACE_FEMALE, 0.32f, BoundingBox(478f, 955f, 585f, 1063f))
        val sareeChest = Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.27f, BoundingBox(317f, 1080f, 550f, 1308f))
        val resolvedFaces = NudeNetDetector.suppressOverlappingOppositeFaces(
            faces = listOf(sareeMale, sareeFemale),
            personDetections = listOf(sareePBox),
            rawNsfwParts = listOf(sareeChest)
        )
        assertEquals(1, resolvedFaces.size)
        assertEquals(NudeLabel.FACE_FEMALE, resolvedFaces.first().label)

        // 5. applyNms keeps uncropped full-body FEMALE (0.562, y2=2019) over overlapping cropped middle tile (0.755, y2=1757)
        val uncroppedFull = PersonGenderBox(PersonGender.FEMALE, 0.562f, BoundingBox(320f, 1120f, 680f, 2019f), 0.002f, fromCroppedTile = false)
        val croppedMid = PersonGenderBox(PersonGender.FEMALE, 0.755f, BoundingBox(320f, 1120f, 680f, 1757f), 0.002f, fromCroppedTile = true)
        val keptPersons = GenderPersonDetector.applyNms(listOf(croppedMid, uncroppedFull))
        assertEquals(1, keptPersons.size)
        assertEquals(2019f, keptPersons.first().box.y2, 0.5f)
        assertFalse(keptPersons.first().fromCroppedTile)

        // 6. isVerticalTileSeamSliver drops midR 68px edge sliver while keeping real interior person
        assertTrue(
            GenderPersonDetector.isVerticalTileSeamSliver(
                box = BoundingBox(453f, 1586f, 521f, 1774f),
                tileX = 453,
                tileRight = 1080,
                overlapMinX = 453.6f,
                overlapMaxX = 626.4f
            )
        )
        assertFalse(
            GenderPersonDetector.isVerticalTileSeamSliver(
                box = BoundingBox(603f, 1349f, 782f, 1579f),
                tileX = 453,
                tileRight = 1080,
                overlapMinX = 453.6f,
                overlapMaxX = 626.4f
            )
        )

        // 7. updateTrackedBoxes evicts stale B&W box when FACE_MALE 0.50f appears inside it (IoU < 0.08)
        val staleTracked = mutableListOf(
            com.savegaze.service.BlurTrackerRules.TrackedBox(
                box = BoundingBox(450f, 1104f, 1127f, 1979f),
                lastSeenMs = 1_000L
            )
        )
        val maleFaceInside = Detection(NudeLabel.FACE_MALE, 0.50f, BoundingBox(746f, 1120f, 856f, 1220f))
        val afterEvict = com.savegaze.service.BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = staleTracked,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = listOf(maleFaceInside),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_200L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertTrue("Stale B&W box containing FACE_MALE 0.50 must be evicted", afterEvict.isEmpty())

        // 8. Ponytail-split bare back passes isHeadlessFemaleBackOrBodyExposed while high-skin background rejects
        assertTrue(
            com.savegaze.util.ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.13f,
                lowerBackFrac = 0.22f,
                shoulderSpanFrac = 0.37f,
                legsFrac = 0f,
                bgSkinFrac = 0.05f,
                centerCoreFrac = 0.15f
            )
        )
        assertFalse(
            com.savegaze.util.ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.13f,
                lowerBackFrac = 0.22f,
                shoulderSpanFrac = 0.37f,
                legsFrac = 0f,
                bgSkinFrac = 0.50f,
                centerCoreFrac = 0.15f
            )
        )

        // 9. Multi-woman filterDetectionsPure with 4 female clusters emits 4 separate blur boxes
        val fourWomenPersons = listOf(
            PersonGenderBox(PersonGender.FEMALE, 0.90f, BoundingBox(50f, 100f, 220f, 450f), 0.01f),
            PersonGenderBox(PersonGender.FEMALE, 0.92f, BoundingBox(280f, 100f, 450f, 450f), 0.01f),
            PersonGenderBox(PersonGender.FEMALE, 0.88f, BoundingBox(520f, 100f, 690f, 450f), 0.01f),
            PersonGenderBox(PersonGender.FEMALE, 0.85f, BoundingBox(760f, 100f, 940f, 450f), 0.01f)
        )
        val fourWomenDets = listOf(
            Detection(NudeLabel.FACE_FEMALE, 0.80f, BoundingBox(100f, 110f, 170f, 180f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.55f, BoundingBox(90f, 210f, 180f, 290f)),
            Detection(NudeLabel.FACE_FEMALE, 0.82f, BoundingBox(330f, 110f, 400f, 180f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.52f, BoundingBox(320f, 210f, 410f, 290f)),
            Detection(NudeLabel.FACE_FEMALE, 0.78f, BoundingBox(570f, 110f, 640f, 180f)),
            Detection(NudeLabel.FEET_EXPOSED, 0.40f, BoundingBox(570f, 380f, 640f, 440f)),
            Detection(NudeLabel.FACE_FEMALE, 0.76f, BoundingBox(810f, 110f, 880f, 180f)),
            Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.48f, BoundingBox(800f, 210f, 890f, 290f))
        )
        val fourWomenResult = NudeNetDetector.filterDetectionsPure(
            detections = fourWomenDets,
            personDetections = fourWomenPersons,
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertEquals(4, fourWomenResult.mergedBlurBoxes.size)
    }

    @Test
    fun v546WoodWallDiscountAndDuplicateFaceCutoutSuppression() {
        // 1. Background-matched wood wall shoulder zeroes Qazi's false shoulder match while keeping Kashish's real bare shoulder
        assertEquals(
            0f,
            com.savegaze.util.ExposureAndFacialHairRules.discountBackgroundMatchedShoulder(0.493f, 0.616f),
            0.0001f
        )
        assertEquals(
            0.478f,
            com.savegaze.util.ExposureAndFacialHairRules.discountBackgroundMatchedShoulder(0.478f, 0.0f),
            0.0001f
        )

        // 2. Cream/beige jacket against high-skin wood wall background (bg=0.831) must not trigger headless bare-back blur
        assertFalse(
            com.savegaze.util.ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.43f,
                lowerBackFrac = 0.537f,
                shoulderSpanFrac = 0.525f,
                legsFrac = 0.879f,
                bgSkinFrac = 0.831f,
                centerCoreFrac = 0.432f
            )
        )

        // 3. Kashish Kapoor duplicate shifted global face (0.21) is dropped in favor of sharp crop face (0.80)
        val sharpFace = Detection(NudeLabel.FACE_FEMALE, 0.80f, BoundingBox(229f, 1382f, 289f, 1438f))
        val shiftedLowConfFace = Detection(NudeLabel.FACE_FEMALE, 0.21f, BoundingBox(219f, 1404f, 304f, 1498f))
        val deduped = NudeNetDetector.suppressContainedSameGenderFaces(listOf(shiftedLowConfFace, sharpFace))
        assertEquals(1, deduped.size)
        assertEquals(sharpFace.box, deduped.first().box)

        // Protected face cutout in filterDetectionsPure uses only sharp jawline face, never covering upper chest
        val filtered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                sharpFace,
                shiftedLowConfFace,
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.72f, BoundingBox(208f, 1479f, 274f, 1540f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.83f, BoundingBox(131f, 1335f, 367f, 1747f), 0.0f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertEquals(1, filtered.protectedFaces.size)
        assertTrue("Protected face bottom must stop at jawline (<= 1430), got ${filtered.protectedFaces.first()}", filtered.protectedFaces.first().y2 <= 1430f)
    }

    @Test
    fun v551LockupIpCollegeAndQaziFixes() {
        // 1. Weak cropped-tile M (0.29/0.20) must not poison decisive uncropped F (0.84/0.01) (Nehal Chudasama)
        val nehalUncropped = PersonGenderBox(PersonGender.FEMALE, 0.84f, BoundingBox(666f, 1063f, 928f, 1445f), 0.01f, fromCroppedTile = false)
        val weakCroppedMale = PersonGenderBox(PersonGender.MALE, 0.29f, BoundingBox(736f, 1064f, 932f, 1313f), 0.20f, fromCroppedTile = true)
        val nehalNms = GenderPersonDetector.applyNms(listOf(nehalUncropped, weakCroppedMale))
        assertEquals(1, nehalNms.size)
        assertEquals(PersonGender.FEMALE, nehalNms[0].gender)
        assertEquals(0.01f, nehalNms[0].oppositeConfidence, 0.0001f)

        // 2. Kashish chest-shifted weak global ghost face dropped & never emits a chest protectedFaces hole
        val kashishSharp = Detection(NudeLabel.FACE_FEMALE, 0.81f, BoundingBox(228f, 425f, 287f, 480f))
        val kashishChestGhost = Detection(NudeLabel.FACE_FEMALE, 0.19f, BoundingBox(216f, 466f, 308f, 563f))
        val kashishDedup = NudeNetDetector.suppressContainedSameGenderFaces(listOf(kashishChestGhost, kashishSharp))
        assertEquals(1, kashishDedup.size)
        assertEquals(kashishSharp.box, kashishDedup[0].box)

        // Even if ghost flipped to opposite gender (FACE_MALE), protectedFaces must not cut a hole on her chest
        val kashishMaleGhost = Detection(NudeLabel.FACE_MALE, 0.19f, BoundingBox(216f, 466f, 308f, 563f))
        val kashishFiltered = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                kashishSharp,
                kashishMaleGhost,
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.70f, BoundingBox(207f, 522f, 274f, 585f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.93f, BoundingBox(127f, 379f, 349f, 803f), 0.0f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Weak chest ghost must not emit a protectedFaces cutout hole", kashishFiltered.protectedFaces.none { it.y2 > 500f })

        // 3. Giant background sunglasses man floating far above Qazi rejected by anatomy & Step 2.5 merge
        val bgGiantFace = BoundingBox(655f, 387f, 1013f, 733f)
        val qaziBody = BoundingBox(542f, 954f, 925f, 1773f)
        assertFalse(ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(bgGiantFace, qaziBody))
        val mergedGiantRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.35f, bgGiantFace),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.50f, BoundingBox(620f, 1180f, 790f, 1340f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.78f, qaziBody, 0.05f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Giant background face floating 221px above Qazi must not merge into his torso", mergedGiantRes.hasNsfwContent)

        // 4. Close-tie overridden MALE:0.44/0.55 Porda box with single weak FEMALE_BREAST_COVERED stays unblurred
        val closeTieMale = PersonGenderBox(PersonGender.MALE, 0.44f, BoundingBox(558f, 939f, 897f, 1807f), 0.55f)
        val qaziTieRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.80f, BoundingBox(649f, 1023f, 746f, 1119f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.42f, BoundingBox(620f, 1180f, 790f, 1340f))
            ),
            personDetections = listOf(closeTieMale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Close-tie MALE:0.44/0.55 with single weak jacket fold must stay unblurred", qaziTieRes.hasNsfwContent)

        // 5. Shaded cream trousers, wood-wall arm strip, and hair-draped deep V-neck rules
        assertFalse(
            ExposureAndFacialHairRules.matchesFaceCalibratedColorSkin(
                yLuma = 124f,
                cb = 106.4f,
                cr = 146.7f,
                gMinusB = 32f,
                refY = 150.8f,
                refCb = 113.2f,
                refCr = 150.2f,
                refGB = 16f,
                useStageLit = false,
                faceIsWarmNatural = true
            )
        )
        assertTrue(ExposureAndFacialHairRules.isArmStripBackgroundWall(0.32f))
        assertFalse(ExposureAndFacialHairRules.isArmStripBackgroundWall(0.18f))
        assertTrue(ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.143f, 0.656f, 0.730f, 0.009f, 0.007f))

        // 6. Wide portrait Reel without split boundary (IP College) extends past torso pBox; split-screen clamps
        assertFalse(
            NudeNetDetector.shouldClampWideTorsoOnly(
                isWideSplitScreenSubject = true,
                hasFullPersonWidth = true,
                hasBitmap = true,
                hasSplitBoundaryBelowPBox = false
            )
        )
        assertTrue(
            NudeNetDetector.shouldClampWideTorsoOnly(
                isWideSplitScreenSubject = true,
                hasFullPersonWidth = true,
                hasBitmap = true,
                hasSplitBoundaryBelowPBox = true
            )
        )
    }

    @Test
    fun v552ZankSplitScreenArmorAndCgiFixes() {
        // 1. Uncropped Porda MALE 0.40/0.00 must NOT be overridden by covered-only FEMALE_BREAST_COVERED (US Agent)
        val usAgentMale = PersonGenderBox(PersonGender.MALE, 0.40f, BoundingBox(360f, 890f, 770f, 1780f), 0.00f, fromCroppedTile = false)
        val usAgentRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.61f, BoundingBox(534f, 927f, 655f, 1041f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.53f, BoundingBox(475f, 1100f, 603f, 1200f))
            ),
            personDetections = listOf(usAgentMale),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Uncropped Porda MALE 0.40/0.00 with covered-only chest box must stay unblurred", usAgentRes.hasNsfwContent)

        // 2. Shadowed-chin off-shoulder woman (p1_t8) blurs; modest embroidered kurti (p1_end2) stays unblurred
        assertTrue(ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.044f, 0.343f, 0.516f, 0.186f, 0f))
        assertFalse(ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(0.013f, 0.451f, 0.626f, 0.108f, 0f))

        // 3. Smooth 3D shirtless male CGI torso & 3D medical pink liver cells are rejected while real photos pass
        assertTrue(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.882f,
                insideUniqueColors = 48,
                outerZeroDiffRatio = 0.25f,
                outerDominantBgRatio = 0.20f,
                hasConfidentRealFace = false
            )
        )
        assertFalse(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.547f,
                insideUniqueColors = 81,
                outerZeroDiffRatio = 0.25f,
                outerDominantBgRatio = 0.20f,
                hasConfidentRealFace = false
            )
        )
        assertTrue(SyntheticImageRules.isLikelyMedicalOrCellIllustration(0.053f, 0.156f, 0.593f))
        assertFalse(SyntheticImageRules.isLikelyMedicalOrCellIllustration(0.016f, 0.001f, 0.547f))

        // 4. Orphan UNKNOWN BUTTOCKS_EXPOSED 0.28 stays unblurred (sitting tan dog); headless confirmed FEMALE 0.22 blurs
        val orphanDogRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(Detection(NudeLabel.BUTTOCKS_EXPOSED, 0.28f, BoundingBox(129f, 1335f, 241f, 1549f))),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Orphan UNKNOWN BUTTOCKS_EXPOSED 0.28 must stay unblurred", orphanDogRes.hasNsfwContent)
        val confirmedFemaleBackRes = NudeNetDetector.filterDetectionsPure(
            detections = listOf(Detection(NudeLabel.BUTTOCKS_EXPOSED, 0.22f, BoundingBox(158f, 1290f, 300f, 1417f))),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.78f, BoundingBox(120f, 960f, 340f, 1650f), 0.01f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertTrue("Headless confirmed FEMALE BUTTOCKS_EXPOSED 0.22 must still blur", confirmedFemaleBackRes.hasNsfwContent)

        // 5. Split-screen half-panel cut detects bottomHalfCut while top half stays static
        val sig1 = IntArray(196) { 0xFF606060.toInt() }
        val sig2 = sig1.copyOf()
        for (i in 98 until 196) sig2[i] = 0xFF2080E0.toInt()
        val halfCut = com.savegaze.service.BlurTrackerRules.analyzeScreenChange(sig1, sig2)
        assertFalse(halfCut.isSceneCut)
        assertFalse(halfCut.topHalfCut)
        assertTrue(halfCut.bottomHalfCut)

        // 6. Confirmed-male temporal memory suppresses top reactor man wobble while preserving bottom Rakhi blur
        val confirmedMales = mutableListOf<com.savegaze.service.BlurTrackerRules.ConfirmedMaleRegion>()
        val topManBox = BoundingBox(81f, 189f, 973f, 902f)
        val rakhiBox = BoundingBox(102f, 954f, 953f, 1701f)
        com.savegaze.service.BlurTrackerRules.updateConfirmedMaleRegions(
            regions = confirmedMales,
            personBoxes = listOf(PersonGenderBox(PersonGender.MALE, 0.95f, topManBox, 0.00f)),
            faces = emptyList(),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_000L,
            isSceneCut = false
        )
        val keptAfterMaleMem = com.savegaze.service.BlurTrackerRules.filterCandidatesAgainstConfirmedMales(
            candidates = listOf(topManBox, rakhiBox),
            explicitFemaleParts = emptyList(),
            confirmedMales = confirmedMales,
            genderFilter = GenderFilter.FEMALE_ONLY,
            now = 2_500L
        )
        assertEquals(listOf(rakhiBox), keptAfterMaleMem)

        // 7. clampAwayFromOppositeGender must NOT slice bottom-panel Rakhi at x=540 due to top-panel bearded man
        val clampedRakhi = NudeNetDetector.clampAwayFromOppositeGender(
            box = BoundingBox(25f, 1353f, 1016f, 1997f),
            subjectCenterX = 520f,
            protectedMinX = 250f,
            protectedMaxX = 760f,
            oppositeClusters = listOf(NudeNetDetector.PersonCluster().apply {
                personBoxes.add(PersonGenderBox(PersonGender.MALE, 0.95f, BoundingBox(81f, 189f, 973f, 902f), 0.00f))
            }),
            oppositeFaces = listOf(Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(373f, 299f, 686f, 559f))),
            splitSeamY = 939f
        )
        assertEquals(25f, clampedRakhi.x1, 0.5f)
        assertEquals(1016f, clampedRakhi.x2, 0.5f)

        // 8. Yellow 3D fat globules illustration caught even without purple nuclei & 3D side male caught
        assertTrue(SyntheticImageRules.isLikelyMedicalOrCellIllustration(0f, 0.556f, 0.601f))
        assertTrue(SyntheticImageRules.isLikelyMedicalOrCellIllustration(0f, 0.284f, 0.528f))
        assertTrue(
            SyntheticImageRules.isLikelySynthetic(
                insideFlatRatio = 0.784f,
                insideUniqueColors = 66,
                outerZeroDiffRatio = 0.25f,
                outerDominantBgRatio = 0.20f,
                hasConfidentRealFace = false
            )
        )

        // 9. Top-panel FACE_MALE ConfirmedMaleRegion clamps y2 <= screenH*0.50f, and updateTrackedBoxes keeps bottom Rakhi
        val splitMales = mutableListOf<com.savegaze.service.BlurTrackerRules.ConfirmedMaleRegion>()
        com.savegaze.service.BlurTrackerRules.updateConfirmedMaleRegions(
            regions = splitMales,
            personBoxes = emptyList(),
            faces = listOf(Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(373f, 299f, 686f, 559f))),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_000L,
            isSceneCut = false
        )
        assertTrue("Top-panel male region must clamp to top half, got ${splitMales.first().box}", splitMales.first().box.y2 <= 1170f)

        val trackedSplit = mutableListOf(
            com.savegaze.service.BlurTrackerRules.TrackedBox(
                box = BoundingBox(25f, 1350f, 1016f, 1990f),
                lastSeenMs = 1_000L
            )
        )
        val afterOppCheck = com.savegaze.service.BlurTrackerRules.updateTrackedBoxes(
            trackedBoxes = trackedSplit,
            candidateBoxes = emptyList(),
            matchingFaces = emptyList(),
            oppositeFaces = listOf(Detection(NudeLabel.FACE_MALE, 0.85f, BoundingBox(373f, 299f, 686f, 559f))),
            screenW = 1080f,
            screenH = 2340f,
            now = 1_200L,
            isStaticScreen = false,
            isSceneCut = false,
            didScroll = false,
            isCleanWindowCapture = true
        )
        assertEquals("Top-panel male face must not delete bottom-panel Rakhi tracked box", 1, afterOppCheck.size)
    }

    @Test
    fun v553CleanShavedMaleChestDifferentiationAndStaticFreezeFix() {
        // 1. Bare masculine pec metrics: vikas.h hustle grid, color, and B&W pass; deep under-fold or cleavage shadow fails
        assertTrue(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.10f,
                pecSurfaceFrac = 0.968f,
                hasAbdomenContinuity = true,
                underFoldRatio = 1.055f,
                abdomenLumaDiff = 8.7f,
                sternumRatio = 1.055f,
                hasMaleOrBellySupport = true
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.13f,
                pecSurfaceFrac = 0.90f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.982f,
                abdomenLumaDiff = 34.0f,
                sternumRatio = 0.918f,
                hasMaleOrBellySupport = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.05f,
                pecSurfaceFrac = 0.92f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.72f,
                abdomenLumaDiff = 10f,
                sternumRatio = 0.96f,
                hasMaleOrBellySupport = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.05f,
                pecSurfaceFrac = 0.92f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.92f,
                abdomenLumaDiff = 10f,
                sternumRatio = 0.79f,
                hasMaleOrBellySupport = true
            )
        )

        // 2. Closed crew-neck shirt metrics: Jefferyzang rejected; Harry Khalifa bikini and crop-top kept
        assertTrue(
            ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
                chestCoreSkinFrac = 0.0f,
                centerMidriffSkinFrac = 0.0f,
                hasLowerOrMidriffCue = false
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
                chestCoreSkinFrac = 0.03f,
                centerMidriffSkinFrac = 0.093f,
                hasLowerOrMidriffCue = false
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
                chestCoreSkinFrac = 0.206f,
                centerMidriffSkinFrac = 0.549f,
                hasLowerOrMidriffCue = false
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
                chestCoreSkinFrac = 0.08f,
                centerMidriffSkinFrac = 0.005f,
                hasLowerOrMidriffCue = false
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isClosedShirtOrMasculineClothedPecMetrics(
                chestCoreSkinFrac = 0.0f,
                centerMidriffSkinFrac = 0.0f,
                hasLowerOrMidriffCue = true
            )
        )

        // 3. Clean-shaved FACE_MALE + Porda MALE resolves close face ties (0.409 vs 0.457 and 0.314 vs 0.427)
        val vhPorda = PersonGenderBox(PersonGender.MALE, 0.66f, BoundingBox(299f, 125f, 764f, 879f), 0.01f)
        val vhResolved = NudeNetDetector.suppressOverlappingOppositeFaces(
            faces = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.457f, BoundingBox(447f, 206f, 619f, 362f)),
                Detection(NudeLabel.FACE_MALE, 0.409f, BoundingBox(447f, 208f, 619f, 362f))
            ),
            personDetections = listOf(vhPorda)
        )
        assertEquals(1, vhResolved.size)
        assertEquals(NudeLabel.FACE_MALE, vhResolved.first().label)

        val jzPorda = PersonGenderBox(PersonGender.MALE, 0.37f, BoundingBox(355f, 560f, 877f, 1815f), 0.164f)
        val jzResolved = NudeNetDetector.suppressOverlappingOppositeFaces(
            faces = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.427f, BoundingBox(477f, 675f, 665f, 820f)),
                Detection(NudeLabel.FACE_MALE, 0.314f, BoundingBox(478f, 672f, 676f, 821f))
            ),
            personDetections = listOf(jzPorda)
        )
        assertEquals(1, jzResolved.size)
        assertEquals(NudeLabel.FACE_MALE, jzResolved.first().label)

        // 4. Dual left+right FEMALE_BREAST_COVERED boxes must not count as 2 distinct cues on headless/ambiguous torso
        val dualCovOnlyHeadless = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.48f, BoundingBox(300f, 900f, 520f, 1140f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.45f, BoundingBox(530f, 900f, 760f, 1140f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.FEMALE, 0.45f, BoundingBox(260f, 620f, 820f, 1750f), 0.10f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Dual FEMALE_BREAST_COVERED < 0.60 without a distinct second cue must not blur headless torso", dualCovOnlyHeadless.hasNsfwContent)

        val dualCovOnlyUnknown = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.48f, BoundingBox(300f, 900f, 520f, 1140f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.45f, BoundingBox(530f, 900f, 760f, 1140f))
            ),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Dual FEMALE_BREAST_COVERED < 0.68 without a distinct second cue must not blur unknown cluster", dualCovOnlyUnknown.hasNsfwContent)

        // 5. Master Oogway olive-amber 3D CGI rejected by extended isUniformYellowishDoughBody rule
        assertTrue(
            ExposureAndFacialHairRules.isUniformYellowishDoughBody(
                warmSkinFrac = 0.977f,
                medCr = 134.3f,
                crStd = 7.96f,
                medRG = 11f,
                medGB = 14f
            )
        )
        // Normal warm human skin must NOT match dough/olive CGI rule
        assertFalse(
            ExposureAndFacialHairRules.isUniformYellowishDoughBody(
                warmSkinFrac = 0.90f,
                medCr = 148.5f,
                crStd = 6.2f,
                medRG = 22f,
                medGB = 14f
            )
        )

        // 6. Headless shirtless Porda MALE with BELLY_EXPOSED >= 0.40 stays MALE despite FEMALE_BREAST_EXPOSED
        val headlessShirtlessMale = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FEMALE_BREAST_EXPOSED, 0.49f, BoundingBox(360f, 380f, 520f, 520f)),
                Detection(NudeLabel.BELLY_EXPOSED, 0.63f, BoundingBox(420f, 580f, 640f, 800f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.MALE, 0.36f, BoundingBox(276f, 160f, 753f, 891f), 0.12f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Headless shirtless Porda MALE (0.36/0.12) with bare belly must stay unblurred", headlessShirtlessMale.hasNsfwContent)
    }

    @Test
    fun v554AntigravityFalseBlurFixes() {
        // 1. Strict flat-pec check passes clean-shaved shirtless male (vikas.h hustle) even with Porda+FACE_FEMALE,
        //    while rejecting female under-fold shadow, cleavage shadow, or single pec without partner
        assertTrue(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 0.98f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.934f,
                abdomenLumaDiff = 4.3f,
                sternumRatio = 1.010f,
                hasMaleOrBellySupport = true,
                requireStrictFlat = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 0.98f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.80f,
                abdomenLumaDiff = 4.3f,
                sternumRatio = 1.010f,
                hasMaleOrBellySupport = true,
                requireStrictFlat = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 0.98f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.934f,
                abdomenLumaDiff = 4.3f,
                sternumRatio = 0.84f,
                hasMaleOrBellySupport = true,
                requireStrictFlat = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 0.98f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.934f,
                abdomenLumaDiff = 4.3f,
                sternumRatio = null,
                hasMaleOrBellySupport = true,
                requireStrictFlat = true
            )
        )

        // 2. Facial hair rules catch laughing bearded reactor & hand-over-mustache reactor without flipping women
        assertTrue(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.783f, 0.49f, 0.25f))
        assertTrue(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.60f, 0.07f, 0.40f))
        assertFalse(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.255f, 0.009f, 0.411f))
        assertFalse(ExposureAndFacialHairRules.hasLikelyMaleFacialHair(0.70f, 0.0f, 0.06f))

        // 3. Master Oogway olive-amber 3D CGI rejected without rejecting real human warm skin
        assertTrue(ExposureAndFacialHairRules.isUniformYellowishDoughBody(0.903f, 142.86f, 9.57f, 25f, 27f))
        assertFalse(ExposureAndFacialHairRules.isUniformYellowishDoughBody(0.75f, 142.5f, 13.86f, 25f, 31f))

        // 4. Side-hand BELLY_EXPOSED beside lying face with no person box (Gullu in bed) must not blur
        val gulluSideHand = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FACE_FEMALE, 0.60f, BoundingBox(617f, 805f, 898f, 1081f)),
                Detection(NudeLabel.BELLY_EXPOSED, 0.30f, BoundingBox(107f, 970f, 300f, 1184f))
            ),
            personDetections = emptyList(),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Side-hand BELLY_EXPOSED beside lying face without pBox must not blur", gulluSideHand.hasNsfwContent)

        // 5. Single-pec fallback when adjacent sternum/chest strip is flat bare skin (motion-blurred vikas.h hustle frame)
        assertTrue(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 1.00f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.939f,
                abdomenLumaDiff = 12.1f,
                sternumRatio = null,
                hasMaleOrBellySupport = false,
                adjacentChestFlat = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 1.00f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.84f,
                abdomenLumaDiff = 12.1f,
                sternumRatio = null,
                hasMaleOrBellySupport = false,
                adjacentChestFlat = true
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.12f,
                pecSurfaceFrac = 1.00f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.939f,
                abdomenLumaDiff = 12.1f,
                sternumRatio = null,
                hasMaleOrBellySupport = false,
                adjacentChestFlat = false
            )
        )

        // 6. Master Oogway shifted frame dough check & headless clear Porda MALE dual covered-chest hallucinations
        assertTrue(ExposureAndFacialHairRules.isUniformYellowishDoughBody(0.91f, 146.0f, 10.2f, 28f, 29f))
        val headlessClearMaleDualCov = NudeNetDetector.filterDetectionsPure(
            detections = listOf(
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.64f, BoundingBox(552f, 909f, 837f, 1163f)),
                Detection(NudeLabel.FEMALE_BREAST_COVERED, 0.56f, BoundingBox(325f, 932f, 588f, 1164f))
            ),
            personDetections = listOf(PersonGenderBox(PersonGender.MALE, 0.41f, BoundingBox(365f, 588f, 891f, 1758f), 0.09f)),
            genderFilter = GenderFilter.FEMALE_ONLY,
            blurFaces = false
        )
        assertFalse("Headless clear Porda MALE (0.41/0.09) with dual covered-chest hallucinations must stay unblurred", headlessClearMaleDualCov.hasNsfwContent)

        // 7. Flat clean-shaved male pec (underFold=0.842, sternum=1.012, surf=1.00, abdDiff=1.9) passes strict flat check
        assertTrue(
            ExposureAndFacialHairRules.isBareMasculinePecMetrics(
                widthToHeight = 1.13f,
                pecSurfaceFrac = 1.00f,
                hasAbdomenContinuity = true,
                underFoldRatio = 0.842f,
                abdomenLumaDiff = 1.9f,
                sternumRatio = 1.012f,
                hasMaleOrBellySupport = true,
                requireStrictFlat = true
            )
        )

        // 8. Closed crew-neck shirt with weak face ignores collar-only throat/hand skin unless bare shoulder/legs exist
        assertFalse(
            ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(
                neckRatio = 0.93f,
                vneckRatio = 0.36f,
                deepVneckRatio = 0.16f,
                shoulderRatio = 0.097f,
                legsRatio = 0f,
                ignoreCollarOnly = true
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isFemaleExposedNeckToAnkle(
                neckRatio = 0.93f,
                vneckRatio = 0.36f,
                deepVneckRatio = 0.16f,
                shoulderRatio = 0.38f,
                legsRatio = 0f,
                ignoreCollarOnly = true
            )
        )

        // 9. Waist-up split-screen clothed gingham-apron torso (low lowerBackFrac) must not trigger headless bare back
        assertFalse(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.388f,
                lowerBackFrac = 0.076f,
                shoulderSpanFrac = 0.375f,
                legsFrac = 0f,
                bgSkinFrac = 0.05f,
                centerCoreFrac = 0.375f,
                isWaistUpBox = true
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isHeadlessFemaleBackOrBodyExposed(
                upperBackFrac = 0.13f,
                lowerBackFrac = 0.22f,
                shoulderSpanFrac = 0.37f,
                legsFrac = 0f,
                bgSkinFrac = 0.05f,
                centerCoreFrac = 0.15f,
                isWaistUpBox = true
            )
        )

        // 10. Wide split-screen portrait (Rakhi Sawant head-turn) passes anatomy while Qazi pocket remains rejected
        assertTrue(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(310f, 1156f, 558f, 1420f),
                BoundingBox(67f, 935f, 925f, 1656f),
                splitSeamY = 935f
            )
        )
        assertTrue(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(361f, 1126f, 628f, 1396f),
                BoundingBox(92f, 932f, 948f, 1670f)
            )
        )
        assertFalse(
            ExposureAndFacialHairRules.isValidFaceToPersonAnatomy(
                BoundingBox(237f, 738f, 508f, 1013f),
                BoundingBox(17f, 519f, 610f, 1257f)
            )
        )
    }
}
