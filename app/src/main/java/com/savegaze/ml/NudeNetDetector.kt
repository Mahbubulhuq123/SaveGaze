package com.savegaze.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.savegaze.util.findExposedArmExtent
import com.savegaze.util.findExposedLegExtent
import com.savegaze.util.findHorizontalSplitSeamY
import com.savegaze.util.findMediaContainerBottom
import com.savegaze.util.getSkinFraction
import com.savegaze.util.hasExposedFemaleNeckToAnkle
import com.savegaze.util.hasExposedHeadlessFemaleBackOrBody
import com.savegaze.util.hasExposedLegsAboveFoot
import com.savegaze.util.hasHumanSkin
import com.savegaze.util.hasLikelyMaleFacialHair
import com.savegaze.util.isClosedShirtOrMasculineClothedPec
import com.savegaze.util.isLikelyBareMasculineChest
import com.savegaze.util.isLikelyMedicalOrganOrCellAnimation
import com.savegaze.util.isLikelySyntheticOrAnimation
import com.savegaze.util.isMonochromeRegion
import com.savegaze.util.isPortraitLetterboxed
import com.savegaze.util.isRealHumanSkinFace
import com.savegaze.util.isUniformYellowishDoughBody
import com.savegaze.util.toTopLeftLetterboxFloatBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

class NudeNetDetector(
    context: Context,
    var confidenceThreshold: Float = 0.25f,
    private val iouThreshold: Float = 0.45f
) {
    enum class ClusterGender {
        FEMALE,
        MALE,
        UNKNOWN
    }

    internal class PersonCluster {
        val personBoxes = mutableListOf<PersonGenderBox>()
        val faces = mutableListOf<Detection>()
        val intimateDetections = mutableListOf<Detection>()

        val allBoxes: List<BoundingBox>
            get() = personBoxes.map { it.box } + faces.map { it.box } + intimateDetections.map { it.box }
        val minX: Float get() = allBoxes.minOfOrNull { it.x1 } ?: 0f
        val maxX: Float get() = allBoxes.maxOfOrNull { it.x2 } ?: 0f
        val minY: Float get() = allBoxes.minOfOrNull { it.y1 } ?: 0f
        val maxY: Float get() = allBoxes.maxOfOrNull { it.y2 } ?: 0f
        val width: Float get() = maxOf(maxX - minX, 1f)
        val height: Float get() = maxOf(maxY - minY, 1f)
        val centerX: Float get() = if (allBoxes.isEmpty()) 0f else allBoxes.map { it.centerX }.average().toFloat()

        val primaryPersonBox: PersonGenderBox?
            get() = personBoxes.filter { !it.fromCroppedTile && it.confidence >= 0.24f }.maxByOrNull { it.confidence }
                ?: personBoxes.maxByOrNull { it.confidence }

        val fullPersonBox: BoundingBox?
            get() {
                val primary = primaryPersonBox ?: return null
                val matching = personBoxes.filter { it.gender == primary.gender && it.confidence >= 0.24f }
                if (matching.size <= 1) return primary.box
                return BoundingBox(
                    matching.minOf { it.box.x1 },
                    matching.minOf { it.box.y1 },
                    matching.maxOf { it.box.x2 },
                    matching.maxOf { it.box.y2 }
                )
            }

        fun inferGender(): ClusterGender {
            val hasFemaleFace = faces.any { it.label == NudeLabel.FACE_FEMALE }
            val hasMaleFace = faces.any { it.label == NudeLabel.FACE_MALE }
            val maxMaleFaceConf = faces
                .filter { it.label == NudeLabel.FACE_MALE }
                .maxOfOrNull { it.confidence } ?: 0f
            val hasStrongFemaleGen = intimateDetections.any {
                it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && it.confidence >= 0.42f
            }
            val hasBareFemaleBreast = intimateDetections.any {
                it.label == NudeLabel.FEMALE_BREAST_EXPOSED && it.confidence >= 0.40f
            }
            val femaleBreastCovered = intimateDetections.filter { it.label == NudeLabel.FEMALE_BREAST_COVERED }
            val maxBreastCov = femaleBreastCovered.maxOfOrNull { it.confidence } ?: 0f
            // Clean-shaven / non-masculine-face rule: let moderate masculine chest cues override misclassified FACE_FEMALE
            val maleBreastThresh = when {
                !hasBareFemaleBreast && maxBreastCov < 0.45f -> 0.20f
                hasFemaleFace -> 0.28f
                else -> 0.24f
            }
            val hasMaleAnatomy = intimateDetections.any {
                it.label == NudeLabel.MALE_GENITALIA_EXPOSED ||
                    (it.label == NudeLabel.MALE_BREAST_EXPOSED && it.confidence >= maleBreastThresh)
            }
            val maxGenCov = intimateDetections
                .filter { it.label == NudeLabel.FEMALE_GENITALIA_COVERED }
                .maxOfOrNull { it.confidence } ?: 0f
            val maxBelly = intimateDetections
                .filter { it.label == NudeLabel.BELLY_EXPOSED }
                .maxOfOrNull { it.confidence } ?: 0f
            val hasBikiniLowerOrBelly = maxBelly >= 0.40f || maxGenCov >= 0.45f
            val hasStrongFemaleSwimwear = !hasMaleAnatomy && (
                (maxBreastCov >= 0.60f && hasBikiniLowerOrBelly) ||
                    (maxGenCov >= 0.55f && maxBreastCov >= 0.40f) ||
                    (femaleBreastCovered.size >= 2 && maxBreastCov >= 0.55f && hasBikiniLowerOrBelly)
                )
            val hasDualCoveredBreasts = !hasMaleAnatomy && femaleBreastCovered.size >= 2 && maxBreastCov >= 0.55f

            // 1. Confirmed male chest / genitalia takes strict precedence (unless explicit female genitalia)
            if (hasMaleAnatomy && !hasStrongFemaleGen) return ClusterGender.MALE
            if (hasStrongFemaleGen && !hasMaleAnatomy) return ClusterGender.FEMALE

            // 2. Hybrid PordaV4x3 person/gender detector takes precedence over noisy NudeNet hallucinations
            val bestPerson = primaryPersonBox
            val isFlatCroppedSeamSliver = bestPerson != null && bestPerson.fromCroppedTile &&
                bestPerson.box.height < bestPerson.box.width * 0.55f
            if (bestPerson != null && bestPerson.confidence >= 0.24f && !isFlatCroppedSeamSliver) {
                val margin = bestPerson.confidence - bestPerson.oppositeConfidence
                val isCloseTie = bestPerson.oppositeConfidence > 0f && margin < 0.14f && bestPerson.confidence < 0.48f
                if (bestPerson.gender == PersonGender.MALE) {
                    val allowCoveredOverride = bestPerson.fromCroppedTile ||
                        bestPerson.confidence < 0.35f ||
                        bestPerson.oppositeConfidence >= 0.02f
                    val contradictedByFemale =
                        (hasBareFemaleBreast && !hasMaleFace &&
                            !(faces.isEmpty() && maxBelly >= 0.40f && bestPerson.confidence >= 0.26f && bestPerson.confidence >= bestPerson.oppositeConfidence * 2.0f) &&
                            (isCloseTie || bestPerson.confidence < 0.48f)) ||
                            (hasFemaleFace && !hasMaleFace && (
                                isCloseTie ||
                                    (((bestPerson.fromCroppedTile && bestPerson.confidence < 0.65f) || bestPerson.confidence < 0.45f) &&
                                        (bestPerson.oppositeConfidence >= 0.08f || hasBareFemaleBreast || hasStrongFemaleSwimwear || (allowCoveredOverride && maxBreastCov >= 0.40f)))
                                )) ||
                            (hasStrongFemaleSwimwear && (!hasMaleFace || hasFemaleFace)) ||
                            (hasDualCoveredBreasts && allowCoveredOverride && !hasMaleFace &&
                                ((hasFemaleFace && bestPerson.confidence < 0.48f) || isCloseTie || bestPerson.fromCroppedTile ||
                                    bestPerson.confidence < 0.35f || bestPerson.confidence < bestPerson.oppositeConfidence * 2.5f))
                    if (!contradictedByFemale) {
                        return ClusterGender.MALE
                    }
                } else {
                    // Override Porda FEMALE when FACE_MALE clearly contradicts without female genitalia cues
                    val hasAnyClearMalePerson = personBoxes.any {
                        it.gender == PersonGender.MALE && it.confidence >= 0.28f && it.oppositeConfidence < 0.08f
                    }
                    val isDecisiveNonCroppedFemale = !bestPerson.fromCroppedTile &&
                        bestPerson.confidence >= 0.55f &&
                        bestPerson.oppositeConfidence < 0.04f
                    if (hasMaleFace && !hasFemaleFace && !hasStrongFemaleGen && (
                        hasAnyClearMalePerson ||
                            (!hasStrongFemaleSwimwear && !hasBareFemaleBreast && (
                                isCloseTie ||
                                    (!isDecisiveNonCroppedFemale && bestPerson.confidence < 0.78f) ||
                                    bestPerson.fromCroppedTile ||
                                    (maxMaleFaceConf >= 0.25f && bestPerson.confidence < 0.90f)
                                ))
                        )
                    ) {
                        return ClusterGender.MALE
                    }
                    val weakUnverifiedFemale = faces.isEmpty() && !hasBareFemaleBreast && !hasStrongFemaleGen && !hasStrongFemaleSwimwear &&
                        (bestPerson.confidence < 0.38f || (bestPerson.oppositeConfidence > 0f && margin < 0.14f))
                    if (weakUnverifiedFemale || (bestPerson.oppositeConfidence > 0f && margin < 0.06f && bestPerson.confidence < 0.45f)) {
                        // Ambiguous/weak headless prediction; fall through to face & anatomy cues
                    } else {
                        return ClusterGender.FEMALE
                    }
                }
            }

            // 3. Fallback to NudeNet face classification
            if (hasMaleFace && !hasFemaleFace) return ClusterGender.MALE
            if (hasFemaleFace && !hasMaleFace) return ClusterGender.FEMALE

            // 4. Bare female breast or strong female swimwear fallback when no male face contradicts
            if ((hasBareFemaleBreast || hasStrongFemaleSwimwear) && !hasMaleAnatomy && !hasMaleFace) {
                return ClusterGender.FEMALE
            }

            // 5. Covered female swimwear/lingerie cue when no male contradiction exists in this cluster
            val hasFemaleCovered = intimateDetections.any {
                it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                    it.label == NudeLabel.FEMALE_GENITALIA_COVERED
            }
            if (hasFemaleCovered && !hasMaleFace && !hasMaleAnatomy) {
                if (faces.isEmpty() && personBoxes.isEmpty()) return ClusterGender.UNKNOWN
                return ClusterGender.FEMALE
            }

            return ClusterGender.UNKNOWN
        }
    }

    companion object {
        private const val TAG = "NudeNetDetector"
        private const val MODEL_FILE = "best_320s.onnx"
        private const val INPUT_NAME = "images"
        private const val OUTPUT_NAME = "output0"
        private const val MODEL_WIDTH = 320
        private const val MODEL_HEIGHT = 320
        private const val NUM_CHANNELS = 3
        private const val NUM_CLASSES = 18
        private const val NUM_PREDICTIONS = 2100

        private val NSFW_LABELS: Set<NudeLabel> = setOf(
            NudeLabel.FEMALE_BREAST_EXPOSED,
            NudeLabel.FEMALE_GENITALIA_EXPOSED,
            NudeLabel.MALE_GENITALIA_EXPOSED,
            NudeLabel.MALE_BREAST_EXPOSED,
            NudeLabel.BUTTOCKS_EXPOSED,
            NudeLabel.ANUS_EXPOSED,
            NudeLabel.FEMALE_BREAST_COVERED,
            NudeLabel.FEMALE_GENITALIA_COVERED,
            NudeLabel.BUTTOCKS_COVERED,
            NudeLabel.ANUS_COVERED,
            NudeLabel.BELLY_EXPOSED,
            NudeLabel.ARMPITS_EXPOSED,
            NudeLabel.FEET_EXPOSED
        )

        private fun padFaceBox(box: BoundingBox): BoundingBox {
            val w = box.width
            val h = box.height
            return BoundingBox(
                x1 = (box.x1 - w * 0.18f).coerceAtLeast(0f),
                y1 = (box.y1 - h * 0.24f).coerceAtLeast(0f),
                x2 = box.x2 + w * 0.18f,
                y2 = box.y2 + h * 0.14f
            )
        }

        private fun estimateHeadBoxFromPerson(person: BoundingBox): BoundingBox {
            val pw = person.width
            val ph = person.height
            val insetX = pw * 0.10f
            // If box is nearly square (head/bust crop from YOLOv4), cover upper portrait; if tall full body, cover head crown.
            val headBottom = if (ph <= pw * 1.45f) {
                person.y1 + ph * 0.72f
            } else {
                person.y1 + minOf(ph * 0.36f, pw * 0.90f)
            }
            return BoundingBox(
                x1 = (person.x1 + insetX).coerceAtLeast(0f),
                y1 = (person.y1 - ph * 0.04f).coerceAtLeast(0f),
                x2 = (person.x2 - insetX).coerceAtLeast(person.x1 + 8f),
                y2 = maxOf(person.y1 + 12f, headBottom)
            )
        }

        /**
         * Pure hybrid filtering & whole-body / face blurring pipeline usable directly in unit tests.
         *
         * Behavior:
         * - Hybrid gender classification merges fast PordaV4x3 person boxes with NudeNet faces & bare anatomy.
         * - Semi-nude / nude body detection always blurs the whole person body (no fragmented individual parts).
         * - When [blurFaces] is enabled, all target-gender faces are thoroughly blurred regardless of clothing,
         *   and combined cleanly with whole-body blur when semi-nude.
         */
        fun filterDetectionsPure(
            detections: List<Detection>,
            personDetections: List<PersonGenderBox> = emptyList(),
            genderFilter: GenderFilter = GenderFilter.BOTH,
            blurFaces: Boolean = false,
            bitmap: Bitmap? = null
        ): FilteredDetections {
            if (genderFilter == GenderFilter.NONE) {
                return FilteredDetections(
                    toBlur = emptyList(),
                    faces = emptyList(),
                    hasNsfwContent = false,
                    mergedBlurBoxes = emptyList(),
                    faceBlurBoxes = emptyList(),
                    protectedFaces = emptyList()
                )
            }
            val splitSeamY = bitmap?.findHorizontalSplitSeamY()
            val normalizedDetections = if (bitmap != null) {
                detections.map { det ->
                    if (det.label != NudeLabel.FEMALE_BREAST_EXPOSED) return@map det
                    val samePanelFemaleCue = detections.any { other ->
                        val isHardFemale = (other.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && other.confidence >= 0.30f) ||
                            (other.label == NudeLabel.FEMALE_GENITALIA_COVERED && other.confidence >= 0.34f) ||
                            (other.label == NudeLabel.FEMALE_BREAST_COVERED && other.confidence >= 0.34f)
                        if (!isHardFemale) return@any false
                        if (splitSeamY != null && (
                            (det.box.centerY > splitSeamY + 10f && other.box.centerY <= splitSeamY + 10f) ||
                                (det.box.centerY < splitSeamY - 10f && other.box.centerY >= splitSeamY - 10f)
                            )
                        ) {
                            return@any false
                        }
                        abs(other.box.centerX - det.box.centerX) <= det.box.width * 1.6f &&
                            abs(other.box.centerY - det.box.centerY) <= det.box.height * 3.5f
                    }
                    val coveredByDecisiveFemaleFaceAndPorda = personDetections.any { pb ->
                        pb.gender == PersonGender.FEMALE &&
                            !pb.fromCroppedTile &&
                            pb.confidence >= 0.58f &&
                            pb.oppositeConfidence < 0.05f &&
                            det.box.centerX in pb.box.x1..pb.box.x2 &&
                            det.box.centerY in pb.box.y1..pb.box.y2 &&
                            detections.any { f ->
                                f.label == NudeLabel.FACE_FEMALE &&
                                    f.confidence >= 0.55f &&
                                    f.box.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                                    f.box.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2 &&
                                    detections.none { mf ->
                                        mf.label == NudeLabel.FACE_MALE &&
                                            mf.confidence >= 0.25f &&
                                            mf.box.iou(f.box) > 0.35f
                                    }
                            }
                    }
                    if (samePanelFemaleCue) return@map det

                    val partnerPec = detections.firstOrNull { other ->
                        other !== det &&
                            (other.label == NudeLabel.FEMALE_BREAST_EXPOSED || other.label == NudeLabel.MALE_BREAST_EXPOSED) &&
                            abs(other.box.centerY - det.box.centerY) <= maxOf(det.box.height, other.box.height) * 0.65f &&
                            abs(other.box.centerX - det.box.centerX) in
                            (minOf(det.box.width, other.box.width) * 0.45f)..(maxOf(det.box.width, other.box.width) * 2.4f)
                    }?.box
                    val hasBareBellyBelow = detections.any { b ->
                        b.label == NudeLabel.BELLY_EXPOSED &&
                            b.confidence >= 0.28f &&
                            b.box.centerY in det.box.y1..(det.box.y2 + det.box.height * 2.4f) &&
                            abs(b.box.centerX - (if (partnerPec != null) (det.box.centerX + partnerPec.centerX) / 2f else det.box.centerX)) <=
                            maxOf(det.box.width, b.box.width) * 1.25f
                    }
                    val hasMaleOrBellySupport = hasBareBellyBelow || personDetections.any { pb ->
                        pb.gender == PersonGender.MALE &&
                            pb.confidence >= 0.25f &&
                            det.box.centerX in pb.box.x1..pb.box.x2 &&
                            det.box.centerY in pb.box.y1..pb.box.y2
                    }
                    if (bitmap.isLikelyBareMasculineChest(
                            det.box,
                            partnerPec,
                            hasBareBellyBelow,
                            hasMaleOrBellySupport,
                            requireStrictFlat = coveredByDecisiveFemaleFaceAndPorda
                        )
                    ) {
                        det.copy(label = NudeLabel.MALE_BREAST_EXPOSED)
                    } else {
                        det
                    }
                }
            } else {
                detections
            }

            val rawFaces = suppressOverlappingOppositeFaces(
                faces = suppressContainedSameGenderFaces(normalizedDetections.filter { it.label.isFace }),
                personDetections = personDetections,
                rawNsfwParts = normalizedDetections.filter { it.label in NSFW_LABELS },
                bitmap = bitmap
            )
            val allFaces = if (bitmap != null) {
                rawFaces.map { f ->
                    if (f.label == NudeLabel.FACE_FEMALE && bitmap.hasLikelyMaleFacialHair(f.box, f.confidence)) {
                        f.copy(label = NudeLabel.FACE_MALE)
                    } else {
                        f
                    }
                }
            } else {
                rawFaces
            }

            val rawNsfwParts = normalizedDetections.filter { det ->
                det.label in NSFW_LABELS && allFaces.none { face -> det.box.iou(face.box) > 0.35f }
            }

            // Skin chrominance gate eliminates modest shirts / non-skin / non-living false positives
            val validNsfwParts = if (bitmap != null) {
                rawNsfwParts.filter { det ->
                    val nearFace = allFaces.any { f ->
                        abs(f.box.centerX - det.box.centerX) < maxOf(f.box.width * 2.5f, det.box.width * 1.5f)
                    }
                    val expandedContextBox = BoundingBox(
                        (det.box.x1 - det.box.width * 0.25f).coerceAtLeast(0f),
                        (det.box.y1 - det.box.height * 0.25f).coerceAtLeast(0f),
                        det.box.x2 + det.box.width * 0.25f,
                        det.box.y2 + det.box.height * 0.25f
                    )
                    val isBwBox = bitmap.isMonochromeRegion(expandedContextBox)
                    when (det.label) {
                        NudeLabel.FEMALE_BREAST_COVERED ->
                            if (isBwBox) det.confidence >= 0.34f
                            else (det.confidence >= 0.50f && bitmap.getSkinFraction(expandedContextBox) >= 0.11f) ||
                                (det.confidence >= 0.30f && bitmap.getSkinFraction(det.box) >= 0.14f) ||
                                (det.confidence >= 0.32f && nearFace && bitmap.getSkinFraction(expandedContextBox) >= 0.16f) ||
                                (det.confidence >= 0.24f && nearFace && bitmap.getSkinFraction(det.box) >= 0.24f)
                        NudeLabel.MALE_BREAST_EXPOSED ->
                            if (isBwBox) det.confidence >= 0.30f else bitmap.getSkinFraction(det.box) >= 0.10f
                        NudeLabel.ARMPITS_EXPOSED ->
                            if (isBwBox) det.confidence >= 0.42f
                            else det.confidence >= 0.38f && bitmap.getSkinFraction(det.box) >= 0.18f
                        NudeLabel.BELLY_EXPOSED ->
                            if (isBwBox) det.confidence >= 0.32f
                            else det.confidence >= 0.28f && bitmap.getSkinFraction(det.box) >= 0.16f
                        NudeLabel.BUTTOCKS_COVERED,
                        NudeLabel.FEMALE_GENITALIA_COVERED,
                        NudeLabel.ANUS_COVERED ->
                            if (isBwBox) det.confidence >= 0.36f
                            else (det.confidence >= 0.50f && bitmap.getSkinFraction(expandedContextBox) >= 0.10f) ||
                                (det.confidence >= 0.34f && bitmap.getSkinFraction(expandedContextBox) >= 0.10f)
                        else -> true
                    }
                }
            } else {
                rawNsfwParts
            }

            // 1. Seed PersonClusters with fast PordaV4x3 person detections, merging overlapping duplicate boxes only
            val clusters = mutableListOf<PersonCluster>()
            for (person in personDetections.sortedByDescending { it.confidence }) {
                val overlapping = clusters.firstOrNull { c ->
                    c.personBoxes.any { pb ->
                        val minW = minOf(person.box.width, pb.box.width)
                        val closeCenter = abs(person.box.centerX - pb.box.centerX) <= minW * 0.40f
                        val inside = person.box.centerX in pb.box.x1..pb.box.x2 &&
                            person.box.centerY in pb.box.y1..pb.box.y2 &&
                            pb.confidence >= person.confidence * 1.20f &&
                            closeCenter
                        person.box.iou(pb.box) > 0.35f || inside
                    }
                }
                if (overlapping != null) {
                    overlapping.personBoxes.add(person)
                } else {
                    clusters.add(PersonCluster().apply { personBoxes.add(person) })
                }
            }

            // 2. Attach NudeNet faces to nearest matching person box (preferring strict X containment, never merging two distinct opposite-gender faces)
            for (face in allFaces) {
                val candidates = clusters.filter { c ->
                    c.faces.none { f -> f.label != face.label && f.box.iou(face.box) < 0.20f } &&
                        c.personBoxes.any { pb ->
                            val insideX = face.box.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f)
                            val insideTop = face.box.centerY in (pb.box.y1 - pb.box.height * 0.15f)..(pb.box.y2)
                            face.box.iou(pb.box) > 0.05f || (insideX && insideTop)
                        }
                }
                val strictX = candidates.filter { c ->
                    c.personBoxes.any { pb -> face.box.centerX in pb.box.x1..pb.box.x2 }
                }
                val matchingCluster = (if (strictX.isNotEmpty()) strictX else candidates).minByOrNull { c ->
                    c.personBoxes.minOf { pb ->
                        abs(face.box.centerX - pb.box.centerX) + abs(face.box.y1 - pb.box.y1) * 0.35f
                    }
                }
                if (matchingCluster != null) {
                    matchingCluster.faces.add(face)
                } else {
                    clusters.add(PersonCluster().apply { faces.add(face) })
                }
            }

            // 2.5 Merge head-only clusters (with face) into a headless torso person box sitting directly below the chin
            val mergedHeads = mutableSetOf<PersonCluster>()
            for (head in clusters) {
                if (head in mergedHeads || head.faces.isEmpty()) continue
                val isHeadOnly = head.personBoxes.isEmpty() ||
                    head.personBoxes.all { it.box.height <= it.box.width * 1.55f }
                if (!isHeadOnly) continue
                val face = head.faces.minByOrNull { it.box.y1 } ?: continue
                val targetBody = clusters
                    .filter { body ->
                        body !== head &&
                            body !in mergedHeads &&
                            body.faces.isEmpty() &&
                            body.personBoxes.isNotEmpty()
                    }
                    .filter { body ->
                        val horizAligned = face.box.centerX in (body.minX - body.width * 0.15f)..(body.maxX + body.width * 0.15f)
                        val vertGap = body.minY - face.box.y2
                        val maxGap = minOf(face.box.height * 0.45f, body.width * 0.35f)
                        val validScale = !(vertGap > 0f && face.box.width > body.width * 0.72f)
                        horizAligned && validScale && vertGap in (-face.box.height * 0.60f)..maxGap
                    }
                    .minByOrNull { body -> abs(face.box.centerX - body.centerX) + abs(body.minY - face.box.y2) }
                if (targetBody != null) {
                    targetBody.personBoxes.addAll(head.personBoxes)
                    targetBody.faces.addAll(head.faces)
                    mergedHeads.add(head)
                }
            }
            if (mergedHeads.isNotEmpty()) {
                clusters.removeAll(mergedHeads)
            }

            // 3. Assign semi-nude/nude body parts to nearest matching person/face cluster without cross-card stealing
            // Process explicit male anatomy first so clusterHasMaleAnat is populated before evaluating female pec hallucinations
            val orderedParts = validNsfwParts.sortedBy {
                if (it.label == NudeLabel.MALE_BREAST_EXPOSED || it.label == NudeLabel.MALE_GENITALIA_EXPOSED) 0 else 1
            }
            for (det in orderedParts) {
                val box = det.box
                var bestCluster: PersonCluster? = null
                var bestScore = Float.MAX_VALUE
                var bestBlockedMaleCluster: PersonCluster? = null
                var bestBlockedMaleScore = Float.MAX_VALUE

                for (c in clusters) {
                    if (splitSeamY != null && (
                        (box.centerY > splitSeamY + 10f && c.maxY <= splitSeamY + 35f) ||
                            (box.centerY < splitSeamY - 10f && c.minY >= splitSeamY - 35f)
                        )
                    ) {
                        continue
                    }
                    val isStrictMaleDet = det.label == NudeLabel.MALE_BREAST_EXPOSED || det.label == NudeLabel.MALE_GENITALIA_EXPOSED
                    val isStrictFemaleDet = (det.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && det.confidence >= 0.38f) ||
                        (det.label == NudeLabel.FEMALE_BREAST_EXPOSED && det.confidence >= 0.34f) ||
                        (det.label == NudeLabel.FEMALE_BREAST_COVERED && det.confidence >= 0.30f)
                    val clusterHasExplicitFemaleAnat = c.intimateDetections.any {
                        it.label == NudeLabel.FEMALE_BREAST_EXPOSED || it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED
                    }
                    val clusterIsConfirmedFemale = (c.faces.any { it.label == NudeLabel.FACE_FEMALE && it.confidence >= 0.72f } &&
                        c.faces.none { it.label == NudeLabel.FACE_MALE }) ||
                        (c.primaryPersonBox?.let {
                            it.gender == PersonGender.FEMALE &&
                                !it.fromCroppedTile &&
                                it.confidence >= 0.72f &&
                                it.oppositeConfidence < 0.05f
                        } == true && c.faces.none { it.label == NudeLabel.FACE_MALE })
                    val clusterHasMaleAnat = c.intimateDetections.any {
                        it.label == NudeLabel.MALE_BREAST_EXPOSED || it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                    }
                    val clusterIsConfirmedMale = c.faces.any { it.label == NudeLabel.FACE_MALE } ||
                        clusterHasMaleAnat ||
                        (c.primaryPersonBox?.let {
                            it.gender == PersonGender.MALE && (
                                (!it.fromCroppedTile && it.confidence >= 0.70f && it.oppositeConfidence < 0.12f && c.faces.none { f -> f.label == NudeLabel.FACE_FEMALE }) ||
                                    (it.confidence >= 0.65f && it.oppositeConfidence < 0.08f && (!it.fromCroppedTile || it.confidence >= 0.72f || c.faces.none { f -> f.label == NudeLabel.FACE_FEMALE }))
                                )
                        } == true)
                    if (isStrictMaleDet && clusterIsConfirmedFemale &&
                        !(det.label == NudeLabel.MALE_BREAST_EXPOSED && det.confidence >= 0.35f && !clusterHasExplicitFemaleAnat)
                    ) continue

                    val strictInsidePerson = c.personBoxes.any { pb ->
                        box.centerX in pb.box.x1..pb.box.x2 && box.centerY in pb.box.y1..pb.box.y2
                    }
                    val insidePerson = strictInsidePerson || c.personBoxes.any { pb ->
                        box.iou(pb.box) > 0.05f ||
                            (box.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                                box.centerY in (pb.box.y1 - 16f)..(pb.box.y2 + minOf(pb.box.height * 0.15f, 40f)))
                    }
                    val clusterCenterY = (c.minY + c.maxY) / 2f
                    val dist2d = hypot(box.centerX - c.centerX, (box.centerY - clusterCenterY) * 1.35f)

                    val faceW = c.faces.maxOfOrNull { it.box.width } ?: c.width
                    val faceBottom = c.faces.maxOfOrNull { it.box.y2 } ?: 0f
                    val faceTop = c.faces.minOfOrNull { it.box.y1 } ?: 0f
                    val faceH = c.faces.maxOfOrNull { it.box.height } ?: c.height

                    // Allow reaching below face when cluster has no personBox OR when Porda only boxed head/shoulders
                    val pBoxOnlyHeadCrop = c.personBoxes.isNotEmpty() && (
                        (c.faces.isNotEmpty() && c.personBoxes.all { it.box.y2 <= faceBottom + faceH * 1.2f }) ||
                            (c.faces.isEmpty() && c.personBoxes.all { it.box.height <= it.box.width * 1.45f })
                        )

                    val matchesBelowHead = if (c.personBoxes.isEmpty() || pBoxOnlyHeadCrop) {
                        if (c.faces.isNotEmpty()) {
                            val vertDist = box.y1 - faceBottom
                            val isBelowFace = box.y1 >= faceTop - 20f
                            val isWithinTorsoReach = vertDist <= faceH * 4.5f
                            val allowHorizDist = maxOf(faceW * 1.6f, box.width * 1.2f)
                            val dx = abs(box.centerX - c.centerX)
                            val isSideHandBellyFp = det.label == NudeLabel.BELLY_EXPOSED &&
                                c.personBoxes.isEmpty() &&
                                box.y1 < faceBottom + faceH * 0.35f &&
                                dx > faceW * 1.05f
                            isBelowFace && isWithinTorsoReach && dx < allowHorizDist && !isSideHandBellyFp
                        } else if (pBoxOnlyHeadCrop) {
                            val pb = c.primaryPersonBox?.box
                            if (pb != null) {
                                val vertDist = box.y1 - pb.y2
                                val isBelowHead = box.y1 >= pb.y1 - 20f
                                val isWithinTorsoReach = vertDist <= pb.height * 3.8f
                                val allowHorizDist = maxOf(pb.width * 1.45f, box.width * 1.2f)
                                val dx = abs(box.centerX - pb.centerX)
                                isBelowHead && isWithinTorsoReach && dx < allowHorizDist
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    } else {
                        false
                    }

                    // Keep hallucinated female breast boxes on a confirmed male from spawning orphan UNKNOWN clusters
                    if (isStrictFemaleDet && clusterIsConfirmedMale) {
                        val isBreastHallucinationCandidate = det.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                            det.label == NudeLabel.FEMALE_BREAST_COVERED
                        val adjacentToMaleAnat = clusterHasMaleAnat && c.intimateDetections.any { m ->
                            (m.label == NudeLabel.MALE_BREAST_EXPOSED || m.label == NudeLabel.MALE_GENITALIA_EXPOSED) &&
                                (box.iou(m.box) > 0.05f ||
                                    (abs(box.centerY - m.box.centerY) <= maxOf(box.height, m.box.height) * 0.9f &&
                                        abs(box.centerX - m.box.centerX) <= maxOf(box.width, m.box.width) * 1.8f))
                        }
                        if (isBreastHallucinationCandidate && (insidePerson || matchesBelowHead || adjacentToMaleAnat) && dist2d < bestBlockedMaleScore) {
                            bestBlockedMaleScore = dist2d
                            bestBlockedMaleCluster = c
                        }
                        continue
                    }

                    if (insidePerson) {
                        val effectiveScore = if (strictInsidePerson) dist2d - 1000f else dist2d
                        if (effectiveScore < bestScore) {
                            bestScore = effectiveScore
                            bestCluster = c
                        }
                        continue
                    }

                    // Allow FEET_EXPOSED on seated/angled legs to attach to the person cluster even outside torso pBox
                    if (det.label == NudeLabel.FEET_EXPOSED && (c.personBoxes.isNotEmpty() || c.faces.isNotEmpty())) {
                        val maxReachY = c.maxY + maxOf(c.height * 1.15f, faceH * 6.5f)
                        val maxReachX = maxOf(c.width * 1.40f, faceW * 4.5f)
                        if (box.y1 >= c.minY && box.y1 <= maxReachY && abs(box.centerX - c.centerX) <= maxReachX && dist2d < bestScore) {
                            bestScore = dist2d
                            bestCluster = c
                            continue
                        }
                    }

                    if (matchesBelowHead) {
                        if (dist2d < bestScore) {
                            bestScore = dist2d
                            bestCluster = c
                        }
                    } else if (c.personBoxes.isEmpty() && c.faces.isEmpty() && c.intimateDetections.isNotEmpty()) {
                        // Group vertically adjacent orphan body parts belonging to the same headless person/thumbnail
                        val vertGap = maxOf(box.y1 - c.maxY, c.minY - box.y2, 0f)
                        val maxReachY = maxOf(c.height, box.height) * 0.9f
                        val allowHorizDist = maxOf(c.width, box.width) * 0.95f
                        val dx = abs(box.centerX - c.centerX)
                        if (vertGap <= maxReachY && dx <= allowHorizDist && dist2d < bestScore) {
                            bestScore = dist2d
                            bestCluster = c
                        }
                    }
                }

                val target = bestCluster ?: bestBlockedMaleCluster ?: PersonCluster().also { clusters.add(it) }
                target.intimateDetections.add(det)
            }

            // Compute resolved gender per cluster
            val clusterGenderMap = clusters.associateWith { c -> c.inferGender() }

            // Correct all face labels using hybrid cluster gender
            val faceCorrectionMap = mutableMapOf<Detection, Detection>()
            for (c in clusters) {
                val g = clusterGenderMap[c] ?: ClusterGender.UNKNOWN
                val updated = c.faces.map { f ->
                    val corrected = when (g) {
                        ClusterGender.MALE -> if (f.label != NudeLabel.FACE_MALE) f.copy(label = NudeLabel.FACE_MALE) else f
                        ClusterGender.FEMALE -> if (f.label != NudeLabel.FACE_FEMALE) f.copy(label = NudeLabel.FACE_FEMALE) else f
                        ClusterGender.UNKNOWN -> f
                    }
                    faceCorrectionMap[f] = corrected
                    corrected
                }
                c.faces.clear()
                c.faces.addAll(updated)
            }

            val correctedFaces = allFaces.map { faceCorrectionMap[it] ?: it }
            val updatedMaleFaces = correctedFaces.filter { it.label == NudeLabel.FACE_MALE }
            val updatedFemaleFaces = correctedFaces.filter { it.label == NudeLabel.FACE_FEMALE }

            // 4. Identify face blur boxes & opposite-gender protected faces (A4)
            val faceBlurBoxes = mutableListOf<BoundingBox>()
            if (blurFaces) {
                for (c in clusters) {
                    val g = clusterGenderMap[c] ?: ClusterGender.UNKNOWN
                    val matchesFilter = when (genderFilter) {
                        GenderFilter.NONE -> false
                        GenderFilter.BOTH -> g == ClusterGender.FEMALE || g == ClusterGender.MALE
                        GenderFilter.FEMALE_ONLY -> g == ClusterGender.FEMALE
                        GenderFilter.MALE_ONLY -> g == ClusterGender.MALE
                    }
                    if (!matchesFilter) continue

                    if (c.faces.isNotEmpty()) {
                        c.faces.forEach { f -> faceBlurBoxes.add(padFaceBox(f.box)) }
                    } else if (c.primaryPersonBox != null && c.primaryPersonBox!!.confidence >= 0.34f) {
                        faceBlurBoxes.add(estimateHeadBoxFromPerson(c.primaryPersonBox!!.box))
                    }
                }
            }

            val sceneHasFemaleFace = updatedFemaleFaces.isNotEmpty()
            val sceneHasMaleFace = updatedMaleFaces.isNotEmpty()

            // 4.5 Detect female light neck-to-ankle exposure (V-neck/scoop-neck/shoulders/bare legs),
            //     headless back-facing bare backs, and confirmed male bodies when MALE_ONLY is selected.
            val neckToAnkleExposedClusters = mutableSetOf<PersonCluster>()
            if (bitmap != null && (genderFilter == GenderFilter.FEMALE_ONLY || genderFilter == GenderFilter.BOTH)) {
                for (c in clusters) {
                    if (clusterGenderMap[c] != ClusterGender.FEMALE) continue
                    if (c.faces.any { it.label == NudeLabel.FACE_MALE }) continue
                    val pBoxGender = c.primaryPersonBox ?: continue
                    val hasStrongFemaleFace = c.faces.any { it.label == NudeLabel.FACE_FEMALE && it.confidence >= 0.55f }
                    val passesPordaAmbiguity = (pBoxGender.oppositeConfidence < 0.12f &&
                        !(pBoxGender.oppositeConfidence >= 0.08f && pBoxGender.confidence < pBoxGender.oppositeConfidence * 3.5f)) ||
                        (hasStrongFemaleFace && pBoxGender.confidence >= 0.45f && pBoxGender.oppositeConfidence < 0.25f &&
                            pBoxGender.confidence >= pBoxGender.oppositeConfidence * 2.2f)
                    if (pBoxGender.gender != PersonGender.FEMALE || !passesPordaAmbiguity) continue

                    val pb = c.fullPersonBox ?: pBoxGender.box
                    val padX = pb.width * 0.10f
                    val hasRawFeminineChestCue = rawNsfwParts.any { det ->
                        (det.label == NudeLabel.FEMALE_BREAST_COVERED || det.label == NudeLabel.FEMALE_BREAST_EXPOSED) &&
                            det.confidence >= 0.16f &&
                            det.box.centerX in (pb.x1 - padX)..(pb.x2 + padX) &&
                            det.box.centerY in pb.y1..pb.y2
                    }
                    val hasRawMasculineChestCue = rawNsfwParts.any { det ->
                        det.label == NudeLabel.MALE_BREAST_EXPOSED &&
                            det.confidence >= 0.18f &&
                            det.box.centerX in (pb.x1 - padX)..(pb.x2 + padX) &&
                            det.box.centerY in pb.y1..pb.y2
                    }
                    if (hasRawMasculineChestCue && !hasRawFeminineChestCue) continue

                    val minFaceConf = when {
                        pBoxGender.confidence >= 0.55f && pBoxGender.oppositeConfidence < 0.04f -> 0.20f
                        hasRawFeminineChestCue -> 0.26f
                        pBoxGender.confidence >= 0.42f && pBoxGender.oppositeConfidence < 0.02f -> 0.24f
                        else -> 0.38f
                    }
                    val topFemaleFace = c.faces
                        .filter { it.label == NudeLabel.FACE_FEMALE && it.confidence >= minFaceConf }
                        .minByOrNull { it.box.y1 }

                    if (topFemaleFace != null) {
                        val hasConfidentFemaleGender =
                            (hasRawFeminineChestCue && (pBoxGender.confidence >= 0.48f || (pBoxGender.confidence >= 0.28f && pBoxGender.oppositeConfidence < 0.02f))) ||
                                (pBoxGender.confidence >= 0.72f && pBoxGender.oppositeConfidence < 0.05f) ||
                                (pBoxGender.confidence >= 0.38f && pBoxGender.oppositeConfidence < 0.02f && topFemaleFace.confidence >= 0.65f) ||
                                (pBoxGender.confidence >= 0.45f && pBoxGender.oppositeConfidence < 0.02f && topFemaleFace.confidence >= 0.24f) ||
                                (pBoxGender.confidence >= 0.26f && pBoxGender.oppositeConfidence < 0.02f && topFemaleFace.confidence >= 0.30f) ||
                                (pBoxGender.confidence >= 0.45f && pBoxGender.oppositeConfidence < 0.25f && pBoxGender.confidence >= pBoxGender.oppositeConfidence * 2.2f && topFemaleFace.confidence >= 0.55f && (pBoxGender.oppositeConfidence < 0.05f || hasRawFeminineChestCue || (pBoxGender.oppositeConfidence < 0.12f && pBoxGender.confidence >= pBoxGender.oppositeConfidence * 4.0f && topFemaleFace.confidence >= 0.78f)))
                        if (hasConfidentFemaleGender &&
                            !bitmap.hasLikelyMaleFacialHair(topFemaleFace.box, topFemaleFace.confidence) &&
                            bitmap.isRealHumanSkinFace(topFemaleFace.box, topFemaleFace.confidence)
                        ) {
                            val clusterBounds = BoundingBox(c.minX, c.minY, c.maxX, c.maxY)
                            val hasConfidentRealFace = c.faces.any { it.confidence >= 0.45f && bitmap.isRealHumanSkinFace(it.box, it.confidence) }
                            if (!bitmap.isLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace)) {
                                val otherFaceBoxes = correctedFaces.filter { it !in c.faces }.map { it.box }
                                val isWeakFaceClosedShirt = topFemaleFace.confidence < 0.45f &&
                                    c.intimateDetections.isNotEmpty() &&
                                    c.intimateDetections.all { det ->
                                        det.label == NudeLabel.FEMALE_BREAST_COVERED &&
                                            bitmap.isClosedShirtOrMasculineClothedPec(
                                                chestBox = det.box,
                                                faceBox = topFemaleFace.box,
                                                torsoCenterX = pb.centerX,
                                                torsoWidth = pb.width,
                                                hasLowerOrMidriffCue = false
                                            )
                                    }
                                if (bitmap.hasExposedFemaleNeckToAnkle(
                                        topFemaleFace.box,
                                        pb,
                                        otherFaceBoxes,
                                        splitSeamY,
                                        ignoreCollarOnly = isWeakFaceClosedShirt
                                    )
                                ) {
                                    neckToAnkleExposedClusters.add(c)
                                }
                            }
                        }
                    }
                    val passesHeadlessGenderConfidence =
                        (pBoxGender.confidence >= 0.52f && (
                            pBoxGender.oppositeConfidence < 0.05f ||
                                (hasRawFeminineChestCue && pBoxGender.oppositeConfidence < 0.10f) ||
                                (pBoxGender.confidence >= 0.75f && pBoxGender.oppositeConfidence < 0.08f)
                            )) ||
                            (pBoxGender.confidence >= 0.34f && pBoxGender.oppositeConfidence < 0.03f)
                    if (c !in neckToAnkleExposedClusters &&
                        (topFemaleFace == null || topFemaleFace.confidence < 0.45f) &&
                        c.faces.none { it.label == NudeLabel.FACE_MALE } &&
                        passesHeadlessGenderConfidence &&
                        (pb.height >= pb.width * 0.92f || (pb.width >= bitmap.width * 0.50f && pb.height >= pb.width * 0.78f && pBoxGender.confidence >= 0.55f && pBoxGender.oppositeConfidence < 0.02f))
                    ) {
                        val directlyUnderMaleFace = updatedMaleFaces.any { mf ->
                            if (splitSeamY != null && mf.box.y2 <= splitSeamY + 35f && c.minY >= splitSeamY - 35f) return@any false
                            val horizAligned = mf.box.centerX in (c.minX - c.width * 0.15f)..(c.maxX + c.width * 0.15f)
                            val vertGap = c.minY - mf.box.y2
                            horizAligned && vertGap in (-mf.box.height * 0.60f)..(mf.box.height * 1.40f)
                        }
                        if (directlyUnderMaleFace) continue
                        if (bitmap.isLikelySyntheticOrAnimation(pb, false)) continue
                        if (bitmap.isUniformYellowishDoughBody(pb)) continue
                        val isHeadlessClosedShirtTorso = c.faces.isEmpty() &&
                            pBoxGender.confidence < 0.52f &&
                            c.intimateDetections.isNotEmpty() &&
                            c.intimateDetections.all { det ->
                                det.label == NudeLabel.FEMALE_BREAST_COVERED &&
                                    bitmap.isClosedShirtOrMasculineClothedPec(
                                        chestBox = det.box,
                                        faceBox = null,
                                        torsoCenterX = pb.centerX,
                                        torsoWidth = pb.width,
                                        hasLowerOrMidriffCue = false
                                    )
                            }
                        if (isHeadlessClosedShirtTorso) continue
                        val anyClusterFaceBox = (topFemaleFace ?: c.faces.minByOrNull { it.box.y1 })?.box
                        if (bitmap.hasExposedHeadlessFemaleBackOrBody(pb, splitSeamY, anyClusterFaceBox)) {
                            neckToAnkleExposedClusters.add(c)
                        }
                    }
                }
            }

            val maleBodyOnlyClusters = mutableSetOf<PersonCluster>()
            if (genderFilter == GenderFilter.MALE_ONLY) {
                for (c in clusters) {
                    if (clusterGenderMap[c] != ClusterGender.MALE) continue
                    val hasRealMaleBody = (c.primaryPersonBox?.let {
                        it.gender == PersonGender.MALE && it.confidence >= 0.30f
                    } == true) ||
                        c.faces.any { it.label == NudeLabel.FACE_MALE && it.confidence >= 0.24f } ||
                        c.intimateDetections.any {
                            it.label == NudeLabel.MALE_BREAST_EXPOSED || it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                        }
                    if (!hasRealMaleBody) continue
                    if (bitmap != null && c.allBoxes.isNotEmpty()) {
                        val clusterBounds = BoundingBox(c.minX, c.minY, c.maxX, c.maxY)
                        val hasConfidentRealFace = c.faces.any { it.confidence >= 0.45f && bitmap.isRealHumanSkinFace(it.box, it.confidence) }
                        if (bitmap.isLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace)) continue
                    }
                    maleBodyOnlyClusters.add(c)
                }
            }

            // 5. Filter semi-nude / nude clusters matching target gender
            val keptBodyClusters = clusters.filter { c ->
                if (c in neckToAnkleExposedClusters || c in maleBodyOnlyClusters) return@filter true
                if (c.intimateDetections.isEmpty()) return@filter false

                // Reject modest ordinary shirts, isolated bare feet & casual sleeveless/workout armpits
                val hasSemiOrNudeCue = c.intimateDetections.any {
                    it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                        it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                        it.label == NudeLabel.MALE_GENITALIA_EXPOSED ||
                        it.label == NudeLabel.MALE_BREAST_EXPOSED ||
                        it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                        it.label == NudeLabel.ANUS_EXPOSED ||
                        it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                        it.label == NudeLabel.BUTTOCKS_COVERED ||
                        it.label == NudeLabel.ANUS_COVERED ||
                        (it.label == NudeLabel.BELLY_EXPOSED && it.confidence >= 0.28f) ||
                        (it.label == NudeLabel.ARMPITS_EXPOSED && it.confidence >= 0.72f && c.faces.isNotEmpty()) ||
                        (it.label == NudeLabel.FEMALE_BREAST_COVERED && (it.confidence >= 0.28f || bitmap != null)) ||
                        (it.label == NudeLabel.FEET_EXPOSED && it.confidence >= 0.16f && (
                            (c.primaryPersonBox?.let { pb -> pb.gender == PersonGender.FEMALE && pb.confidence >= 0.25f && pb.oppositeConfidence < 0.05f } == true &&
                                c.faces.any { f -> f.label == NudeLabel.FACE_FEMALE } &&
                                (bitmap == null || bitmap.hasExposedLegsAboveFoot(
                                    it.box,
                                    c.fullPersonBox ?: c.primaryPersonBox!!.box,
                                    c.faces.first { f -> f.label == NudeLabel.FACE_FEMALE }.box
                                ))) ||
                                (c.primaryPersonBox == null &&
                                    c.faces.none { f -> f.label == NudeLabel.FACE_MALE } &&
                                    c.faces.any { f -> f.label == NudeLabel.FACE_FEMALE && f.confidence >= 0.38f } &&
                                    bitmap != null &&
                                    c.faces.first { f -> f.label == NudeLabel.FACE_FEMALE }.let { ff ->
                                        val estPerson = BoundingBox(
                                            minOf(ff.box.x1 - ff.box.width, it.box.x1 - 24f).coerceAtLeast(0f),
                                            ff.box.y1,
                                            maxOf(ff.box.x2 + ff.box.width, it.box.x2 + 24f),
                                            it.box.y2
                                        )
                                        bitmap.hasExposedLegsAboveFoot(it.box, estPerson, ff.box)
                                    }) ||
                                (c.faces.none { f -> f.label == NudeLabel.FACE_FEMALE } &&
                                    c.faces.none { f -> f.label == NudeLabel.FACE_MALE } &&
                                    c.primaryPersonBox?.let { pb -> pb.gender == PersonGender.FEMALE && pb.confidence >= 0.34f && pb.oppositeConfidence < 0.04f } == true &&
                                    bitmap != null &&
                                    (c.fullPersonBox ?: c.primaryPersonBox!!.box).let { pb ->
                                        val legBox = BoundingBox(
                                            pb.x1 + pb.width * 0.15f,
                                            maxOf(pb.y1 + pb.height * 0.45f, it.box.y1 - maxOf(it.box.height * 2.2f, 90f)),
                                            pb.x2 - pb.width * 0.15f,
                                            it.box.y1 + it.box.height * 0.25f
                                        )
                                        bitmap.getSkinFraction(legBox) >= 0.22f
                                    })
                            ))
                }
                if (!hasSemiOrNudeCue) return@filter false

                if (bitmap != null && c !in neckToAnkleExposedClusters && c !in maleBodyOnlyClusters) {
                    val hasStrongNonCoveredChestCue = c.intimateDetections.any {
                        it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                            it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                            it.label == NudeLabel.MALE_GENITALIA_EXPOSED ||
                            it.label == NudeLabel.MALE_BREAST_EXPOSED ||
                            it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                            it.label == NudeLabel.ANUS_EXPOSED ||
                            (it.label == NudeLabel.FEMALE_GENITALIA_COVERED && it.confidence >= 0.55f) ||
                            it.label == NudeLabel.BUTTOCKS_COVERED ||
                            it.label == NudeLabel.ANUS_COVERED ||
                            (it.label == NudeLabel.BELLY_EXPOSED && it.confidence >= 0.28f) ||
                            (it.label == NudeLabel.FEET_EXPOSED && it.confidence >= 0.16f)
                    }
                    val hasAnyGenCovered = c.intimateDetections.any { it.label == NudeLabel.FEMALE_GENITALIA_COVERED }
                    val coveredChestBoxes = c.intimateDetections.filter { it.label == NudeLabel.FEMALE_BREAST_COVERED }
                    if (!hasStrongNonCoveredChestCue && coveredChestBoxes.isNotEmpty()) {
                        val topFace = c.faces.minByOrNull { it.box.y1 }?.box
                        val pBox = c.fullPersonBox
                        val torsoCx = pBox?.centerX ?: topFace?.centerX ?: c.centerX
                        val torsoW = pBox?.width ?: (topFace?.width?.times(2.6f) ?: c.width)
                        if (coveredChestBoxes.all {
                                bitmap.isClosedShirtOrMasculineClothedPec(
                                    chestBox = it.box,
                                    faceBox = topFace,
                                    torsoCenterX = torsoCx,
                                    torsoWidth = torsoW,
                                    hasLowerOrMidriffCue = false
                                )
                            }
                        ) {
                            if (!hasAnyGenCovered) {
                                return@filter false
                            }
                            val topFemaleFace = c.faces.firstOrNull { it.label == NudeLabel.FACE_FEMALE }?.box
                            if (topFemaleFace != null &&
                                c.intimateDetections.none { it.label == NudeLabel.BELLY_EXPOSED } &&
                                !bitmap.hasExposedFemaleNeckToAnkle(
                                    topFemaleFace,
                                    pBox,
                                    correctedFaces.filter { it !in c.faces }.map { it.box },
                                    splitSeamY
                                )
                            ) {
                                return@filter false
                            }
                        }
                    }
                }

                // Reject 2D cartoons, vector graphics, masked/metallic figures, and noiseless 3D CGI workout/app animations
                if (bitmap != null && c.allBoxes.isNotEmpty()) {
                    val clusterBounds = BoundingBox(c.minX, c.minY, c.maxX, c.maxY)
                    val hasAnyRealHumanFace = c.faces.any { bitmap.isRealHumanSkinFace(it.box, it.confidence) }
                    val hasConfidentRealFace = c.faces.any { it.confidence >= 0.45f && bitmap.isRealHumanSkinFace(it.box, it.confidence) }
                    val hasStrongExplicitWithFace = c.faces.any { it.confidence >= 0.50f && bitmap.isRealHumanSkinFace(it.box, it.confidence) } &&
                        c.intimateDetections.any {
                            (it.label == NudeLabel.FEMALE_BREAST_EXPOSED || it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED) &&
                                it.confidence >= 0.55f
                        }
                    val hasHardGenitalia = c.intimateDetections.any {
                        it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && it.confidence >= 0.50f
                    }
                    if (c.faces.isNotEmpty() && !hasAnyRealHumanFace && !hasHardGenitalia) {
                        return@filter false
                    }
                    if (!hasStrongExplicitWithFace && bitmap.isLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace)) {
                        return@filter false
                    }
                    if (!hasStrongExplicitWithFace && bitmap.isUniformYellowishDoughBody(clusterBounds)) {
                        return@filter false
                    }
                    if (!hasStrongExplicitWithFace && c.faces.isEmpty() &&
                        bitmap.isLikelyMedicalOrganOrCellAnimation(clusterBounds)
                    ) {
                        return@filter false
                    }
                }

                val g = clusterGenderMap[c] ?: ClusterGender.UNKNOWN
                val hasMaleFace = c.faces.any { it.label == NudeLabel.FACE_MALE }
                val hasFemaleFace = c.faces.any { it.label == NudeLabel.FACE_FEMALE }

                when (genderFilter) {
                    GenderFilter.NONE -> false
                    GenderFilter.BOTH -> {
                        if (g == ClusterGender.MALE || (hasMaleFace && !hasFemaleFace)) {
                            c.intimateDetections.any {
                                it.label == NudeLabel.MALE_BREAST_EXPOSED ||
                                    it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                                    it.label == NudeLabel.BELLY_EXPOSED ||
                                    it.label == NudeLabel.ARMPITS_EXPOSED ||
                                    it.label == NudeLabel.BUTTOCKS_COVERED ||
                                    it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                    it.label == NudeLabel.ANUS_COVERED ||
                                    it.label == NudeLabel.ANUS_EXPOSED ||
                                    it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                            }
                        } else if (g == ClusterGender.UNKNOWN && c.faces.isEmpty() && c.personBoxes.isEmpty()) {
                            c.intimateDetections.any {
                                it.label.isExposed && it.confidence >= 0.36f
                            } || c.intimateDetections.any { it.confidence >= 0.55f }
                        } else {
                            true
                        }
                    }
                    GenderFilter.FEMALE_ONLY -> {
                        if (g == ClusterGender.MALE || (hasMaleFace && !hasFemaleFace)) return@filter false
                        val hasFemaleGenExposed = c.intimateDetections.any {
                            it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && it.confidence >= 0.38f
                        }
                        if (g == ClusterGender.FEMALE || hasFemaleFace) {
                            if (c.faces.isEmpty() && !hasFemaleGenExposed) {
                                val directlyUnderMaleFace = updatedMaleFaces.any { mf ->
                                    if (splitSeamY != null && mf.box.y2 <= splitSeamY + 35f && c.minY >= splitSeamY - 35f) return@any false
                                    val horizAligned = mf.box.centerX in (c.minX - c.width * 0.15f)..(c.maxX + c.width * 0.15f)
                                    val vertGap = c.minY - mf.box.y2
                                    val closerFemale = updatedFemaleFaces.any { ff ->
                                        hypot(ff.box.centerX - c.centerX, ff.box.y2 - c.minY) <
                                            hypot(mf.box.centerX - c.centerX, mf.box.y2 - c.minY)
                                    }
                                    !closerFemale && horizAligned && vertGap in (-mf.box.height * 0.60f)..(mf.box.height * 1.40f)
                                }
                                if (directlyUnderMaleFace) return@filter false

                                // Require real swimwear/nudity/back-view evidence on headless clusters (prevents dressed props/mascots/mannequins from blurring)
                                val hasConfidentFemalePBox = c.primaryPersonBox?.let {
                                    it.gender == PersonGender.FEMALE && (
                                        (it.confidence >= 0.52f && it.oppositeConfidence < 0.08f) ||
                                            (it.confidence >= 0.34f && it.oppositeConfidence < 0.03f)
                                        )
                                } == true
                                val isBwHeadless = bitmap != null && bitmap.isMonochromeRegion(BoundingBox(c.minX, c.minY, c.maxX, c.maxY))
                                val hasHeadlessNudityEvidence = c.intimateDetections.any {
                                    (it.label == NudeLabel.FEMALE_BREAST_EXPOSED && it.confidence >= 0.34f) ||
                                        (it.label == NudeLabel.BUTTOCKS_EXPOSED && it.confidence >= (if (hasConfidentFemalePBox) 0.20f else if (bitmap != null && bitmap.getSkinFraction(it.box) >= 0.22f) 0.28f else 0.42f)) ||
                                        (it.label == NudeLabel.FEMALE_BREAST_COVERED && it.confidence >= (if (hasConfidentFemalePBox && isBwHeadless) 0.34f else 0.60f)) ||
                                        (it.label == NudeLabel.FEMALE_GENITALIA_COVERED && it.confidence >= 0.55f) ||
                                        (it.label == NudeLabel.BUTTOCKS_COVERED && it.confidence >= (if (hasConfidentFemalePBox) 0.38f else 0.55f)) ||
                                        (it.label == NudeLabel.BELLY_EXPOSED && it.confidence >= (if (hasConfidentFemalePBox && isBwHeadless) 0.32f else 0.50f))
                                } || c.intimateDetections.filter {
                                    it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                                        it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                        it.label == NudeLabel.BELLY_EXPOSED ||
                                        it.label == NudeLabel.BUTTOCKS_COVERED ||
                                        it.label == NudeLabel.BUTTOCKS_EXPOSED
                                }.map { it.label }.distinct().size >= 2
                                if (!hasHeadlessNudityEvidence) return@filter false
                            }
                            val isAmbiguousPordaFemale = c.primaryPersonBox?.let {
                                it.gender == PersonGender.MALE ||
                                    (it.gender == PersonGender.FEMALE &&
                                        (it.oppositeConfidence >= 0.12f || (it.oppositeConfidence >= 0.08f && it.confidence < it.oppositeConfidence * 2.5f)))
                            } == true
                            if (isAmbiguousPordaFemale && !hasFemaleGenExposed) {
                                val hasStrongFemaleCue = c.intimateDetections.any {
                                    (it.label == NudeLabel.FEMALE_BREAST_EXPOSED && it.confidence >= 0.36f) ||
                                        (it.label == NudeLabel.BUTTOCKS_EXPOSED && it.confidence >= 0.42f) ||
                                        (it.label == NudeLabel.FEMALE_BREAST_COVERED && it.confidence >= 0.58f) ||
                                        (it.label == NudeLabel.FEMALE_GENITALIA_COVERED && it.confidence >= 0.50f)
                                } || ((c.primaryPersonBox?.confidence ?: 0f) >= 0.45f &&
                                    (c.primaryPersonBox?.oppositeConfidence ?: 0f) < 0.30f &&
                                    c.intimateDetections.filter {
                                        it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                                            it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                            it.label == NudeLabel.BELLY_EXPOSED ||
                                            it.label == NudeLabel.BUTTOCKS_COVERED
                                    }.map { it.label }.distinct().size >= 2) ||
                                    (bitmap != null &&
                                        c.primaryPersonBox?.let { it.confidence >= 0.45f && it.oppositeConfidence < 0.25f && it.confidence >= it.oppositeConfidence * 2.0f } == true &&
                                        c.faces.none { it.label == NudeLabel.FACE_MALE } &&
                                        c.faces.any {
                                            it.label == NudeLabel.FACE_FEMALE &&
                                                it.confidence >= 0.60f &&
                                                !bitmap.hasLikelyMaleFacialHair(it.box, it.confidence) &&
                                                bitmap.isRealHumanSkinFace(it.box, it.confidence) &&
                                                bitmap.hasExposedFemaleNeckToAnkle(it.box, c.fullPersonBox ?: c.primaryPersonBox!!.box, emptyList())
                                        })
                                if (!hasStrongFemaleCue) return@filter false
                            }
                            return@filter c.intimateDetections.any {
                                it.label != NudeLabel.MALE_BREAST_EXPOSED &&
                                    it.label != NudeLabel.MALE_GENITALIA_EXPOSED
                            }
                        }
                        // Unknown cluster (no Porda person & no face): strictly block non-living hallucinations & headless males
                        val nearFemaleCluster = clusters.any { fc ->
                            clusterGenderMap[fc] == ClusterGender.FEMALE &&
                                c.centerX in (fc.minX - fc.width * 0.25f)..(fc.maxX + fc.width * 0.25f) &&
                                c.minY in (fc.minY - 20f)..(fc.maxY + 120f)
                        }
                        val underOrInsideMaleCluster = !hasFemaleGenExposed && !nearFemaleCluster && clusters.any { mc ->
                            if (clusterGenderMap[mc] != ClusterGender.MALE) return@any false
                            val headW = mc.faces.maxOfOrNull { it.box.width } ?: mc.width
                            val isHeadOnly = mc.faces.isNotEmpty() &&
                                mc.width <= headW * 1.80f &&
                                mc.height <= headW * 2.00f
                            val padX = if (isHeadOnly) headW * 1.35f else minOf(mc.width * 0.25f, headW * 0.85f)
                            c.centerX in (mc.minX - padX)..(mc.maxX + padX) &&
                                c.minY >= mc.minY - 20f &&
                                c.minY <= mc.maxY + maxOf(mc.height * 3.5f, headW * 5.0f, 380f)
                        }
                        if (underOrInsideMaleCluster) return@filter false
                        if (bitmap != null && bitmap.isLikelyMedicalOrganOrCellAnimation(BoundingBox(c.minX, c.minY, c.maxX, c.maxY))) {
                            return@filter false
                        }

                        val hasStrongExplicitFemale = c.intimateDetections.any {
                            (it.label == NudeLabel.FEMALE_BREAST_EXPOSED && it.confidence >= 0.38f) ||
                                (it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED && it.confidence >= 0.32f)
                        }
                        val hasMaleAnat = c.intimateDetections.any {
                            it.label == NudeLabel.MALE_BREAST_EXPOSED || it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                        }
                        if (hasMaleAnat) return@filter false
                        if (sceneHasMaleFace && !sceneHasFemaleFace && !hasStrongExplicitFemale) return@filter false

                        val semiCueCount = c.intimateDetections.filter {
                            it.label == NudeLabel.BELLY_EXPOSED ||
                                it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                                it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_COVERED
                        }.map { it.label }.distinct().size
                        val maxFemaleCovered = c.intimateDetections
                            .filter { it.label == NudeLabel.FEMALE_BREAST_COVERED || it.label == NudeLabel.FEMALE_GENITALIA_COVERED }
                            .maxOfOrNull { it.confidence } ?: 0f

                        hasStrongExplicitFemale ||
                            maxFemaleCovered >= 0.68f ||
                            c.intimateDetections.any { it.label == NudeLabel.BUTTOCKS_EXPOSED && it.confidence >= 0.50f } ||
                            c.intimateDetections.any { it.label == NudeLabel.BUTTOCKS_EXPOSED && it.confidence >= 0.42f && bitmap != null && bitmap.getSkinFraction(it.box) >= 0.30f } ||
                            (semiCueCount >= 2 && c.intimateDetections.any {
                                it.label == NudeLabel.FEMALE_BREAST_COVERED || it.label == NudeLabel.FEMALE_GENITALIA_COVERED
                            })
                    }
                    GenderFilter.MALE_ONLY -> {
                        if (g == ClusterGender.FEMALE) return@filter false
                        if (hasFemaleFace && !hasMaleFace && g != ClusterGender.MALE) return@filter false
                        val hasMaleAnat = c.intimateDetections.any {
                            it.label == NudeLabel.MALE_BREAST_EXPOSED || it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                        }
                        if (g == ClusterGender.UNKNOWN && !hasMaleFace && !hasMaleAnat) {
                            val hasFemaleSpecificCue = c.intimateDetections.any {
                                it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                                    it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                                    it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                    it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED
                            }
                            if (hasFemaleSpecificCue || (sceneHasFemaleFace && !sceneHasMaleFace)) {
                                return@filter false
                            }
                        }
                        val maleCue = c.intimateDetections.any {
                            it.label == NudeLabel.MALE_BREAST_EXPOSED ||
                                (g == ClusterGender.MALE && it.label == NudeLabel.FEMALE_BREAST_EXPOSED) ||
                                it.label == NudeLabel.BELLY_EXPOSED ||
                                it.label == NudeLabel.ARMPITS_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_COVERED ||
                                it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                it.label == NudeLabel.ANUS_COVERED ||
                                it.label == NudeLabel.ANUS_EXPOSED ||
                                it.label == NudeLabel.MALE_GENITALIA_EXPOSED
                        }
                        maleCue && (g == ClusterGender.MALE || hasMaleFace || hasMaleAnat || !hasFemaleFace)
                    }
                }
            }

            val keptBodyFaces = keptBodyClusters.flatMap { it.faces }.toSet()
            val primaryFaceByKeptCluster = keptBodyClusters.mapNotNull { c ->
                c.faces.maxByOrNull { it.confidence }
            }.toSet()
            val protectedFaces = when {
                !blurFaces -> correctedFaces.mapNotNull { f ->
                    val inKeptBody = f in keptBodyFaces || keptBodyClusters.any { c ->
                        c.allBoxes.any { b -> f.box.iou(b) > 0.04f }
                    }
                    val isWeakChestGhostUnderKeptFace = f.confidence < 0.38f && primaryFaceByKeptCluster.any { pf ->
                        pf !== f &&
                            pf.confidence >= 0.55f &&
                            abs(f.box.centerX - pf.box.centerX) <= maxOf(pf.box.width, f.box.width) * 0.65f &&
                            f.box.y1 in pf.box.y1..(pf.box.y2 + pf.box.height * 0.80f) &&
                            f.box.y2 <= pf.box.y2 + maxOf(pf.box.height * 2.0f, f.box.height * 1.2f)
                    }
                    if ((f in keptBodyFaces && f !in primaryFaceByKeptCluster) || isWeakChestGhostUnderKeptFace) {
                        null
                    } else if (inKeptBody) {
                        // Protect eyes/nose/upper face while letting body blur cover throat/neck up to the jawline
                        val jawBottom = (f.box.y2 - f.box.height * 0.16f)
                            .coerceAtLeast(f.box.y1 + f.box.height * 0.70f)
                        BoundingBox(f.box.x1, f.box.y1, f.box.x2, jawBottom)
                    } else {
                        f.box
                    }
                }
                genderFilter == GenderFilter.FEMALE_ONLY -> updatedMaleFaces.map { it.box }
                genderFilter == GenderFilter.MALE_ONLY -> updatedFemaleFaces.map { it.box }
                else -> emptyList()
            }

            // Strip any intimate part directly under an opposite-gender face or opposite-gender person cluster
            fun isUnreliableHeadlessSeamSliver(c: PersonCluster): Boolean {
                val pb = c.primaryPersonBox ?: return false
                return c.faces.isEmpty() && pb.fromCroppedTile &&
                    (c.height < c.width * 0.55f || pb.oppositeConfidence >= 0.10f)
            }
            val oppositeGenderClusters = when (genderFilter) {
                GenderFilter.NONE -> emptyList()
                GenderFilter.FEMALE_ONLY -> clusters.filter { clusterGenderMap[it] == ClusterGender.MALE }
                GenderFilter.MALE_ONLY -> clusters.filter { clusterGenderMap[it] == ClusterGender.FEMALE }
                GenderFilter.BOTH -> emptyList()
            }.filterNot(::isUnreliableHeadlessSeamSliver)
            val filteredParts = keptBodyClusters.flatMap { it.intimateDetections }.filter { det ->
                !isUnderOppositeFace(det.box, genderFilter, updatedFemaleFaces, updatedMaleFaces)
            }

            // 6. Build INSTANT WHOLE-BODY BLUR BOXES for semi-nude/nude/exposed target-gender persons (A3)
            val bodyBoxes = if (filteredParts.isNotEmpty() || neckToAnkleExposedClusters.isNotEmpty() || maleBodyOnlyClusters.isNotEmpty()) {
                keptBodyClusters.mapNotNull { c ->
                    val partsInCluster = c.intimateDetections.filter { it in filteredParts }
                    val isDirectBodyTrigger = c in neckToAnkleExposedClusters || c in maleBodyOnlyClusters
                    if (partsInCluster.isEmpty() && !isDirectBodyTrigger) return@mapNotNull null

                    val pBox = c.fullPersonBox
                    val face = c.faces.minByOrNull { it.box.y1 }
                    val fallbackBox = pBox ?: face?.box ?: partsInCluster.firstOrNull()?.box ?: return@mapNotNull null
                    val partMinX = if (partsInCluster.isNotEmpty()) partsInCluster.minOf { it.box.x1 } else fallbackBox.x1
                    val partMaxX = if (partsInCluster.isNotEmpty()) partsInCluster.maxOf { it.box.x2 } else fallbackBox.x2
                    val partMinY = if (partsInCluster.isNotEmpty()) partsInCluster.minOf { it.box.y1 } else fallbackBox.y1
                    val partMaxY = if (partsInCluster.isNotEmpty()) partsInCluster.maxOf { it.box.y2 } else fallbackBox.y2
                    val clusterBounds = BoundingBox(
                        minOf(partMinX, pBox?.x1 ?: partMinX),
                        minOf(partMinY, pBox?.y1 ?: partMinY),
                        maxOf(partMaxX, pBox?.x2 ?: partMaxX),
                        maxOf(partMaxY, pBox?.y2 ?: partMaxY)
                    )

                    val oppositeFacesForClamp = when (genderFilter) {
                        GenderFilter.FEMALE_ONLY -> updatedMaleFaces
                        GenderFilter.MALE_ONLY -> updatedFemaleFaces
                        else -> emptyList()
                    }

                    val isWideSplitScreenSubject = pBox != null && bitmap != null && pBox.width >= bitmap.width * 0.55f

                    fun findNextFaceBelowTopY(colLeft: Float, colRight: Float, refBottomY: Float): Float {
                        var limit = Float.MAX_VALUE
                        for (of in correctedFaces) {
                            if (of in c.faces) continue
                            if (of.box.centerX !in colLeft..colRight) continue
                            val isOpposite = of in oppositeFacesForClamp
                            val isTinyPipInsetFace = !isWideSplitScreenSubject && face != null &&
                                of.box.width < face.box.width * 0.45f
                            val isTinyWeakInsetFace = isOpposite && face != null &&
                                of.confidence < 0.38f && of.box.width < face.box.width * 0.45f
                            if ((isOpposite && isTinyPipInsetFace) || isTinyWeakInsetFace) continue
                            val outsidePBox = pBox == null || of.box.y1 >= pBox.y2 - 20f
                            val isBelowThreshold = if (isOpposite) {
                                of.box.y1 > (face?.box?.y2 ?: refBottomY) + (face?.box?.height ?: 0f) * 0.4f
                            } else {
                                isWideSplitScreenSubject && outsidePBox && of.box.y1 >= refBottomY - 20f
                            }
                            if (isBelowThreshold) {
                                limit = minOf(limit, (of.box.y1 - 6f).coerceAtLeast(refBottomY))
                            }
                        }
                        for (oc in oppositeGenderClusters) {
                            val isTinyPipInsetCluster = !isWideSplitScreenSubject && face != null && (
                                (oc.faces.isNotEmpty() && oc.faces.all { it.box.width < face.box.width * 0.45f }) ||
                                    (oc.faces.isEmpty() && oc.width < face.box.width * 1.40f && oc.height < face.box.height * 1.65f)
                                )
                            val pb = oc.primaryPersonBox
                            val hasStrongClearPorda = pb != null && pb.confidence >= 0.45f && pb.oppositeConfidence < 0.10f && !pb.fromCroppedTile
                            val isTinyWeakInsetCluster = face != null && !hasStrongClearPorda &&
                                (oc.faces.isEmpty() || oc.faces.all { it.confidence < 0.38f && it.box.width < face.box.width * 0.45f }) &&
                                (pb == null || pb.confidence < 0.45f || pb.oppositeConfidence >= 0.10f || pb.fromCroppedTile)
                            if (isTinyPipInsetCluster || isTinyWeakInsetCluster) continue
                            if (oc.centerX in colLeft..colRight && oc.minY > (face?.box?.y2 ?: refBottomY) + (face?.box?.height ?: 0f) * 0.4f) {
                                limit = minOf(limit, (oc.minY - 6f).coerceAtLeast(refBottomY))
                            }
                        }
                        if (isWideSplitScreenSubject && pBox != null) {
                            for (c2 in clusters) {
                                if (c2 === c || c2.primaryPersonBox == null) continue
                                if (c2.minY >= pBox.y2 - 20f && c2.maxX > colLeft && c2.minX < colRight) {
                                    limit = minOf(limit, (c2.minY - 6f).coerceAtLeast(refBottomY))
                                }
                            }
                        }
                        return limit
                    }

                    val rawBox = if (face != null) {
                        val faceW = face.box.width
                        val faceH = face.box.height
                        val personCenterX = if (pBox != null) pBox.centerX else (face.box.centerX + (partMinX + partMaxX) / 2f) / 2f
                        val hasFullPersonWidth = pBox != null && (pBox.height > pBox.width * 1.15f || pBox.width >= faceW * 1.35f)
                        val halfW = if (hasFullPersonWidth) {
                            maxOf(pBox!!.width * 0.52f, minOf(faceW * 1.50f, pBox.width * 0.60f), (partMaxX - partMinX) * 0.56f)
                        } else {
                            maxOf(faceW * 1.50f, (pBox?.width ?: clusterBounds.width) * 0.54f, (partMaxX - partMinX) * 0.62f)
                        }
                        val faceLeftMin = (face.box.centerX - faceW * 1.25f).coerceAtLeast(0f)
                        val faceRightMax = face.box.centerX + faceW * 1.25f
                        val left = minOf((personCenterX - halfW).coerceAtLeast(0f), pBox?.x1 ?: Float.MAX_VALUE, faceLeftMin, partMinX - 10f).coerceAtLeast(0f)
                        val right = maxOf(personCenterX + halfW, pBox?.x2 ?: 0f, faceRightMax, partMaxX + 10f)

                        // A4: When face blurring is ON, cover head & face; otherwise reach smoothly up through the throat/neck to the jaw line
                        val topY = if (blurFaces) {
                            minOf(padFaceBox(face.box).y1, pBox?.y1 ?: face.box.y1)
                        } else {
                            (face.box.y2 - faceH * 0.14f)
                                .coerceAtLeast(face.box.y1 + faceH * 0.72f)
                                .coerceAtLeast(0f)
                        }

                        val hasLower = partsInCluster.any {
                            it.label == NudeLabel.FEET_EXPOSED ||
                                it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                                it.label == NudeLabel.MALE_GENITALIA_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_COVERED ||
                                it.label == NudeLabel.BELLY_EXPOSED ||
                                it.box.y2 > face.box.y2 + faceH * 2.6f
                        }
                        val faceReachY = face.box.y2 + faceH * (if (c in neckToAnkleExposedClusters || hasLower) 8.6f else 7.2f)
                        val hasTorsoPBox = pBox != null && pBox.y2 > face.box.y2 + faceH * 0.5f
                        val scanStartY = maxOf(partMaxY, face.box.y2 + faceH * 1.1f)
                        val containerBottom = bitmap?.findMediaContainerBottom(scanStartY, clusterBounds) ?: Float.MAX_VALUE
                        val nextFaceTopY = findNextFaceBelowTopY(left, right, pBox?.y2 ?: (face.box.y2 + faceH * 0.5f))
                        val hasSplitBoundaryBelowPBox = pBox != null && (
                            nextFaceTopY < Float.MAX_VALUE ||
                                containerBottom <= pBox.y2 + maxOf(faceH * 0.85f, 140f)
                            )
                        val clampWideTorsoOnly = shouldClampWideTorsoOnly(
                            isWideSplitScreenSubject = isWideSplitScreenSubject,
                            hasFullPersonWidth = hasFullPersonWidth,
                            hasBitmap = bitmap != null,
                            hasSplitBoundaryBelowPBox = hasSplitBoundaryBelowPBox
                        )
                        val naturalBottomY = if (clampWideTorsoOnly && hasTorsoPBox && !hasLower) {
                            maxOf(partMaxY + 25f, pBox!!.y2 + 12f)
                        } else {
                            maxOf(partMaxY + 25f, pBox?.y2 ?: 0f, faceReachY)
                        }
                        val seamCapY = if (splitSeamY != null && face.box.y2 <= splitSeamY + 35f) splitSeamY else Float.MAX_VALUE
                        val verticalCap = minOf(containerBottom, nextFaceTopY, seamCapY)
                        var finalLeft = left
                        var finalRight = right
                        var bottomY = maxOf(
                            minOf(partMaxY + 15f, verticalCap),
                            minOf(naturalBottomY, verticalCap)
                        )
                        if (bitmap != null && !(isWideSplitScreenSubject && hasSplitBoundaryBelowPBox && !hasLower)) {
                            val prelimBox = BoundingBox(finalLeft, topY, finalRight, bottomY)
                            val legLimit = minOf(
                                maxOf(face.box.y2 + faceH * 11.5f, bottomY + maxOf(pBox?.height ?: 0f, faceH * 4.5f)),
                                verticalCap
                            )
                            // If NudeNet detected lower body parts, use them directly instead of relying only on skin scanning
                            if (hasLower) {
                                val lowerParts = partsInCluster.filter {
                                    it.label == NudeLabel.FEET_EXPOSED ||
                                        it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                        it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                                        it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                        it.label == NudeLabel.BUTTOCKS_COVERED ||
                                        it.label == NudeLabel.BELLY_EXPOSED ||
                                        (it.box.y1 > face.box.y2 + faceH * 1.5f && it.box.y2 > bottomY)
                                }
                                if (lowerParts.isNotEmpty()) {
                                    val lowerMinX = lowerParts.minOf { it.box.x1 }
                                    val lowerMaxX = lowerParts.maxOf { it.box.x2 }
                                    val lowerMaxY = lowerParts.maxOf { it.box.y2 }
                                    bottomY = maxOf(bottomY, minOf(lowerMaxY + 20f, verticalCap))
                                    finalLeft = minOf(finalLeft, (lowerMinX - 10f).coerceAtLeast(0f))
                                    finalRight = maxOf(finalRight, lowerMaxX + 10f)
                                }
                            }
                            // Supplement with skin-based leg detection for exposed skin not caught by NudeNet
                            val legExtent = bitmap.findExposedLegExtent(prelimBox, legLimit)
                            if (legExtent != null) {
                                bottomY = maxOf(bottomY, minOf(legExtent.bottom + 14f, verticalCap))
                                finalLeft = minOf(finalLeft, (legExtent.left - 8f).coerceAtLeast(0f))
                                finalRight = maxOf(finalRight, legExtent.right + 8f)
                            }
                        }
                        if (bitmap != null && !isWideSplitScreenSubject) {
                            var armMinLeftX = 0f
                            var armMaxRightX = bitmap.width.toFloat()
                            for (oc in oppositeGenderClusters) {
                                if (oc.maxY > topY && oc.minY < bottomY && abs(oc.centerX - clusterBounds.centerX) > 25f) {
                                    if (oc.centerX < clusterBounds.centerX) {
                                        armMinLeftX = maxOf(armMinLeftX, (oc.maxX + 6f).coerceAtMost(finalLeft))
                                    } else {
                                        armMaxRightX = minOf(armMaxRightX, (oc.minX - 6f).coerceAtLeast(finalRight))
                                    }
                                }
                            }
                            for (of in oppositeFacesForClamp) {
                                if ((of.box.y2 + of.box.height * 5f) > topY && of.box.y1 < bottomY && abs(of.box.centerX - clusterBounds.centerX) > 25f) {
                                    if (of.box.centerX < clusterBounds.centerX) {
                                        armMinLeftX = maxOf(armMinLeftX, (of.box.x2 + 6f).coerceAtMost(finalLeft))
                                    } else {
                                        armMaxRightX = minOf(armMaxRightX, (of.box.x1 - 6f).coerceAtLeast(finalRight))
                                    }
                                }
                            }
                            val armExtent = bitmap.findExposedArmExtent(
                                bodyBox = BoundingBox(finalLeft, topY, finalRight, bottomY),
                                faceBox = face.box,
                                minLeftX = armMinLeftX,
                                maxRightX = armMaxRightX
                            )
                            if (armExtent != null) {
                                finalLeft = minOf(finalLeft, armExtent.first)
                                finalRight = maxOf(finalRight, armExtent.second)
                            }
                        }
                        if (bitmap != null) {
                            try {
                                Log.d(
                                    TAG,
                                    "bodyBox face=${face.box} fConf=${"%.2f".format(face.confidence)} " +
                                        "pGen=${c.primaryPersonBox?.gender}:${"%.2f".format(c.primaryPersonBox?.confidence ?: 0f)}/${"%.2f".format(c.primaryPersonBox?.oppositeConfidence ?: 0f)} " +
                                        "neck=${c in neckToAnkleExposedClusters} pBox=$pBox parts=${partsInCluster.size} wide=$isWideSplitScreenSubject " +
                                        "natY=$naturalBottomY contY=$containerBottom nextY=$nextFaceTopY " +
                                        "oppC=${oppositeGenderClusters.size} oppF=${oppositeFacesForClamp.size} " +
                                        "out=(${finalLeft.toInt()},${topY.toInt()},${finalRight.toInt()},${bottomY.toInt()})"
                                )
                            } catch (_: Throwable) {}
                        }
                        BoundingBox(finalLeft, topY, finalRight, bottomY)
                    } else if (pBox != null) {
                        val topPart = partsInCluster.minByOrNull { it.box.y1 }
                        val topPartH = maxOf(topPart?.box?.height ?: (pBox.height * 0.25f), 1f)
                        val padX = maxOf(pBox.width * 0.06f, 12f)
                        var finalLeft = minOf(pBox.x1 - padX, partMinX - 12f).coerceAtLeast(0f)
                        var finalRight = maxOf(pBox.x2 + padX, partMaxX + 12f)
                        val topY = if (blurFaces) {
                            (pBox.y1 - pBox.height * 0.05f).coerceAtLeast(0f)
                        } else if (topPart != null) {
                            minOf(
                                pBox.y1 + pBox.height * 0.15f,
                                partMinY - maxOf(topPartH * 0.75f, 18f)
                            ).coerceAtLeast(0f)
                        } else {
                            (pBox.y1 + pBox.height * 0.15f).coerceAtLeast(0f)
                        }
                        val naturalBottomY = maxOf(pBox.y2 + 16f, partMaxY + 24f)
                        val containerBottom = bitmap?.findMediaContainerBottom(partMaxY, clusterBounds) ?: Float.MAX_VALUE
                        val nextFaceTopY = findNextFaceBelowTopY(finalLeft, finalRight, pBox.y2)
                        val seamCapY = if (splitSeamY != null && pBox.y2 <= splitSeamY + 35f) splitSeamY else Float.MAX_VALUE
                        val verticalCap = minOf(containerBottom, nextFaceTopY, seamCapY)
                        var bottomY = maxOf(minOf(partMaxY + 15f, verticalCap), minOf(naturalBottomY, verticalCap))
                        if (bitmap != null) {
                            val prelimBox = BoundingBox(finalLeft, topY, finalRight, bottomY)
                            val legLimit = minOf(naturalBottomY + maxOf(clusterBounds.height * 0.65f, 260f), verticalCap)
                            val lowerParts = partsInCluster.filter {
                                it.label == NudeLabel.FEET_EXPOSED ||
                                    it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                    it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                                    it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                    it.label == NudeLabel.BUTTOCKS_COVERED ||
                                    it.label == NudeLabel.BELLY_EXPOSED ||
                                    (it.box.y1 > pBox.y1 + pBox.height * 0.4f && it.box.y2 > bottomY)
                            }
                            if (lowerParts.isNotEmpty()) {
                                bottomY = maxOf(bottomY, minOf(lowerParts.maxOf { it.box.y2 } + 20f, verticalCap))
                                finalLeft = minOf(finalLeft, (lowerParts.minOf { it.box.x1 } - 10f).coerceAtLeast(0f))
                                finalRight = maxOf(finalRight, lowerParts.maxOf { it.box.x2 } + 10f)
                            }
                            val legExtent = bitmap.findExposedLegExtent(prelimBox, legLimit)
                            if (legExtent != null) {
                                bottomY = maxOf(bottomY, minOf(legExtent.bottom + 14f, verticalCap))
                                // Always use full leg extent width regardless of hasLower to cover bare legs in grid thumbnails
                                finalLeft = minOf(finalLeft, (legExtent.left - 8f).coerceAtLeast(0f))
                                finalRight = maxOf(finalRight, legExtent.right + 8f)
                            }
                        }
                        if (bitmap != null) {
                            try {
                                Log.d(
                                    TAG,
                                    "bodyBox headless pGen=${c.primaryPersonBox?.gender}:${"%.2f".format(c.primaryPersonBox?.confidence ?: 0f)}/${"%.2f".format(c.primaryPersonBox?.oppositeConfidence ?: 0f)} " +
                                        "neck=${c in neckToAnkleExposedClusters} pBox=$pBox parts=${partsInCluster.size} " +
                                        "out=(${finalLeft.toInt()},${topY.toInt()},${finalRight.toInt()},${bottomY.toInt()})"
                                )
                            } catch (_: Throwable) {}
                        }
                        BoundingBox(finalLeft, topY, finalRight, bottomY)
                    } else {
                        val partW = maxOf(partMaxX - partMinX, 1f)
                        val partH = maxOf(partMaxY - partMinY, 1f)
                        val topPart = partsInCluster.minByOrNull { it.box.y1 }!!
                        val topPartH = maxOf(topPart.box.height, 1f)
                        val padX = maxOf(partW * 0.32f, 24f)
                        var finalLeft = (partMinX - padX).coerceAtLeast(0f)
                        var finalRight = partMaxX + padX
                        val hasBacksideOnly = partsInCluster.any {
                            it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_COVERED ||
                                it.label == NudeLabel.ANUS_EXPOSED
                        }
                        val hasUpperChest = partsInCluster.any {
                            it.label == NudeLabel.FEMALE_BREAST_COVERED ||
                                it.label == NudeLabel.FEMALE_BREAST_EXPOSED ||
                                it.label == NudeLabel.MALE_BREAST_EXPOSED ||
                                it.label == NudeLabel.ARMPITS_EXPOSED
                        }
                        val hasLower = partsInCluster.any {
                            it.label == NudeLabel.FEET_EXPOSED ||
                                it.label == NudeLabel.BELLY_EXPOSED ||
                                it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                                it.label == NudeLabel.MALE_GENITALIA_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                it.label == NudeLabel.BUTTOCKS_COVERED
                        }
                        val topY = when {
                            hasBacksideOnly -> (partMinY - topPartH * 2.2f).coerceAtLeast(0f)
                            blurFaces && hasUpperChest -> (partMinY - topPartH * 1.45f).coerceAtLeast(0f)
                            hasUpperChest -> (partMinY - topPartH * 0.95f).coerceAtLeast(0f)
                            else -> (partMinY - topPartH * 1.25f).coerceAtLeast(0f)
                        }
                        val naturalBottomY = partMaxY + partH * 0.65f
                        val containerBottom = bitmap?.findMediaContainerBottom(partMaxY, clusterBounds) ?: Float.MAX_VALUE
                        var bottomY = maxOf(partMaxY + 15f, minOf(naturalBottomY, containerBottom))
                        if (bitmap != null) {
                            val prelimBox = BoundingBox(finalLeft, topY, finalRight, bottomY)
                            val legLimit = minOf(naturalBottomY + maxOf(clusterBounds.height * 0.65f, 260f), containerBottom)
                            if (hasLower) {
                                val lowerParts = partsInCluster.filter {
                                    it.label == NudeLabel.FEET_EXPOSED ||
                                        it.label == NudeLabel.FEMALE_GENITALIA_COVERED ||
                                        it.label == NudeLabel.FEMALE_GENITALIA_EXPOSED ||
                                        it.label == NudeLabel.BUTTOCKS_EXPOSED ||
                                        it.label == NudeLabel.BUTTOCKS_COVERED ||
                                        it.label == NudeLabel.BELLY_EXPOSED ||
                                        (it.box.y1 > partMinY + partH * 0.3f && it.box.y2 > bottomY)
                                }
                                if (lowerParts.isNotEmpty()) {
                                    bottomY = maxOf(bottomY, minOf(lowerParts.maxOf { it.box.y2 } + 20f, containerBottom))
                                    finalLeft = minOf(finalLeft, (lowerParts.minOf { it.box.x1 } - 10f).coerceAtLeast(0f))
                                    finalRight = maxOf(finalRight, lowerParts.maxOf { it.box.x2 } + 10f)
                                }
                            }
                            val legExtent = bitmap.findExposedLegExtent(prelimBox, legLimit)
                            if (legExtent != null) {
                                bottomY = maxOf(bottomY, minOf(legExtent.bottom + 14f, containerBottom))
                                // Always use full leg extent width regardless of hasLower to cover bare legs in grid thumbnails
                                finalLeft = minOf(finalLeft, (legExtent.left - 8f).coerceAtLeast(0f))
                                finalRight = maxOf(finalRight, legExtent.right + 8f)
                            }
                        }
                        if (bitmap != null) {
                            try {
                                Log.d(
                                    TAG,
                                    "bodyBox orphan parts=${partsInCluster.joinToString(",") { "${it.label}:${"%.2f".format(it.confidence)}" }} " +
                                        "out=(${finalLeft.toInt()},${topY.toInt()},${finalRight.toInt()},${bottomY.toInt()})"
                                )
                            } catch (_: Throwable) {}
                        }
                        BoundingBox(finalLeft, topY, finalRight, bottomY)
                    }

                    clampAwayFromOppositeGender(
                        box = rawBox,
                        subjectCenterX = clusterBounds.centerX,
                        protectedMinX = partMinX,
                        protectedMaxX = partMaxX,
                        oppositeClusters = oppositeGenderClusters,
                        oppositeFaces = if (genderFilter == GenderFilter.FEMALE_ONLY) updatedMaleFaces else updatedFemaleFaces,
                        splitSeamY = splitSeamY
                    )
                }.filter { it.width > 8f && it.height > 8f }
            } else {
                emptyList()
            }

            // Combine whole-body semi-nude boxes + always-on target face boxes without merging across opposite-gender people
            val oppositeBounds = oppositeGenderClusters.map { BoundingBox(it.minX, it.minY, it.maxX, it.maxY) } +
                when (genderFilter) {
                    GenderFilter.FEMALE_ONLY -> updatedMaleFaces.map { it.box }
                    GenderFilter.MALE_ONLY -> updatedFemaleFaces.map { it.box }
                    else -> emptyList()
                }
            val allCandidateBlurBoxes = mergeAdjacentBoxes(bodyBoxes + faceBlurBoxes, oppositeBounds)

            return FilteredDetections(
                toBlur = filteredParts,
                faces = correctedFaces,
                hasNsfwContent = allCandidateBlurBoxes.isNotEmpty(),
                mergedBlurBoxes = allCandidateBlurBoxes,
                faceBlurBoxes = faceBlurBoxes,
                protectedFaces = protectedFaces
            )
        }

        internal fun clampAwayFromOppositeGender(
            box: BoundingBox,
            subjectCenterX: Float,
            protectedMinX: Float,
            protectedMaxX: Float,
            oppositeClusters: List<PersonCluster>,
            oppositeFaces: List<Detection>,
            splitSeamY: Float? = null
        ): BoundingBox {
            if (oppositeClusters.isEmpty() && oppositeFaces.isEmpty()) return box
            var x1 = box.x1
            var x2 = box.x2
            val oppBarriers = mutableListOf<Triple<Float, Float, Float>>()
            for (oc in oppositeClusters) {
                if (splitSeamY != null && (
                    (box.centerY > splitSeamY && oc.maxY <= splitSeamY + 35f) ||
                        (box.centerY < splitSeamY && oc.minY >= splitSeamY - 35f)
                    )
                ) {
                    continue
                }
                val vertOverlap = minOf(oc.maxY, box.y2) - maxOf(oc.minY, box.y1)
                val minSideBySideOverlap = minOf(box.height, oc.height) * 0.25f
                if (vertOverlap >= minSideBySideOverlap && abs(oc.centerX - subjectCenterX) > 25f) {
                    val oppFace = oc.faces.minByOrNull { it.box.y1 }?.box
                    val leftHardStop = minOf(oppFace?.x1?.minus(4f) ?: Float.MAX_VALUE, oc.centerX - maxOf(oc.width * 0.18f, 16f))
                    val rightHardStop = maxOf(oppFace?.x2?.plus(4f) ?: 0f, oc.centerX + maxOf(oc.width * 0.18f, 16f))
                    oppBarriers.add(Triple(oc.centerX, leftHardStop, rightHardStop))
                }
            }
            for (of in oppositeFaces) {
                if (splitSeamY != null && (
                    (box.centerY > splitSeamY && of.box.y2 <= splitSeamY + 35f) ||
                        (box.centerY < splitSeamY && of.box.y1 >= splitSeamY - 35f)
                    )
                ) {
                    continue
                }
                val oppBodyBottom = of.box.y2 + of.box.height * 5f
                val vertOverlap = minOf(oppBodyBottom, box.y2) - maxOf(of.box.y1, box.y1)
                val minSideBySideOverlap = minOf(box.height, of.box.height * 2.5f) * 0.25f
                if (vertOverlap >= minSideBySideOverlap && of.box.y1 < box.y2 - 24f && abs(of.box.centerX - subjectCenterX) > 25f) {
                    oppBarriers.add(Triple(of.box.centerX, of.box.x1 - 4f, of.box.x2 + 4f))
                }
            }

            for ((oppCx, leftHardStop, rightHardStop) in oppBarriers) {
                val midpoint = (subjectCenterX + oppCx) / 2f
                if (oppCx < subjectCenterX) {
                    val clampLeft = minOf(midpoint + 2f, maxOf(protectedMinX, rightHardStop))
                    x1 = maxOf(x1, clampLeft)
                } else if (oppCx > subjectCenterX) {
                    val clampRight = maxOf(midpoint - 2f, minOf(protectedMaxX, leftHardStop))
                    x2 = minOf(x2, clampRight)
                }
            }
            return BoundingBox(x1, box.y1, maxOf(x2, x1 + 8f), box.y2)
        }

        private fun isUnderOppositeFace(
            box: BoundingBox,
            genderFilter: GenderFilter,
            femaleFaces: List<Detection>,
            maleFaces: List<Detection>
        ): Boolean {
            val (oppFaces, sameFaces) = when (genderFilter) {
                GenderFilter.NONE -> return false
                GenderFilter.FEMALE_ONLY -> maleFaces to femaleFaces
                GenderFilter.MALE_ONLY -> femaleFaces to maleFaces
                GenderFilter.BOTH -> return false
            }
            return oppFaces.any { opp ->
                val bodyTop = opp.box.y1 - 10f
                val bodyBottom = opp.box.y2 + opp.box.height * 5.0f
                val colLeft = opp.box.centerX - opp.box.width * 1.2f
                val colRight = opp.box.centerX + opp.box.width * 1.2f
                val closerSame = sameFaces.any { same ->
                    hypot(same.box.centerX - box.centerX, same.box.y2 - box.y1) <
                        hypot(opp.box.centerX - box.centerX, opp.box.y2 - box.y1)
                }
                !closerSame && box.centerY in bodyTop..bodyBottom && box.centerX in colLeft..colRight
            }
        }

        internal fun shouldClampWideTorsoOnly(
            isWideSplitScreenSubject: Boolean,
            hasFullPersonWidth: Boolean,
            hasBitmap: Boolean,
            hasSplitBoundaryBelowPBox: Boolean
        ): Boolean = (isWideSplitScreenSubject && hasSplitBoundaryBelowPBox) ||
            (!hasBitmap && hasFullPersonWidth)

        /**
         * Drops sheared/tile-cropped same-gender partial faces that are >= 65% contained inside
         * a fuller same-gender face box (e.g. a top-tile cut across a large portrait face whose
         * IoU falls below 0.45 but whose smaller y1 would otherwise hijack cluster.primaryFace).
         */
        fun suppressContainedSameGenderFaces(faces: List<Detection>): List<Detection> {
            if (faces.size <= 1) return faces
            val sorted = faces.sortedByDescending { it.confidence }
            val kept = mutableListOf<Detection>()
            for (cand in sorted) {
                val overlapIdx = kept.indexOfFirst { ex ->
                    if (ex.label != cand.label) return@indexOfFirst false
                    val a = ex.box
                    val b = cand.box
                    val ix = (minOf(a.x2, b.x2) - maxOf(a.x1, b.x1)).coerceAtLeast(0f)
                    val iy = (minOf(a.y2, b.y2) - maxOf(a.y1, b.y1)).coerceAtLeast(0f)
                    val minArea = minOf(a.width * a.height, b.width * b.height).coerceAtLeast(1f)
                    val containment = (ix * iy) / minArea
                    val isChestShiftedGhost = ex.confidence >= 0.55f &&
                        cand.confidence < 0.38f &&
                        ex.confidence >= cand.confidence * 2.0f &&
                        abs(b.centerX - a.centerX) <= maxOf(a.width, b.width) * 0.50f &&
                        b.y1 in (a.y1 - a.height * 0.20f)..(a.y2 + a.height * 0.25f) &&
                        b.y2 <= a.y2 + maxOf(a.height * 1.8f, b.height * 1.2f)
                    containment >= 0.65f ||
                        (ex.confidence >= cand.confidence * 1.8f && (containment >= 0.45f || a.iou(b) >= 0.18f)) ||
                        isChestShiftedGhost
                }
                if (overlapIdx < 0) {
                    kept.add(cand)
                } else {
                    val ex = kept[overlapIdx]
                    val exArea = ex.box.width * ex.box.height
                    val candArea = cand.box.width * cand.box.height
                    if (candArea > exArea * 1.6f && cand.confidence >= ex.confidence * 0.80f) {
                        kept[overlapIdx] = cand
                    }
                }
            }
            return kept
        }

        /**
         * Resolves overlapping FACE_FEMALE and FACE_MALE boxes on the exact same face (IoU > 0.40)
         * so a low-confidence phantom opposite-gender face cannot poison cluster gender inference.
         * When [keepCloseTies] is true (inside NMS), preserves close opposite-gender ties so
         * [filterDetectionsPure] can break them using Porda gender + chest context.
         */
        fun suppressOverlappingOppositeFaces(
            faces: List<Detection>,
            personDetections: List<PersonGenderBox> = emptyList(),
            rawNsfwParts: List<Detection> = emptyList(),
            keepCloseTies: Boolean = false,
            bitmap: Bitmap? = null
        ): List<Detection> {
            if (faces.size <= 1) return faces
            fun hasClearFemaleChestContext(faceBox: BoundingBox): Boolean {
                if (personDetections.isEmpty()) return false
                return personDetections.any { pb ->
                    pb.gender == PersonGender.FEMALE &&
                        pb.confidence >= 0.28f &&
                        pb.oppositeConfidence < 0.02f &&
                        faceBox.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                        faceBox.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2 &&
                        rawNsfwParts.none { det ->
                            (det.label == NudeLabel.MALE_BREAST_EXPOSED || det.label == NudeLabel.MALE_GENITALIA_EXPOSED) &&
                                det.confidence >= 0.18f &&
                                det.box.centerX in (pb.box.x1 - pb.box.width * 0.10f)..(pb.box.x2 + pb.box.width * 0.10f) &&
                                det.box.centerY in pb.box.y1..pb.box.y2
                        } &&
                        (rawNsfwParts.any { det ->
                            (det.label == NudeLabel.FEMALE_BREAST_COVERED || det.label == NudeLabel.FEMALE_BREAST_EXPOSED) &&
                                det.confidence >= 0.24f &&
                                det.box.centerX in (pb.box.x1 - pb.box.width * 0.10f)..(pb.box.x2 + pb.box.width * 0.10f) &&
                                det.box.centerY in pb.box.y1..pb.box.y2
                        } || (bitmap != null && !bitmap.hasLikelyMaleFacialHair(faceBox, 0.30f) &&
                            bitmap.hasExposedFemaleNeckToAnkle(faceBox, pb.box, emptyList())))
                }
            }
            fun hasMatchingPordaMale(faceBox: BoundingBox): Boolean {
                if (personDetections.isEmpty()) return false
                return personDetections.any { pb ->
                    pb.gender == PersonGender.MALE &&
                        pb.confidence >= 0.25f &&
                        pb.confidence >= pb.oppositeConfidence * 1.4f &&
                        faceBox.centerX in (pb.box.x1 - pb.box.width * 0.15f)..(pb.box.x2 + pb.box.width * 0.15f) &&
                        faceBox.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2
                }
            }
            val sorted = faces.sortedByDescending { it.confidence }
            val kept = mutableListOf<Detection>()
            for (cand in sorted) {
                val overlapIdx = kept.indexOfFirst { ex ->
                    val a = ex.box
                    val b = cand.box
                    if (a.iou(b) > 0.40f) {
                        true
                    } else {
                        val ix = (minOf(a.x2, b.x2) - maxOf(a.x1, b.x1)).coerceAtLeast(0f)
                        val iy = (minOf(a.y2, b.y2) - maxOf(a.y1, b.y1)).coerceAtLeast(0f)
                        val minArea = minOf(a.width * a.height, b.width * b.height).coerceAtLeast(1f)
                        val minDim = minOf(maxOf(a.width, a.height), maxOf(b.width, b.height)).coerceAtLeast(1f)
                        (ix * iy) / minArea > 0.65f && hypot(a.centerX - b.centerX, a.centerY - b.centerY) < minDim * 0.45f
                    }
                }
                if (overlapIdx < 0) {
                    kept.add(cand)
                } else {
                    val existing = kept[overlapIdx]
                    if (keepCloseTies) {
                        if (existing.label != cand.label && cand.confidence >= existing.confidence * 0.55f) {
                            kept.add(cand)
                        }
                    } else if (existing.label == NudeLabel.FACE_MALE &&
                        cand.label == NudeLabel.FACE_FEMALE &&
                        existing.confidence < 0.68f &&
                        cand.confidence >= 0.22f &&
                        hasClearFemaleChestContext(cand.box)
                    ) {
                        kept[overlapIdx] = cand
                    } else if (existing.label == NudeLabel.FACE_FEMALE &&
                        cand.label == NudeLabel.FACE_MALE &&
                        cand.confidence >= 0.28f &&
                        !hasClearFemaleChestContext(existing.box) &&
                        (cand.confidence >= existing.confidence * 0.85f ||
                            (cand.confidence >= existing.confidence * 0.60f && hasMatchingPordaMale(cand.box)))
                    ) {
                        kept[overlapIdx] = cand
                    }
                }
            }
            return kept
        }

        /**
         * Returns true when a split-tile non-face detection touches the tile's interior cut seam
         * while its full extent fits strictly inside the partner tile's overlap band (so the partner
         * tile already sees it un-cut, making the seam-sheared box redundant/artifactual).
         */
        internal fun isTileSeamClipped(
            box: BoundingBox,
            tileX: Int,
            tileY: Int,
            tileW: Int,
            tileH: Int,
            fullW: Int,
            fullH: Int,
            overlapMinX: Int = 0,
            overlapMaxX: Int = fullW,
            overlapMinY: Int = 0,
            overlapMaxY: Int = fullH,
            marginPx: Float = 14f
        ): Boolean {
            if (tileY == 0 && tileH < fullH) {
                if (box.y2 >= tileH - marginPx && box.y1 >= overlapMinY + marginPx) return true
            }
            if (tileY > 0 && tileY + tileH <= fullH) {
                if (box.y1 <= tileY + marginPx && box.y2 <= overlapMaxY - marginPx) return true
            }
            if (tileX == 0 && tileW < fullW) {
                if (box.x2 >= tileW - marginPx && box.x1 >= overlapMinX + marginPx) return true
            }
            if (tileX > 0 && tileX + tileW <= fullW) {
                if (box.x1 <= tileX + marginPx && box.x2 <= overlapMaxX - marginPx) return true
            }
            return false
        }

        fun mergeAdjacentBoxes(
            boxes: List<BoundingBox>,
            oppositeBounds: List<BoundingBox> = emptyList()
        ): List<BoundingBox> {
            if (boxes.size <= 1) return boxes
            val remaining = boxes.toMutableList()
            val merged = mutableListOf<BoundingBox>()

            while (remaining.isNotEmpty()) {
                var curr = remaining.removeAt(0)
                var changed = true
                while (changed) {
                    changed = false
                    var i = 0
                    while (i < remaining.size) {
                        val cand = remaining[i]
                        val ox = minOf(curr.x2, cand.x2) - maxOf(curr.x1, cand.x1)
                        val oy = minOf(curr.y2, cand.y2) - maxOf(curr.y1, cand.y1)
                        val iou = curr.iou(cand)
                        val shouldMerge = (ox > -12f && oy > -16f) &&
                            (iou > 0.08f || (ox > minOf(curr.width, cand.width) * 0.35f && oy > -16f))
                        if (shouldMerge) {
                            val mergedBox = BoundingBox(
                                minOf(curr.x1, cand.x1),
                                minOf(curr.y1, cand.y1),
                                maxOf(curr.x2, cand.x2),
                                maxOf(curr.y2, cand.y2)
                            )
                            val crossesOpposite = oppositeBounds.any { opp ->
                                opp.y2 >= mergedBox.y1 && opp.y1 <= mergedBox.y2 && (
                                    opp.centerX in minOf(curr.centerX, cand.centerX)..maxOf(curr.centerX, cand.centerX) ||
                                        (opp.centerX in mergedBox.x1..mergedBox.x2 &&
                                            opp.centerX !in curr.x1..curr.x2 &&
                                            opp.centerX !in cand.x1..cand.x2)
                                    )
                            }
                            if (crossesOpposite) {
                                i++
                            } else {
                                curr = mergedBox
                                remaining.removeAt(i)
                                changed = true
                            }
                        } else {
                            i++
                        }
                    }
                }
                merged.add(curr)
            }
            return merged
        }
    }

    private val ortEnvironment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val ortSession: OrtSession
    private val mutex = Mutex()
    private val sessionLock = Any()
    @Volatile private var isClosed = false

    init {
        val modelBytes = context.assets.open(MODEL_FILE).use { it.readBytes() }
        val sessionOptions = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }
        ortSession = ortEnvironment.createSession(modelBytes, sessionOptions)
        Log.d(TAG, "NudeNet model loaded successfully")
    }

    suspend fun detect(
        bitmap: Bitmap,
        includeQuadrants: Boolean = true,
        extraFocusBand: BoundingBox? = null
    ): List<Detection> = withContext(Dispatchers.Default) {
        mutex.withLock {
            if (isClosed) return@withContext emptyList()

            val originalWidth = bitmap.width.toFloat()
            val originalHeight = bitmap.height.toFloat()
            val aspectRatio = originalHeight / originalWidth
            val allDetections = mutableListOf<Detection>()

            val isSinglePassPortraitReel = !includeQuadrants && aspectRatio > 1.35f && originalHeight > 600f && extraFocusBand == null
            if (isSinglePassPortraitReel) {
                val topY = (originalHeight * 0.04f).toInt().coerceIn(0, bitmap.height - 1)
                val tileH = (originalHeight * 0.82f).toInt().coerceAtMost(bitmap.height - topY)
                if (tileH > 32) {
                    try {
                        val tile = Bitmap.createBitmap(bitmap, 0, topY, bitmap.width, tileH)
                        allDetections.addAll(runInference(tile, 0f, topY.toFloat()))
                        tile.recycle()
                    } catch (e: Exception) {
                        Log.w(TAG, "Reel viewport pass skipped", e)
                    }
                } else {
                    allDetections.addAll(runInference(bitmap, 0f, 0f))
                }
            } else {
                // 1. Global letterboxed pass
                allDetections.addAll(runInference(bitmap, 0f, 0f))

                // 2. Aspect-preserving 2-tile split (portrait halves for grids when includeQuadrants=true; landscape halves for 21:9 movies)
                if (includeQuadrants && aspectRatio > 1.30f && originalHeight > 600f) {
                    val stripH = (originalHeight * 0.58f).toInt().coerceAtLeast(1)
                    val botY = (originalHeight * 0.42f).toInt().coerceIn(0, bitmap.height - 1)
                    val tiles = listOf(
                        intArrayOf(0, 0, bitmap.width, stripH),
                        intArrayOf(0, botY, bitmap.width, bitmap.height - botY)
                    )
                    for (t in tiles) {
                        val w = t[2]
                        val h = minOf(t[3], bitmap.height - t[1])
                        if (w <= 32 || h <= 32) continue
                        try {
                            val tile = Bitmap.createBitmap(bitmap, t[0], t[1], w, h)
                            val hits = runInference(tile, t[0].toFloat(), t[1].toFloat()).filterNot { det ->
                                isTileSeamClipped(
                                    box = det.box,
                                    tileX = t[0],
                                    tileY = t[1],
                                    tileW = w,
                                    tileH = h,
                                    fullW = bitmap.width,
                                    fullH = bitmap.height,
                                    overlapMinY = botY,
                                    overlapMaxY = stripH
                                )
                            }
                            allDetections.addAll(hits)
                            tile.recycle()
                        } catch (e: Exception) {
                            Log.w(TAG, "Portrait tile skipped at y=${t[1]}", e)
                        }
                    }
                } else if (aspectRatio < 0.78f && originalWidth > 600f) {
                    val stripW = (originalWidth * 0.58f).toInt().coerceAtLeast(1)
                    val rightX = (originalWidth * 0.42f).toInt().coerceIn(0, bitmap.width - 1)
                    val tiles = listOf(
                        intArrayOf(0, 0, stripW, bitmap.height),
                        intArrayOf(rightX, 0, bitmap.width - rightX, bitmap.height)
                    )
                    for (t in tiles) {
                        val w = minOf(t[2], bitmap.width - t[0])
                        val h = t[3]
                        if (w <= 32 || h <= 32) continue
                        try {
                            val tile = Bitmap.createBitmap(bitmap, t[0], t[1], w, h)
                            val hits = runInference(tile, t[0].toFloat(), t[1].toFloat()).filterNot { det ->
                                isTileSeamClipped(
                                    box = det.box,
                                    tileX = t[0],
                                    tileY = t[1],
                                    tileW = w,
                                    tileH = h,
                                    fullW = bitmap.width,
                                    fullH = bitmap.height,
                                    overlapMinX = rightX,
                                    overlapMaxX = stripW
                                )
                            }
                            allDetections.addAll(hits)
                            tile.recycle()
                        } catch (e: Exception) {
                            Log.w(TAG, "Landscape tile skipped at x=${t[0]}", e)
                        }
                    }
                }
            }

            if (extraFocusBand != null && extraFocusBand.height < originalHeight * 0.90f) {
                val bx = extraFocusBand.x1.toInt().coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                val by = extraFocusBand.y1.toInt().coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                val bw = extraFocusBand.x2.toInt().coerceIn(bx, bitmap.width) - bx
                val bh = extraFocusBand.y2.toInt().coerceIn(by, bitmap.height) - by
                if (bw > 32 && bh > 32) {
                    try {
                        val bandTile = Bitmap.createBitmap(bitmap, bx, by, bw, bh)
                        allDetections.addAll(runInference(bandTile, bx.toFloat(), by.toFloat()))
                        bandTile.recycle()
                    } catch (e: Exception) {
                        Log.w(TAG, "Focus band tile skipped at y=$by", e)
                    }
                }
            }

            consolidateAndSkinFilter(bitmap, allDetections)
        }
    }

    suspend fun detectInRegions(
        bitmap: Bitmap,
        regions: List<BoundingBox>,
        existingDetections: List<Detection> = emptyList(),
        minCoveredConfidence: Float = 0.48f
    ): List<Detection> = withContext(Dispatchers.Default) {
        mutex.withLock {
            if (isClosed || regions.isEmpty()) return@withContext existingDetections
            val extraDetections = mutableListOf<Detection>()
            for (region in regions) {
                val left = region.x1.toInt().coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                val top = region.y1.toInt().coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                val right = region.x2.toInt().coerceIn(left, bitmap.width)
                val bottom = region.y2.toInt().coerceIn(top, bitmap.height)
                val w = right - left
                val h = bottom - top
                if (w < 64 || h < 64) continue
                try {
                    val crop = Bitmap.createBitmap(bitmap, left, top, w, h)
                    val hits = runInference(crop, left.toFloat(), top.toFloat())
                    crop.recycle()
                    for (det in hits) {
                        if (det.label.isFace) {
                            val contradictingFaces = existingDetections.filter { ex ->
                                ex.label.isFace && ex.label != det.label && (
                                    ex.box.iou(det.box) > 0.20f ||
                                        (det.box.centerX in ex.box.x1..ex.box.x2 && det.box.centerY in ex.box.y1..ex.box.y2) ||
                                        (ex.box.centerX in det.box.x1..det.box.x2 && ex.box.centerY in det.box.y1..det.box.y2)
                                    )
                            }
                            val canOverrideWeakLowRes = det.confidence >= 0.75f &&
                                contradictingFaces.all { ex -> ex.confidence < 0.58f && det.confidence >= ex.confidence * 1.45f } &&
                                (det.label != NudeLabel.FACE_FEMALE || !bitmap.hasLikelyMaleFacialHair(det.box, 0.50f))
                            if (contradictingFaces.isEmpty() || canOverrideWeakLowRes) {
                                extraDetections.add(det)
                            }
                        } else if (det.label.isExposed || det.confidence >= minCoveredConfidence) {
                            extraDetections.add(det)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Person crop skipped at ($left,$top,${w}x$h)", e)
                }
            }
            if (extraDetections.isEmpty()) return@withContext existingDetections
            consolidateAndSkinFilter(bitmap, existingDetections + extraDetections)
        }
    }

    private fun consolidateAndSkinFilter(bitmap: Bitmap, rawDetections: List<Detection>): List<Detection> {
        val consolidated = nms(rawDetections)
        val allFaces = consolidated.filter { it.label.isFace }

        return consolidated.filter { det ->
            if (det.label.isFace) {
                true
            } else {
                val hasNearFace = allFaces.any { f ->
                    abs(f.box.centerX - det.box.centerX) < maxOf(f.box.width * 2.5f, det.box.width * 1.5f) &&
                        det.box.y1 >= f.box.y1 - 10f && det.box.y1 <= f.box.y2 + f.box.height * 6.0f
                }
                if (det.label.isExposed) {
                    bitmap.hasHumanSkin(
                        det.box,
                        minFraction = if (hasNearFace) 0.05f else 0.14f,
                        hasNearFace = hasNearFace
                    )
                } else {
                    // Also enforce skin check on COVERED boxes (via 15% padded context ring so dark swimwear with nearby thighs/belly passes while non-living objects fail)
                    val contextRing = BoundingBox(
                        (det.box.x1 - det.box.width * 0.15f).coerceAtLeast(0f),
                        (det.box.y1 - det.box.height * 0.15f).coerceAtLeast(0f),
                        det.box.x2 + det.box.width * 0.15f,
                        det.box.y2 + det.box.height * 0.15f
                    )
                    bitmap.hasHumanSkin(contextRing, minFraction = 0.05f, hasNearFace = hasNearFace)
                }
            }
        }
    }

    private fun runInference(
        tileBitmap: Bitmap,
        offsetX: Float,
        offsetY: Float
    ): List<Detection> {
        if (isClosed) return emptyList()
        val (floatBuffer, scaleX, scaleY) = tileBitmap.toTopLeftLetterboxFloatBuffer(MODEL_WIDTH, MODEL_HEIGHT)
        val shape = longArrayOf(1, NUM_CHANNELS.toLong(), MODEL_HEIGHT.toLong(), MODEL_WIDTH.toLong())
        val rawOutput: Array<FloatArray>? = synchronized(sessionLock) {
            if (isClosed) return@synchronized null
            var inputTensor: OnnxTensor? = null
            var results: OrtSession.Result? = null
            try {
                inputTensor = OnnxTensor.createTensor(ortEnvironment, floatBuffer, shape)
                results = ortSession.run(mapOf(INPUT_NAME to inputTensor))
                val outputTensor = results.get(OUTPUT_NAME)
                if (!outputTensor.isPresent) return@synchronized null
                @Suppress("UNCHECKED_CAST")
                (outputTensor.get().value as Array<Array<FloatArray>>)[0]
            } catch (e: Exception) {
                Log.e(TAG, "Inference pass failed", e)
                null
            } finally {
                try { results?.close() } catch (_: Exception) {}
                try { inputTensor?.close() } catch (_: Exception) {}
            }
        }
        return if (rawOutput != null) postProcess(rawOutput, scaleX, scaleY, offsetX, offsetY) else emptyList()
    }

    private fun postProcess(
        output: Array<FloatArray>,
        scaleX: Float,
        scaleY: Float,
        offsetX: Float = 0f,
        offsetY: Float = 0f
    ): List<Detection> {
        val candidates = mutableListOf<Detection>()

        for (i in 0 until NUM_PREDICTIONS) {
            val cx = output[0][i]
            val cy = output[1][i]
            val w = output[2][i]
            val h = output[3][i]

            var bestClassIdx = 0
            var bestClassScore = output[4][i]
            for (c in 1 until NUM_CLASSES) {
                val score = output[4 + c][i]
                if (score > bestClassScore) {
                    bestClassScore = score
                    bestClassIdx = c
                }
            }

            // Preserve close FACE_MALE ties as a separate candidate so Porda + chest cues resolve them in filterDetectionsPure
            val femaleFaceScore = output[4 + 1][i]
            val maleFaceScore = output[4 + 12][i]
            val emitCloseMaleTie = bestClassIdx == 1 && maleFaceScore >= femaleFaceScore * 0.62f && maleFaceScore >= 0.28f

            val label = NudeLabel.fromIndex(bestClassIdx) ?: continue
            val minThreshold = when (label) {
                NudeLabel.FACE_FEMALE -> 0.18f
                NudeLabel.FACE_MALE -> if (maleFaceScore >= femaleFaceScore * 1.5f) 0.15f else 0.18f
                NudeLabel.FEMALE_BREAST_EXPOSED,
                NudeLabel.FEMALE_GENITALIA_EXPOSED -> minOf(confidenceThreshold, 0.16f)
                NudeLabel.BUTTOCKS_EXPOSED,
                NudeLabel.ANUS_EXPOSED -> minOf(confidenceThreshold, 0.18f)
                NudeLabel.FEET_EXPOSED -> minOf(confidenceThreshold, 0.16f)
                NudeLabel.ARMPITS_EXPOSED -> minOf(confidenceThreshold, 0.20f)
                NudeLabel.BELLY_EXPOSED -> maxOf(confidenceThreshold, 0.26f)
                NudeLabel.MALE_BREAST_EXPOSED,
                NudeLabel.MALE_GENITALIA_EXPOSED -> minOf(confidenceThreshold, 0.18f)
                NudeLabel.FEMALE_GENITALIA_COVERED,
                NudeLabel.BUTTOCKS_COVERED -> minOf(confidenceThreshold, 0.24f)
                NudeLabel.FEMALE_BREAST_COVERED -> minOf(confidenceThreshold, 0.24f)
                else -> confidenceThreshold
            }
            if (bestClassScore < minThreshold) continue

            val (padW, padH) = getLabelPadding(label, w, h)
            val box = BoundingBox(
                x1 = ((cx - w / 2f - padW) * scaleX + offsetX).coerceAtLeast(0f),
                y1 = ((cy - h / 2f - padH) * scaleY + offsetY).coerceAtLeast(0f),
                x2 = ((cx + w / 2f + padW) * scaleX + offsetX).coerceAtLeast(0f),
                y2 = ((cy + h / 2f + padH) * scaleY + offsetY).coerceAtLeast(0f)
            )
            if (box.width > 4f && box.height > 4f) {
                candidates.add(Detection(label, bestClassScore, box))
                if (emitCloseMaleTie) {
                    candidates.add(Detection(NudeLabel.FACE_MALE, maleFaceScore, box))
                }
            }
        }
        return candidates
    }

    private fun nms(detections: List<Detection>): List<Detection> {
        if (detections.isEmpty()) return emptyList()
        val perClass = detections.groupBy { it.label }.values.flatMap { classDets ->
            val sorted = classDets.sortedByDescending { it.confidence }.toMutableList()
            val kept = mutableListOf<Detection>()
            while (sorted.isNotEmpty()) {
                val best = sorted.removeAt(0)
                kept.add(best)
                sorted.removeAll { other ->
                    if (best.box.iou(other.box) > iouThreshold) {
                        true
                    } else if (best.label.isFace) {
                        val bestArea = (best.box.width * best.box.height).coerceAtLeast(1f)
                        val otherArea = (other.box.width * other.box.height).coerceAtLeast(1f)
                        val ix = (minOf(best.box.x2, other.box.x2) - maxOf(best.box.x1, other.box.x1)).coerceAtLeast(0f)
                        val iy = (minOf(best.box.y2, other.box.y2) - maxOf(best.box.y1, other.box.y1)).coerceAtLeast(0f)
                        val minArea = minOf(bestArea, otherArea)
                        otherArea <= bestArea * 1.6f && (ix * iy) / minArea >= 0.65f
                    } else {
                        false
                    }
                }
            }
            kept
        }
        val faces = suppressOverlappingOppositeFaces(
            faces = suppressContainedSameGenderFaces(perClass.filter { it.label.isFace }),
            keepCloseTies = true
        )
        val nonFaces = perClass.filterNot { it.label.isFace }
        return faces + nonFaces
    }

    fun filterDetections(
        detections: List<Detection>,
        personDetections: List<PersonGenderBox> = emptyList(),
        genderFilter: GenderFilter = GenderFilter.BOTH,
        blurFaces: Boolean = false,
        bitmap: Bitmap? = null
    ): FilteredDetections = filterDetectionsPure(
        detections = detections,
        personDetections = personDetections,
        genderFilter = genderFilter,
        blurFaces = blurFaces,
        bitmap = bitmap
    )

    fun mergeAdjacentBoxes(boxes: List<BoundingBox>): List<BoundingBox> =
        NudeNetDetector.mergeAdjacentBoxes(boxes)

    private fun getLabelPadding(label: NudeLabel, w: Float, h: Float): Pair<Float, Float> {
        return when (label) {
            NudeLabel.FEMALE_BREAST_COVERED,
            NudeLabel.FEMALE_BREAST_EXPOSED -> Pair(w * 0.25f, h * 0.30f)
            NudeLabel.FEMALE_GENITALIA_COVERED,
            NudeLabel.FEMALE_GENITALIA_EXPOSED -> Pair(w * 0.20f, h * 0.22f)
            NudeLabel.BELLY_EXPOSED -> Pair(w * 0.35f, h * 0.35f)
            NudeLabel.BUTTOCKS_COVERED,
            NudeLabel.BUTTOCKS_EXPOSED -> Pair(w * 0.18f, h * 0.20f)
            NudeLabel.ARMPITS_EXPOSED -> Pair(w * 0.30f, h * 0.30f)
            NudeLabel.FEET_EXPOSED -> Pair(w * 0.20f, h * 0.25f)
            NudeLabel.MALE_BREAST_EXPOSED,
            NudeLabel.MALE_GENITALIA_EXPOSED -> Pair(w * 0.10f, h * 0.12f)
            NudeLabel.ANUS_COVERED,
            NudeLabel.ANUS_EXPOSED -> Pair(w * 0.10f, h * 0.10f)
            NudeLabel.FACE_FEMALE,
            NudeLabel.FACE_MALE -> Pair(0f, 0f)
            else -> Pair(w * 0.10f, h * 0.10f)
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        Thread({
            synchronized(sessionLock) {
                try {
                    ortSession.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing OrtSession", e)
                }
            }
        }, "NudeNetClose").apply { isDaemon = true }.start()
    }
}
