package com.savegaze.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class SceneSafetyScores(
    val nsfl: Float,
    val nsfw: Float,
    val sfw: Float
)

data class IntimateSignals(
    val triggered: Boolean,
    val instant: Boolean,
    val reason: String,
    val confidence: Float,
    val isKissOrBedCue: Boolean,
    val isTwoPersonFullyNudeIntimate: Boolean = false
)

/**
 * Pure decision logic combining visual classifier scores, NudeNet cues,
 * close-up kissing/embrace geometry, and audio moaning scores.
 * Separated from Android/ONNX runtime for JVM unit testing.
 */
object IntimateSceneRules {

    private val EXPLICIT_NUDITY_LABELS = setOf(
        NudeLabel.FEMALE_GENITALIA_EXPOSED,
        NudeLabel.MALE_GENITALIA_EXPOSED,
        NudeLabel.FEMALE_BREAST_EXPOSED,
        NudeLabel.BUTTOCKS_EXPOSED,
        NudeLabel.ANUS_EXPOSED
    )

    private val SEMI_NUDE_LABELS = setOf(
        NudeLabel.FEMALE_BREAST_COVERED,
        NudeLabel.FEMALE_GENITALIA_COVERED,
        NudeLabel.BUTTOCKS_COVERED,
        NudeLabel.BELLY_EXPOSED,
        NudeLabel.MALE_BREAST_EXPOSED
    )

    private fun deduplicateOverlappingFaces(faces: List<Detection>): List<Detection> {
        if (faces.size <= 1) return faces
        val kept = mutableListOf<Detection>()
        for (cand in faces.sortedByDescending { it.confidence }) {
            val isDuplicate = kept.any { ex ->
                val avgW = (ex.box.width + cand.box.width) / 2f
                val maxH = max(ex.box.height, cand.box.height)
                val vDiff = abs(ex.box.centerY - cand.box.centerY)
                val dist = hypot(ex.box.centerX - cand.box.centerX, ex.box.centerY - cand.box.centerY)
                cand.box.iou(ex.box) > 0.35f || (avgW > 1f && dist < avgW * 0.30f && vDiff < maxH * 0.30f)
            }
            if (!isDuplicate) kept.add(cand)
        }
        return kept
    }

    fun hasCloseUpKissingOrEmbrace(
        faces: List<Detection>,
        personBoxes: List<PersonGenderBox>,
        screenW: Float,
        screenH: Float
    ): Boolean {
        if (screenW <= 0f || screenH <= 0f) return false

        if (faces.size >= 2) {
            for (i in 0 until faces.size) {
                for (j in i + 1 until faces.size) {
                    val f1 = faces[i]
                    val f2 = faces[j]
                    val minFaceH = min(f1.box.height, f2.box.height)
                    if (minFaceH < screenH * 0.045f) continue

                    val avgW = (f1.box.width + f2.box.width) / 2f
                    if (avgW <= 1f) continue

                    val hGap = max(f1.box.x1, f2.box.x1) - min(f1.box.x2, f2.box.x2)
                    val vDiff = abs(f1.box.centerY - f2.box.centerY)
                    val maxH = max(f1.box.height, f2.box.height)
                    val dist = hypot(f1.box.centerX - f2.box.centerX, f1.box.centerY - f2.box.centerY)
                    if (f1.box.iou(f2.box) > 0.35f || dist < avgW * 0.30f) continue

                    // Direct kissing / touching cheeks proximity (tight overlap/gap to prevent false triggers on distant talking heads)
                    if (hGap <= avgW * 0.08f && vDiff <= maxH * 0.55f && dist <= avgW * 1.15f) {
                        return true
                    }
                }
            }
        }

        // Overlapping horizontal / lying bodies (common in bed scenes)
        if (personBoxes.size >= 2) {
            for (i in 0 until personBoxes.size) {
                for (j in i + 1 until personBoxes.size) {
                    val p1 = personBoxes[i].box
                    val p2 = personBoxes[j].box
                    val iou = p1.iou(p2)
                    if (iou < 0.25f) continue
                    val unionW = max(p1.x2, p2.x2) - min(p1.x1, p2.x1)
                    val unionH = max(p1.y2, p2.y2) - min(p1.y1, p2.y1)
                    val horizontalBedPose = unionW >= unionH * 1.15f && max(p1.height, p2.height) >= screenH * 0.16f
                    val mixedGender = personBoxes[i].gender != personBoxes[j].gender
                    if (horizontalBedPose && (mixedGender || iou >= 0.35f)) {
                        return true
                    }
                }
            }
        }

        return false
    }

    fun isVisualUnclearForAudio(
        sceneSafety: SceneSafetyScores?,
        hasSemiNude: Boolean,
        kissOrBedCue: Boolean,
        clipKissProb: Float,
        clipMargin: Float,
        hasFreshVisual: Boolean
    ): Boolean {
        if (!hasFreshVisual) return true
        // MobileCLIP returns prob=0f, margin=-0.2f when the frame is too dark or occluded for vision
        if (clipKissProb == 0f && clipMargin <= -0.15f) return true
        val nsfwProb = sceneSafety?.nsfw ?: 0f
        return nsfwProb >= 0.18f ||
            hasSemiNude ||
            kissOrBedCue ||
            (clipKissProb >= 0.48f && clipMargin >= -0.015f)
    }

    private fun isMalePecHallucination(
        det: Detection,
        faces: List<Detection>,
        bodyDetections: List<Detection>,
        personBoxes: List<PersonGenderBox>
    ): Boolean {
        if (det.label != NudeLabel.FEMALE_BREAST_EXPOSED) return false
        val hasNearFemaleFace = faces.any { f ->
            f.label == NudeLabel.FACE_FEMALE &&
                det.box.y1 >= f.box.y1 - 20f &&
                abs(f.box.centerX - det.box.centerX) <= max(f.box.width * 2.2f, det.box.width * 1.8f)
        }
        if (hasNearFemaleFace) return false

        val insideConfidentFemalePerson = personBoxes.any { pb ->
            pb.gender == PersonGender.FEMALE &&
                pb.confidence >= 0.45f &&
                pb.confidence > pb.oppositeConfidence + 0.10f &&
                (det.box.iou(pb.box) > 0.05f ||
                    (det.box.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                        det.box.centerY in (pb.box.y1 - 16f)..(pb.box.y2 + 24f))) &&
                faces.none { f -> f.label == NudeLabel.FACE_MALE && (f.box.iou(pb.box) > 0.05f || (f.box.centerX in pb.box.x1..pb.box.x2 && f.box.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2)) } &&
                bodyDetections.none { m ->
                    m.label == NudeLabel.MALE_BREAST_EXPOSED && m.confidence >= 0.22f &&
                        (m.box.iou(pb.box) > 0.05f || (m.box.centerX in pb.box.x1..pb.box.x2 && m.box.centerY in pb.box.y1..pb.box.y2))
                }
        }
        if (insideConfidentFemalePerson) return false

        val matchesMaleChest = bodyDetections.any { mb ->
            mb.label == NudeLabel.MALE_BREAST_EXPOSED &&
                mb.confidence >= 0.22f &&
                (det.box.iou(mb.box) > 0.05f ||
                    (abs(mb.box.centerY - det.box.centerY) <= max(mb.box.height, det.box.height) * 0.85f &&
                        abs(mb.box.centerX - det.box.centerX) <= max(mb.box.width, det.box.width) * 1.8f))
        }
        if (matchesMaleChest) return true

        val underMaleFace = faces.any { fm ->
            fm.label == NudeLabel.FACE_MALE &&
                fm.confidence >= 0.15f &&
                det.box.y1 >= fm.box.y1 - 20f &&
                det.box.y1 <= fm.box.y2 + fm.box.height * 3.5f &&
                abs(det.box.centerX - fm.box.centerX) <= max(fm.box.width * 2.0f, det.box.width * 1.5f)
        }
        if (underMaleFace) return true

        return personBoxes.any { pb ->
            pb.gender == PersonGender.MALE &&
                pb.confidence >= 0.35f &&
                !pb.fromCroppedTile &&
                (det.box.iou(pb.box) > 0.05f ||
                    (det.box.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                        det.box.centerY in (pb.box.y1 - 16f)..(pb.box.y2 + min(pb.box.height * 0.15f, 40f))) ||
                    (pb.box.height <= pb.box.width * 1.45f &&
                        det.box.y1 >= pb.box.y1 - 20f &&
                        det.box.y1 <= pb.box.y2 + pb.box.height * 3.8f &&
                        abs(det.box.centerX - pb.box.centerX) <= max(pb.box.width * 1.5f, det.box.width * 1.2f)))
        }
    }

    fun isTwoPersonFullyNudeIntimate(
        faces: List<Detection>,
        bodyDetections: List<Detection>,
        personBoxes: List<PersonGenderBox>,
        nsfwProb: Float,
        kissOrBedCue: Boolean,
        explicitThresh: Float,
        clipKissProb: Float,
        clipNakedCoupleMargin: Float
    ): Boolean {
        val explicitDets = bodyDetections.filter { it.label in EXPLICIT_NUDITY_LABELS && it.confidence >= explicitThresh }
        val hasExplicit = explicitDets.isNotEmpty()
        val hasHighNsfwWithNudeCue = nsfwProb >= 0.78f && (hasExplicit || bodyDetections.any { it.label == NudeLabel.MALE_BREAST_EXPOSED })
        if (!hasExplicit && !hasHighNsfwWithNudeCue) return false

        // 1. MobileCLIP explicitly prefers naked-couple sex/bed prompts alongside explicit nudity / high NSFW
        if (clipNakedCoupleMargin >= 0.025f && clipKissProb >= 0.78f && (hasExplicit || nsfwProb >= 0.58f)) {
            return true
        }

        // 2. Mixed-gender explicit nudity requiring separate boxes and genuine 2-person or genitalia evidence
        val twoOrMorePeople = faces.size >= 2 || personBoxes.size >= 2
        val maleDets = bodyDetections.filter {
            (it.label == NudeLabel.MALE_GENITALIA_EXPOSED || it.label == NudeLabel.MALE_BREAST_EXPOSED) &&
                it.confidence >= explicitThresh
        }
        val femaleExplicitDets = explicitDets.filter {
            it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                it.label == NudeLabel.BUTTOCKS_EXPOSED
        }
        val hasSeparateMixedPair = maleDets.any { m ->
            femaleExplicitDets.any { f -> m.box.iou(f.box) < 0.35f }
        }
        val hasMaleGenitalia = maleDets.any { it.label == NudeLabel.MALE_GENITALIA_EXPOSED }
        val hasFemaleGenitalia = femaleExplicitDets.any { it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED }
        val hasFemaleIdentityCue = faces.any { it.label == NudeLabel.FACE_FEMALE } ||
            personBoxes.any { it.gender == PersonGender.FEMALE && it.confidence >= 0.35f }
        if (hasSeparateMixedPair && (hasMaleGenitalia || hasFemaleGenitalia || (twoOrMorePeople && hasFemaleIdentityCue))) {
            return true
        }

        // 3. Two or more people present with explicit nudity + intimacy/overlap/high NSFW cues
        if (twoOrMorePeople && hasExplicit) {
            val overlappingPersons = personBoxes.size >= 2 && (0 until personBoxes.size).any { i ->
                (i + 1 until personBoxes.size).any { j -> personBoxes[i].box.iou(personBoxes[j].box) >= 0.15f }
            }
            if (kissOrBedCue || explicitDets.size >= 2 || overlappingPersons || clipKissProb >= 0.72f || nsfwProb >= 0.65f) {
                return true
            }
        }

        return false
    }

    fun evaluate(
        detections: List<Detection>,
        personBoxes: List<PersonGenderBox>,
        sceneSafety: SceneSafetyScores?,
        audioScore: Float,
        audioLabel: String?,
        screenW: Float,
        screenH: Float,
        sensitivity: Float = 0.25f,
        clipKissProb: Float = 0f,
        clipMargin: Float = 0f,
        allowDarkClipFallback: Boolean = false,
        continuingIntimateScene: Boolean = false,
        hasFreshVisual: Boolean = (sceneSafety != null || clipKissProb > 0f || clipMargin != 0f),
        isSocialReel: Boolean = false,
        clipNakedCoupleSim: Float = 0f,
        clipNakedCoupleMargin: Float = -1f
    ): IntimateSignals {
        val explicitThresh = sensitivity.coerceIn(0.26f, 0.45f)
        val faces = deduplicateOverlappingFaces(detections.filter { it.label.isFace })
        val bodyDetections = detections.filter { det ->
            !det.label.isFace && faces.none { f -> det.box.iou(f.box) > 0.35f }
        }
        val effectiveBodyDetections = bodyDetections.filterNot {
            isMalePecHallucination(it, faces, bodyDetections, personBoxes)
        }
        val hasExplicit = effectiveBodyDetections.any { it.label in EXPLICIT_NUDITY_LABELS && it.confidence >= explicitThresh }
        val highExplicit = effectiveBodyDetections.any { it.label in EXPLICIT_NUDITY_LABELS && it.confidence >= 0.62f }
        val hasSemiNude = effectiveBodyDetections.any { it.label in SEMI_NUDE_LABELS && it.confidence >= sensitivity }

        val nsfwProb = sceneSafety?.nsfw ?: 0f
        val kissOrBedCue = hasCloseUpKissingOrEmbrace(faces, personBoxes, screenW, screenH)
        val twoPersonFullyNude = isTwoPersonFullyNudeIntimate(
            faces = faces,
            bodyDetections = effectiveBodyDetections,
            personBoxes = personBoxes,
            nsfwProb = nsfwProb,
            kissOrBedCue = kissOrBedCue,
            explicitThresh = explicitThresh,
            clipKissProb = clipKissProb,
            clipNakedCoupleMargin = clipNakedCoupleMargin
        )

        // 1. Explicit visual nudity confirmed by scene classifier or high NudeNet confidence
        val explicitNsfwFloor = if (continuingIntimateScene) 0.35f else 0.42f
        val rule1Triggered = if (isSocialReel) {
            hasExplicit && (nsfwProb >= 0.50f || (highExplicit && nsfwProb >= 0.35f))
        } else {
            hasExplicit && (nsfwProb >= explicitNsfwFloor || highExplicit)
        }
        if (rule1Triggered) {
            val isInstantExplicit = if (isSocialReel) {
                highExplicit && nsfwProb >= 0.65f
            } else {
                continuingIntimateScene || twoPersonFullyNude || (highExplicit && nsfwProb >= 0.45f)
            }
            return IntimateSignals(
                triggered = true,
                instant = isInstantExplicit,
                reason = if (twoPersonFullyNude) "Explicit 2-Person Nude Scene" else "Explicit Scene Detected",
                confidence = max(nsfwProb, 0.78f),
                isKissOrBedCue = kissOrBedCue,
                isTwoPersonFullyNudeIntimate = twoPersonFullyNude
            )
        }

        // 2. Strong overall NSFW/suggestive frame (never skip solo shirtless male fitness/action frames on bare SwiftFormer alone)
        val isMaleOnlyShirtlessFrame = !hasExplicit && !kissOrBedCue &&
            faces.none { it.label == NudeLabel.FACE_FEMALE } &&
            personBoxes.none { it.gender == PersonGender.FEMALE && it.confidence >= 0.40f } &&
            (faces.any { it.label == NudeLabel.FACE_MALE } ||
                personBoxes.any { it.gender == PersonGender.MALE && it.confidence >= 0.30f } ||
                bodyDetections.any { it.label == NudeLabel.MALE_BREAST_EXPOSED }) &&
            (clipKissProb < 0.74f || clipMargin < 0.023f)
        val nsfwSceneFloor = if (continuingIntimateScene) 0.65f else 0.82f
        val rule2Triggered = !isMaleOnlyShirtlessFrame && if (isSocialReel) {
            nsfwProb >= 0.90f && (hasExplicit || (kissOrBedCue && clipKissProb >= 0.80f && clipMargin >= 0.035f))
        } else {
            nsfwProb >= nsfwSceneFloor
        }
        if (rule2Triggered) {
            return IntimateSignals(
                triggered = true,
                instant = !isSocialReel && (continuingIntimateScene || twoPersonFullyNude || nsfwProb >= 0.93f),
                reason = if (twoPersonFullyNude) "Explicit 2-Person Nude Scene" else "Intimate / NSFW Scene",
                confidence = nsfwProb,
                isKissOrBedCue = kissOrBedCue,
                isTwoPersonFullyNudeIntimate = twoPersonFullyNude
            )
        }

        // 3. MobileCLIP2-S0 clothed kissing / bed / romantic embrace detector
        val hasHumanCue = faces.isNotEmpty() || personBoxes.isNotEmpty() || hasSemiNude || nsfwProb >= 0.16f
        if (isSocialReel) {
            val twoOrMorePeople = faces.size >= 2 || personBoxes.size >= 2
            val hasSoloMaleOnlyCue = !twoOrMorePeople && !kissOrBedCue &&
                personBoxes.none { it.gender == PersonGender.FEMALE && it.confidence >= 0.35f } &&
                (faces.any { it.label == NudeLabel.FACE_MALE && it.confidence >= 0.24f } ||
                    personBoxes.any { it.gender == PersonGender.MALE && it.confidence >= 0.25f })
            val hasClearSoloUprightFace = (!twoOrMorePeople && faces.any { it.confidence >= 0.30f }) || hasSoloMaleOnlyCue
            val reelClosePairClip = kissOrBedCue && clipKissProb >= 0.74f && clipMargin >= 0.010f
            val reelTwoPersonClip = twoOrMorePeople && clipKissProb >= 0.75f && clipMargin >= 0.011f
            val reelOccludedKissClip = !hasClearSoloUprightFace && clipKissProb >= 0.74f && clipMargin >= 0.011f
            val reelMergedPairKiss = !twoOrMorePeople && faces.isNotEmpty() && personBoxes.isNotEmpty() &&
                nsfwProb >= 0.30f && clipKissProb >= 0.90f && clipMargin >= 0.050f
            if (reelClosePairClip || reelTwoPersonClip || reelOccludedKissClip || reelMergedPairKiss) {
                return IntimateSignals(
                    triggered = true,
                    instant = false,
                    reason = "Intimate Scene / Kissing (CLIP)",
                    confidence = clipKissProb,
                    isKissOrBedCue = true,
                    isTwoPersonFullyNudeIntimate = twoPersonFullyNude
                )
            }
        } else {
            val closePairClip = kissOrBedCue && clipKissProb >= 0.74f && clipMargin >= 0.023f
            val humanBackedClip = hasHumanCue && clipKissProb >= 0.75f && clipMargin >= 0.025f
            val darkMovieBedClip = allowDarkClipFallback && clipKissProb >= 0.82f && clipMargin >= 0.027f
            val continueMovieClip = continuingIntimateScene && allowDarkClipFallback &&
                ((kissOrBedCue && clipKissProb >= 0.74f && clipMargin >= 0.023f) ||
                    (clipKissProb >= 0.80f && clipMargin >= 0.026f))
            if (closePairClip || humanBackedClip || darkMovieBedClip || continueMovieClip) {
                val isInstantKiss = if (continueMovieClip || twoPersonFullyNude) {
                    true
                } else if (allowDarkClipFallback) {
                    (closePairClip && clipKissProb >= 0.78f && clipMargin >= 0.028f) ||
                        (humanBackedClip && clipKissProb >= 0.86f && clipMargin >= 0.038f) ||
                        (darkMovieBedClip && clipKissProb >= 0.87f && clipMargin >= 0.038f)
                } else {
                    (closePairClip && clipKissProb >= 0.80f && clipMargin >= 0.032f) ||
                        (humanBackedClip && clipKissProb >= 0.86f && clipMargin >= 0.038f)
                }
                return IntimateSignals(
                    triggered = true,
                    instant = isInstantKiss,
                    reason = if (twoPersonFullyNude) "Explicit 2-Person Nude Scene (CLIP)" else "Intimate Scene / Kissing (CLIP)",
                    confidence = clipKissProb,
                    isKissOrBedCue = true,
                    isTwoPersonFullyNudeIntimate = twoPersonFullyNude
                )
            }
        }

        // 4. Kissing / bed pose must have real NSFW, semi-nude, or intimate audio support;
        // on social Reels, never fire before a fresh CLIP score arrives (avoids skipping smiling couples/friends on Frame 1)
        val hasFreshClipScore = hasFreshVisual && (clipKissProb > 0f || clipMargin != 0f)
        val clipClearlySafe = hasFreshClipScore && (clipKissProb < 0.74f || clipMargin < 0.023f)
        val poseTriggered = if (isSocialReel) {
            hasFreshClipScore && clipKissProb >= 0.78f && clipMargin >= 0.030f &&
                (nsfwProb >= 0.65f || (hasSemiNude && nsfwProb >= 0.78f))
        } else if (clipClearlySafe) {
            nsfwProb >= 0.65f || (hasSemiNude && nsfwProb >= 0.42f)
        } else {
            nsfwProb >= 0.36f || (nsfwProb >= 0.24f && (hasSemiNude || audioScore >= 0.35f))
        }
        if (kissOrBedCue && poseTriggered) {
            return IntimateSignals(
                triggered = true,
                instant = !isSocialReel && (twoPersonFullyNude || nsfwProb >= 0.65f || (hasSemiNude && audioScore >= 0.35f)),
                reason = "Intimate Kissing / Bed Scene",
                confidence = max(nsfwProb, 0.58f),
                isKissOrBedCue = true,
                isTwoPersonFullyNudeIntimate = twoPersonFullyNude
            )
        }

        // 5. Visual-first policy: audio triggers ONLY when visual frame is unclear (dark, occluded, missing, or borderline)
        val hasVocalLabel = !audioLabel.isNullOrBlank()
        val visualUnclear = isVisualUnclearForAudio(
            sceneSafety = sceneSafety,
            hasSemiNude = hasSemiNude,
            kissOrBedCue = kissOrBedCue,
            clipKissProb = clipKissProb,
            clipMargin = clipMargin,
            hasFreshVisual = hasFreshVisual
        )
        if (hasVocalLabel && visualUnclear && (audioScore >= 0.55f || (audioScore >= 0.35f && (nsfwProb >= 0.25f || hasSemiNude || kissOrBedCue || continuingIntimateScene)))) {
            return IntimateSignals(
                triggered = true,
                instant = continuingIntimateScene || twoPersonFullyNude,
                reason = "Intimate Audio ($audioLabel)",
                confidence = max(audioScore, nsfwProb),
                isKissOrBedCue = kissOrBedCue,
                isTwoPersonFullyNudeIntimate = twoPersonFullyNude
            )
        }

        return IntimateSignals(
            triggered = false,
            instant = false,
            reason = "",
            confidence = max(nsfwProb, audioScore),
            isKissOrBedCue = kissOrBedCue,
            isTwoPersonFullyNudeIntimate = false
        )
    }
}

/**
 * Zero-battery, zero-Screen-Cast subtitle/CC cue detector reading explicit stage captions
 * (e.g., "[moaning]", "[kissing]", "(groaning)") from Accessibility text nodes.
 */
object IntimateCaptionRules {
    private val CAPTION_REGEX = Regex(
        """[\[(]\s*(?:woman|girl|female|man|couple|both)?\s*(?:moaning|moans|kissing|making out|sexual\s+\w+|orgasm)\s*[\])]""",
        RegexOption.IGNORE_CASE
    )

    fun detectIntimateCaption(screenText: String): String? {
        if (screenText.isBlank()) return null
        val match = CAPTION_REGEX.find(screenText) ?: return null
        return match.value.trim()
    }
}

/**
 * Lightweight on-device SwiftFormer image safety classifier (`image_safety_xs.onnx`)
 * returning `[NSFL, NSFW, SFW]` probabilities for whole-frame intimate/bed scene awareness.
 */
class IntimateSceneDetector(context: Context) {

    companion object {
        private const val TAG = "IntimateSceneDetector"
        private const val MODEL_FILE = "image_safety_xs.onnx"
        private const val INPUT_SIZE = 224
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val mutex = Mutex()
    private val sessionLock = Any()
    @Volatile private var isClosed = false

    init {
        val modelBytes = context.assets.open(MODEL_FILE).use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelBytes, opts)
    }

    suspend fun classify(bitmap: Bitmap): SceneSafetyScores? = withContext(Dispatchers.Default) {
        if (isClosed) return@withContext null
        try {
            val tensorBuffer = bitmap.toImageNetBuffer()
            val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            val probs = mutex.withLock {
                synchronized(sessionLock) {
                    if (isClosed) return@synchronized null
                    var tensor: OnnxTensor? = null
                    var result: OrtSession.Result? = null
                    try {
                        val inputName = session.inputNames.firstOrNull() ?: "image"
                        tensor = OnnxTensor.createTensor(env, tensorBuffer, shape)
                        result = session.run(mapOf(inputName to tensor))
                        val out = result[0].value as? Array<*> ?: return@synchronized null
                        val row = out.firstOrNull() as? FloatArray ?: return@synchronized null
                        if (row.size >= 3) SceneSafetyScores(row[0], row[1], row[2]) else null
                    } finally {
                        try { result?.close() } catch (_: Exception) {}
                        try { tensor?.close() } catch (_: Exception) {}
                    }
                }
            }
            probs
        } catch (e: Exception) {
            Log.w(TAG, "Scene safety inference error", e)
            null
        }
    }

    private fun Bitmap.toImageNetBuffer(): FloatBuffer {
        val resized = if (width == INPUT_SIZE && height == INPUT_SIZE) {
            this
        } else {
            Bitmap.createScaledBitmap(this, INPUT_SIZE, INPUT_SIZE, true)
        }
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        if (resized !== this) {
            resized.recycle()
        }

        val channelSize = INPUT_SIZE * INPUT_SIZE
        val byteBuffer = ByteBuffer.allocateDirect(3 * channelSize * 4)
            .order(ByteOrder.nativeOrder())
        val buf = byteBuffer.asFloatBuffer()
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = (((px shr 16) and 0xFF) / 255f - MEAN[0]) / STD[0]
            val g = (((px shr 8) and 0xFF) / 255f - MEAN[1]) / STD[1]
            val b = ((px and 0xFF) / 255f - MEAN[2]) / STD[2]
            buf.put(i, r)
            buf.put(i + channelSize, g)
            buf.put(i + 2 * channelSize, b)
        }
        buf.rewind()
        return buf
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        Thread({
            synchronized(sessionLock) {
                try {
                    session.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing session", e)
                }
            }
        }, "IntimateSceneClose").apply { isDaemon = true }.start()
    }
}
