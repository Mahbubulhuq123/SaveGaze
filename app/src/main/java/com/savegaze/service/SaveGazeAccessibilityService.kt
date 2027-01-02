package com.savegaze.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.savegaze.MainActivity
import com.savegaze.R
import com.savegaze.data.BlurStyle
import com.savegaze.data.PreferencesManager
import com.savegaze.guard.BankingLockForegroundService
import com.savegaze.guard.ChallengeActivity
import com.savegaze.guard.ContentGuardLists
import com.savegaze.guard.ContentGuardRules
import com.savegaze.guard.DeviceAdminHelper
import com.savegaze.guard.SaveGazeVpnService
import com.savegaze.guard.SevereCheckState
import com.savegaze.guard.SevereNudityRepository
import com.savegaze.guard.SevereNudityRules
import com.savegaze.guard.SevereTitleEntry
import com.savegaze.guard.UnlockMethod
import com.savegaze.ml.AudioIntimateDetector
import com.savegaze.ml.AudioIntimateResult
import com.savegaze.ml.BoundingBox
import com.savegaze.ml.ClipIntimateScore
import com.savegaze.ml.Detection
import com.savegaze.ml.GenderFilter
import com.savegaze.ml.GenderPersonDetector
import com.savegaze.ml.IntimateCaptionRules
import com.savegaze.ml.IntimateSceneDetector
import com.savegaze.ml.IntimateSceneRules
import com.savegaze.ml.IntimateSignals
import com.savegaze.ml.MobileClipIntimateDetector
import com.savegaze.ml.NudeNetDetector
import com.savegaze.ml.PersonGender
import com.savegaze.ml.PersonGenderBox
import com.savegaze.ml.SceneSafetyScores
import com.savegaze.util.Constants
import com.savegaze.util.findStrongBlueCastBand
import com.savegaze.util.isLikelySyntheticOrAnimation
import com.savegaze.util.withWhiteBalancedBand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure temporal tracking & screen-change stability rules for blur overlays across
 * static feed cards, animated social UIs, and playing videos.
 */
object BlurTrackerRules {

    data class TrackedBox(
        var box: BoundingBox,
        var lastSeenMs: Long = 0L,
        var associatedFace: BoundingBox? = null,
        var lastAnchorMs: Long = lastSeenMs
    )

    data class ConfirmedMaleRegion(
        var box: BoundingBox,
        var lastSeenMs: Long
    )

    private const val CONFIRMED_MALE_TTL_MS = 10_000L

    data class ScreenChangeResult(
        val isStatic: Boolean,
        val isSceneCut: Boolean,
        val topHalfCut: Boolean = false,
        val bottomHalfCut: Boolean = false
    )

    fun analyzeScreenChange(sig1: IntArray?, sig2: IntArray?): ScreenChangeResult {
        if (sig1 == null || sig2 == null || sig1.size != sig2.size) {
            return ScreenChangeResult(isStatic = false, isSceneCut = false)
        }
        var totalValid = 0
        var totalMatches = 0
        var activeValid = 0
        var activeMatches = 0
        var topValid = 0
        var topMatches = 0
        var botValid = 0
        var botMatches = 0
        val halfIdx = sig1.size / 2
        for (i in sig1.indices) {
            val c1 = sig1[i]
            val c2 = sig2[i]
            if (c1 == -1 || c2 == -1) continue
            val r1 = (c1 shr 16) and 0xFF
            val g1 = (c1 shr 8) and 0xFF
            val b1 = c1 and 0xFF
            val r2 = (c2 shr 16) and 0xFF
            val g2 = (c2 shr 8) and 0xFF
            val b2 = c2 and 0xFF
            val matched = abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2) < 18
            totalValid++
            if (matched) totalMatches++
            // Exclude dark letterbox / gallery chrome pixels that are near-black in both frames
            if (maxOf(r1, g1, b1) > 26 || maxOf(r2, g2, b2) > 26) {
                activeValid++
                if (matched) activeMatches++
                if (i < halfIdx) {
                    topValid++
                    if (matched) topMatches++
                } else {
                    botValid++
                    if (matched) botMatches++
                }
            }
        }
        if (totalValid < 8) return ScreenChangeResult(isStatic = true, isSceneCut = false)
        val rate = if (activeValid >= 12) {
            activeMatches.toFloat() / activeValid.toFloat()
        } else {
            totalMatches.toFloat() / totalValid.toFloat()
        }
        val topHalfCut = topValid >= 6 && (topMatches.toFloat() / topValid.toFloat()) < 0.28f
        val botHalfCut = botValid >= 6 && (botMatches.toFloat() / botValid.toFloat()) < 0.28f
        return ScreenChangeResult(
            isStatic = rate >= 0.92f,
            isSceneCut = rate < 0.28f,
            topHalfCut = topHalfCut,
            bottomHalfCut = botHalfCut
        )
    }

    fun updateConfirmedMaleRegions(
        regions: MutableList<ConfirmedMaleRegion>,
        personBoxes: List<PersonGenderBox>,
        faces: List<Detection>,
        screenW: Float,
        screenH: Float,
        now: Long,
        isSceneCut: Boolean,
        topHalfCut: Boolean = false,
        bottomHalfCut: Boolean = false
    ) {
        if (isSceneCut) {
            regions.clear()
        } else {
            if (topHalfCut) regions.removeAll { it.box.centerY < screenH * 0.50f }
            if (bottomHalfCut) regions.removeAll { it.box.centerY >= screenH * 0.50f }
        }
        regions.removeAll { now - it.lastSeenMs > CONFIRMED_MALE_TTL_MS }

        val freshBoxes = mutableListOf<BoundingBox>()
        for (pb in personBoxes) {
            if (!pb.fromCroppedTile && pb.gender == PersonGender.MALE && pb.confidence >= 0.70f && pb.oppositeConfidence < 0.08f) {
                freshBoxes.add(pb.box)
            }
        }
        for (f in faces) {
            if (f.label == com.savegaze.ml.NudeLabel.FACE_MALE && f.confidence >= 0.55f) {
                val fw = f.box.width
                val fh = f.box.height
                val rawBottom = (f.box.y2 + fh * 2.2f).coerceIn(0f, screenH)
                val clampedBottom = if (f.box.centerY < screenH * 0.50f) minOf(rawBottom, screenH * 0.50f) else rawBottom
                freshBoxes.add(
                    BoundingBox(
                        (f.box.centerX - fw * 1.35f).coerceIn(0f, screenW),
                        (f.box.y1 - fh * 0.35f).coerceIn(0f, screenH),
                        (f.box.centerX + fw * 1.35f).coerceIn(0f, screenW),
                        clampedBottom
                    )
                )
            }
        }
        for (b in freshBoxes) {
            val idx = regions.indexOfFirst { r ->
                r.box.iou(b) >= 0.30f ||
                    (abs(r.box.centerX - b.centerX) <= maxOf(r.box.width, b.width) * 0.45f &&
                        abs(r.box.centerY - b.centerY) <= maxOf(r.box.height, b.height) * 0.45f)
            }
            if (idx >= 0) {
                regions[idx].box = b
                regions[idx].lastSeenMs = now
            } else {
                regions.add(ConfirmedMaleRegion(b, now))
            }
        }
    }

    fun filterCandidatesAgainstConfirmedMales(
        candidates: List<BoundingBox>,
        explicitFemaleParts: List<Detection>,
        confirmedMales: List<ConfirmedMaleRegion>,
        genderFilter: GenderFilter,
        now: Long
    ): List<BoundingBox> {
        if (genderFilter != GenderFilter.FEMALE_ONLY || candidates.isEmpty() || confirmedMales.isEmpty()) {
            return candidates
        }
        val activeMales = confirmedMales.filter { now - it.lastSeenMs <= CONFIRMED_MALE_TTL_MS }
        if (activeMales.isEmpty()) return candidates
        return candidates.filterNot { cand ->
            val hasExplicitFemaleInside = explicitFemaleParts.any { det ->
                (det.label == com.savegaze.ml.NudeLabel.FEMALE_BREAST_EXPOSED ||
                    det.label == com.savegaze.ml.NudeLabel.FEMALE_GENITALIA_EXPOSED) &&
                    det.box.centerX in cand.x1..cand.x2 &&
                    det.box.centerY in cand.y1..cand.y2
            }
            if (hasExplicitFemaleInside) return@filterNot false
            activeMales.any { m ->
                val iou = cand.iou(m.box)
                val centerIn = cand.centerX in m.box.x1..m.box.x2 && cand.centerY in m.box.y1..m.box.y2
                val comparable = cand.width >= m.box.width * 0.40f && cand.height >= m.box.height * 0.35f &&
                    cand.width <= m.box.width * 1.65f && cand.height <= m.box.height * 1.65f
                iou >= 0.45f || (centerIn && comparable)
            }
        }
    }

    fun updateTrackedBoxes(
        trackedBoxes: MutableList<TrackedBox>,
        candidateBoxes: List<BoundingBox>,
        matchingFaces: List<Detection>,
        oppositeFaces: List<Detection>,
        screenW: Float,
        screenH: Float,
        now: Long,
        isStaticScreen: Boolean,
        isSceneCut: Boolean,
        didScroll: Boolean,
        isCleanWindowCapture: Boolean = false,
        matchingPersons: List<BoundingBox> = emptyList(),
        topHalfCut: Boolean = false,
        bottomHalfCut: Boolean = false
    ): List<BoundingBox> {
        if (!isSceneCut) {
            if (topHalfCut) trackedBoxes.removeAll { it.box.centerY < screenH * 0.50f }
            if (bottomHalfCut) trackedBoxes.removeAll { it.box.centerY >= screenH * 0.50f }
        }
        val confidentOpposite = oppositeFaces.filter { it.confidence >= 0.45f }
        if (confidentOpposite.isNotEmpty()) {
            trackedBoxes.removeAll { tracked ->
                confidentOpposite.any { opp ->
                    val touchesFace = tracked.box.iou(opp.box) > 0.08f ||
                        (opp.box.centerX in tracked.box.x1..tracked.box.x2 && opp.box.centerY in tracked.box.y1..tracked.box.y2)
                    val bodyTop = opp.box.y1
                    val bodyBottom = opp.box.y2 + opp.box.height * 5.0f
                    val colLeft = opp.box.centerX - opp.box.width * 1.0f
                    val colRight = opp.box.centerX + opp.box.width * 1.0f
                    val crossSplitPanel = opp.box.y2 < screenH * 0.45f && tracked.box.y1 > screenH * 0.50f
                    val underOpp = !crossSplitPanel && tracked.box.centerY in bodyTop..bodyBottom && tracked.box.centerX in colLeft..colRight
                    val hasCloserSame = matchingFaces.any { mf ->
                        hypot(mf.box.centerX - tracked.box.centerX, (mf.box.y2 - tracked.box.y1).coerceAtLeast(0f)) <
                            hypot(opp.box.centerX - tracked.box.centerX, (opp.box.y2 - tracked.box.y1).coerceAtLeast(0f))
                    }
                    touchesFace || (!hasCloserSame && underOpp)
                }
            }
        }

        if ((isSceneCut || isCleanWindowCapture) && didScroll && candidateBoxes.isEmpty()) {
            trackedBoxes.clear()
            return emptyList()
        }
        if (isSceneCut && candidateBoxes.isEmpty()) {
            trackedBoxes.clear()
            return emptyList()
        }

        if (candidateBoxes.isEmpty() && matchingFaces.isEmpty() && matchingPersons.isEmpty()) {
            if (!isCleanWindowCapture && isStaticScreen && !didScroll && !isSceneCut && trackedBoxes.isNotEmpty()) {
                trackedBoxes.forEach {
                    it.lastSeenMs = now
                    it.lastAnchorMs = now
                }
                return trackedBoxes.map { it.box }
            }
            val holdMs = if (isCleanWindowCapture) {
                when {
                    didScroll || isSceneCut -> 0L
                    isStaticScreen -> 350L
                    else -> 1_450L
                }
            } else {
                when {
                    didScroll -> 120L
                    isSceneCut -> 450L
                    isStaticScreen -> 2400L
                    else -> 1200L
                }
            }
            trackedBoxes.removeAll { now - it.lastSeenMs > holdMs }
            return trackedBoxes.map { it.box }
        }

        val matched = mutableSetOf<Int>()
        for (cand in candidateBoxes) {
            var bestIdx = -1
            var bestScore = 0f
            var bestDist = Float.MAX_VALUE
            val reachXFactor = if (isStaticScreen) 0.55f else 0.85f
            val reachYFactor = if (isStaticScreen) 0.55f else 0.70f
            for (i in trackedBoxes.indices) {
                if (i in matched) continue
                val t = trackedBoxes[i]
                val iou = cand.iou(t.box)
                if (iou > 0.10f && iou > bestScore) {
                    bestScore = iou
                    bestIdx = i
                } else if (bestScore == 0f) {
                    val dx = abs(cand.centerX - t.box.centerX)
                    val dy = abs(cand.centerY - t.box.centerY)
                    if (dx < maxOf(cand.width, t.box.width) * reachXFactor &&
                        dy < maxOf(cand.height, t.box.height) * reachYFactor
                    ) {
                        val dist = hypot(dx, dy)
                        if (dist < bestDist) {
                            bestDist = dist
                            bestIdx = i
                        }
                    }
                }
            }

            val nearFace = matchingFaces.firstOrNull { f ->
                abs(f.box.centerX - cand.centerX) < maxOf(cand.width, f.box.width * 1.8f) && f.box.y2 <= cand.y2 + 40f
            }?.box

            if (bestIdx >= 0) {
                matched.add(bestIdx)
                val t = trackedBoxes[bestIdx]
                t.lastSeenMs = now
                t.lastAnchorMs = now
                if (nearFace != null) t.associatedFace = nearFace
                val clampedCand = BoundingBox(
                    cand.x1.coerceIn(0f, screenW),
                    cand.y1.coerceIn(0f, screenH),
                    cand.x2.coerceIn(0f, screenW),
                    cand.y2.coerceIn(0f, screenH)
                )
                val deadband = if (isStaticScreen) 12f else 8f
                val withinDeadband =
                    abs(clampedCand.x1 - t.box.x1) <= deadband &&
                    abs(clampedCand.y1 - t.box.y1) <= deadband &&
                    abs(clampedCand.x2 - t.box.x2) <= deadband &&
                    abs(clampedCand.y2 - t.box.y2) <= deadband
                // When display capture includes our own opaque overlay (API < 34 or fallback), never shrink an
                // overlapping box during non-scroll / non-cut playback; clean window capture sees real bounds directly.
                val overlapsTracked = bestScore > 0.05f || clampedCand.iou(t.box) > 0.05f
                val isOccludedShrink = !isCleanWindowCapture && !didScroll && !isSceneCut && overlapsTracked &&
                    (clampedCand.width < t.box.width * 0.85f || clampedCand.height < t.box.height * 0.85f)
                if (!withinDeadband && !isOccludedShrink) {
                    val posAlpha = when {
                        isStaticScreen -> 0.50f
                        isSceneCut || bestScore < 0.35f -> 1.0f
                        else -> 0.85f
                    }
                    val growing = clampedCand.width > t.box.width * 1.05f || clampedCand.height > t.box.height * 1.05f
                    val sizeAlpha = when {
                        isStaticScreen -> 0.45f
                        isSceneCut || bestScore < 0.35f || growing -> 0.82f
                        else -> 0.38f
                    }
                    val cx = t.box.centerX * (1f - posAlpha) + clampedCand.centerX * posAlpha
                    val cy = t.box.centerY * (1f - posAlpha) + clampedCand.centerY * posAlpha
                    val w = t.box.width * (1f - sizeAlpha) + clampedCand.width * sizeAlpha
                    val h = t.box.height * (1f - sizeAlpha) + clampedCand.height * sizeAlpha
                    t.box = BoundingBox(
                        (cx - w / 2f).coerceIn(0f, screenW),
                        (cy - h / 2f).coerceIn(0f, screenH),
                        (cx + w / 2f).coerceIn(0f, screenW),
                        (cy + h / 2f).coerceIn(0f, screenH)
                    )
                }
            } else {
                trackedBoxes.add(
                    TrackedBox(
                        BoundingBox(
                            cand.x1.coerceIn(0f, screenW),
                            cand.y1.coerceIn(0f, screenH),
                            cand.x2.coerceIn(0f, screenW),
                            cand.y2.coerceIn(0f, screenH)
                        ),
                        now,
                        nearFace,
                        now
                    )
                )
                matched.add(trackedBoxes.lastIndex)
            }
        }

        for (i in trackedBoxes.indices) {
            if (i in matched) continue
            val t = trackedBoxes[i]
            if (!didScroll && !isSceneCut) {
                if (!isCleanWindowCapture) {
                    if (isStaticScreen || refreshOccludedFaceAnchor(t, matchingFaces, screenW, screenH, now, updateLastSeen = true)) {
                        t.lastSeenMs = now
                        t.lastAnchorMs = now
                    }
                } else if (!isStaticScreen && now - t.lastSeenMs <= 2_400L) {
                    if (!refreshPersonAnchor(t, matchingPersons, screenW, screenH, now)) {
                        refreshOccludedFaceAnchor(t, matchingFaces, screenW, screenH, now, updateLastSeen = false)
                    }
                }
            }
        }

        if (isCleanWindowCapture) {
            when {
                didScroll || isSceneCut -> {
                    val kept = trackedBoxes.filterIndexed { idx, _ -> idx in matched }
                    trackedBoxes.clear()
                    trackedBoxes.addAll(kept)
                }
                isStaticScreen -> trackedBoxes.removeAll { now - it.lastSeenMs > 350L }
                else -> trackedBoxes.removeAll { t ->
                    val sinceSeen = now - t.lastSeenMs
                    val sinceAnchor = now - t.lastAnchorMs
                    !(sinceSeen <= 1_450L || (sinceAnchor <= 700L && sinceSeen <= 2_400L))
                }
            }
        } else if (isSceneCut) {
            val kept = trackedBoxes.filterIndexed { idx, _ -> idx in matched }
            trackedBoxes.clear()
            trackedBoxes.addAll(kept)
        } else {
            val holdTimeMs = when {
                didScroll -> 120L
                isStaticScreen -> 2400L
                else -> 1200L
            }
            trackedBoxes.removeAll { now - it.lastSeenMs > holdTimeMs }
        }
        return trackedBoxes.map { it.box }
    }

    private fun refreshPersonAnchor(
        t: TrackedBox,
        matchingPersons: List<BoundingBox>,
        screenW: Float,
        screenH: Float,
        now: Long
    ): Boolean {
        if (matchingPersons.isEmpty()) return false
        val best = matchingPersons
            .filter { p ->
                val iou = p.iou(t.box)
                val dx = abs(p.centerX - t.box.centerX)
                val dy = abs(p.centerY - t.box.centerY)
                iou > 0.18f || (dx <= maxOf(p.width, t.box.width) * 0.65f && dy <= maxOf(p.height, t.box.height) * 0.65f)
            }
            .minByOrNull { p -> hypot(p.centerX - t.box.centerX, p.centerY - t.box.centerY) }
            ?: return false
        val posAlpha = 0.85f
        val cx = t.box.centerX * (1f - posAlpha) + best.centerX * posAlpha
        val cy = t.box.centerY * (1f - posAlpha) + best.centerY * posAlpha
        val w = t.box.width
        val h = t.box.height
        val newLeft = (cx - w / 2f).coerceIn(0f, (screenW - w).coerceAtLeast(0f))
        val newTop = (cy - h / 2f).coerceIn(0f, (screenH - h).coerceAtLeast(0f))
        t.box = BoundingBox(
            newLeft,
            newTop,
            (newLeft + w).coerceAtMost(screenW),
            (newTop + h).coerceAtMost(screenH)
        )
        t.lastAnchorMs = now
        return true
    }

    private fun refreshOccludedFaceAnchor(
        t: TrackedBox,
        matchingFaces: List<Detection>,
        screenW: Float,
        screenH: Float,
        now: Long,
        updateLastSeen: Boolean = true
    ): Boolean {
        val af = t.associatedFace ?: return false
        val bestFace = matchingFaces
            .filter { f ->
                abs(f.box.centerX - af.centerX) <= maxOf(af.width, f.box.width) * 1.25f &&
                    abs(f.box.centerY - af.centerY) <= maxOf(af.height, f.box.height) * 1.25f
            }
            .minByOrNull { f -> hypot(f.box.centerX - af.centerX, f.box.centerY - af.centerY) }
            ?: return false
        val dx = bestFace.box.centerX - af.centerX
        val dy = bestFace.box.centerY - af.centerY
        val w = t.box.width
        val h = t.box.height
        val newLeft = (t.box.x1 + dx).coerceIn(0f, (screenW - w).coerceAtLeast(0f))
        val newTop = (t.box.y1 + dy).coerceIn(0f, (screenH - h).coerceAtLeast(0f))
        t.box = BoundingBox(
            newLeft,
            newTop,
            (newLeft + w).coerceAtMost(screenW),
            (newTop + h).coerceAtMost(screenH)
        )
        t.associatedFace = bestFace.box
        t.lastAnchorMs = now
        if (updateLastSeen) t.lastSeenMs = now
        return true
    }

    fun isMeaningfulContentScroll(
        className: String,
        scrollDeltaX: Int,
        scrollDeltaY: Int,
        fromIndex: Int,
        toIndex: Int,
        sourceWidthPx: Int,
        sourceHeightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Boolean {
        val cls = className.lowercase()
        if (cls.contains("seekbar") || cls.contains("progressbar") || cls.contains("textview")) return false
        if (scrollDeltaX == 0 && scrollDeltaY == 0 && fromIndex < 0 && toIndex < 0) return false
        // Ignore small inline tickers, music marquees, and chip rows (< 22% of screen height)
        if (sourceHeightPx > 0 && screenHeightPx > 0 && sourceHeightPx < (screenHeightPx * 0.22f).toInt()) return false
        // Ignore pure horizontal scrolls on HorizontalScrollView (audio pills / tag bars; galleries use ViewPager/RecyclerView)
        if (cls.contains("horizontalscrollview") && scrollDeltaY == 0 && fromIndex < 0 && toIndex < 0) return false
        // Ignore tiny marquee micro-ticks on non-ViewPager views when no list indices changed
        if (!cls.contains("viewpager") && fromIndex < 0 && toIndex < 0 && abs(scrollDeltaX) <= 20 && abs(scrollDeltaY) <= 20) {
            return false
        }
        return true
    }

    fun isHorizontalGallerySwipe(
        className: String,
        scrollDeltaX: Int,
        scrollDeltaY: Int,
        sourceHeightPx: Int,
        screenHeightPx: Int
    ): Boolean {
        val cls = className.lowercase()
        if (cls.contains("horizontalscrollview") || cls.contains("textview")) return false
        if (sourceHeightPx > 0 && screenHeightPx > 0 && sourceHeightPx < (screenHeightPx * 0.22f).toInt()) return false
        return cls.contains("viewpager") || (abs(scrollDeltaX) > 30 && abs(scrollDeltaX) >= abs(scrollDeltaY))
    }

    fun shouldPreserveReelIntimateHit(
        isFullScreenReel: Boolean,
        currentHits: Int,
        msSinceLastHit: Long,
        hasFreshClip: Boolean,
        freshClipProb: Float,
        freshClipMargin: Float,
        waitingForNewClip: Boolean,
        hasClearSoloFace: Boolean = false
    ): Boolean {
        if (!isFullScreenReel || currentHits <= 0) return false
        if (waitingForNewClip) return true
        if (hasClearSoloFace) return false
        return hasFreshClip && msSinceLastHit in 0L..4_500L && freshClipProb >= 0.64f && freshClipMargin >= 0.005f
    }
}

class SaveGazeAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "SaveGazeA11yService"
        private const val OVERLAY_ERROR = "Screen overlay could not be displayed."

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: SaveGazeAccessibilityService? = null

        private val _health = MutableStateFlow(ProtectionHealth())
        val healthFlow: StateFlow<ProtectionHealth> = _health.asStateFlow()

        private fun publishHealth(transform: (ProtectionHealth) -> ProtectionHealth) {
            _health.update(transform)
        }

        @Volatile
        private var mediaProjectionData: Intent? = null
        private var mediaProjectionResultCode: Int = 0

        @Volatile
        private var onMediaProjectionGranted: (() -> Unit)? = null

        fun setMediaProjectionResult(resultCode: Int, data: Intent) {
            mediaProjectionResultCode = resultCode
            mediaProjectionData = data
            onMediaProjectionGranted?.invoke()
        }

        fun hasMediaProjection(): Boolean = mediaProjectionData != null
        fun isServiceActive(): Boolean = isRunning

        fun clearLockoutUi() {
            instance?.overlayManager?.hideLockoutOverlay()
        }

        fun clearBlurForSystemPrompt() {
            instance?.overlayManager?.clearBlurRegionsNow()
        }

        fun stopScreenCastIfOptional() {
            mediaProjectionData = null
            mediaProjectionResultCode = 0
            instance?.serviceScope?.launch(Dispatchers.Main) {
                instance?.releaseMediaProjectionAudioOnly()
            }
        }

        fun onMovieCastPromptResolved(granted: Boolean, restorePackage: String = "") {
            val svc = instance ?: return
            svc.projectionPromptOpen = false
            if (granted) {
                svc.lastCastGrantedMs = System.currentTimeMillis()
                svc.stopCastDebounceJob?.cancel()
                if (restorePackage.isNotBlank() && !svc.isIdleOrSystemPackage(restorePackage)) {
                    svc.lastForegroundPackage = restorePackage
                }
            } else {
                svc.lastCastExitMs = System.currentTimeMillis()
            }
        }

        private const val BANKING_PAUSE_PREFS = BankingLockForegroundService.PREFS_NAME
        private const val KEY_RESUME_VPN_ON_RECONNECT = "resume_vpn_on_reconnect"

        fun pauseForBanking(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (!BankingLockForegroundService.hasRequiredPermissions(appCtx)) return false
            val svc = instance ?: return false
            val shouldRestoreVpn = SaveGazeVpnService.isRunningFlow.value || SaveGazeVpnService.isPausedForFinance()
            appCtx.getSharedPreferences(BANKING_PAUSE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RESUME_VPN_ON_RECONNECT, shouldRestoreVpn)
                .apply()
            SaveGazeVpnService.stop(appCtx)
            appCtx.getSystemService(NotificationManager::class.java)?.cancel(Constants.NOTIFICATION_ID)
            BankingLockForegroundService.start(appCtx)
            svc.overlayManager?.clearBlurRegionsNow()
            svc.disableSelf()
            return true
        }

        fun canAutoResumeAccessibility(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context.applicationContext,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED

        fun resumeFromBankingPause(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (!canAutoResumeAccessibility(appCtx)) return false
            val component = ComponentName(appCtx, SaveGazeAccessibilityService::class.java).flattenToString()
            val enabled = runCatching {
                val cr = appCtx.contentResolver
                val existing = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val updated = ContentGuardRules.addAccessibilityService(existing, component)
                val wroteList = Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                val wroteFlag = Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                wroteList && wroteFlag
            }.getOrDefault(false)
            if (enabled) {
                BankingLockForegroundService.stop(appCtx)
                restoreVpnIfPausedForBanking(appCtx)
            }
            return enabled
        }

        private fun restoreVpnIfPausedForBanking(appCtx: Context) {
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)
                    ?.cancel(Constants.BANKING_PAUSE_NOTIFICATION_ID)
                val prefs = appCtx.getSharedPreferences(BANKING_PAUSE_PREFS, Context.MODE_PRIVATE)
                if (prefs.getBoolean(KEY_RESUME_VPN_ON_RECONNECT, false)) {
                    prefs.edit().remove(KEY_RESUME_VPN_ON_RECONNECT).apply()
                    if (VpnService.prepare(appCtx) == null) {
                        SaveGazeVpnService.start(appCtx)
                    }
                }
            }
        }

        fun endBankingPauseWithoutResuming(context: Context) {
            val appCtx = context.applicationContext
            BankingLockForegroundService.stop(appCtx)
            restoreVpnIfPausedForBanking(appCtx)
        }

        fun refreshAudioCapture() {
            instance?.serviceScope?.launch(Dispatchers.Main) {
                if (instance?.mediaProjection == null && mediaProjectionData != null) {
                    instance?.setupMediaProjection()
                } else {
                    instance?.startAudioCaptureIfReady()
                }
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var detector: NudeNetDetector? = null
    private var genderPersonDetector: GenderPersonDetector? = null
    private var intimateSceneDetector: IntimateSceneDetector? = null
    private var audioIntimateDetector: AudioIntimateDetector? = null
    private var mobileClipDetector: MobileClipIntimateDetector? = null
    private var overlayManager: OverlayManager? = null
    private var preferencesManager: PreferencesManager? = null

    private var scanJob: Job? = null
    private val scanning = AtomicBoolean(false)
    private val intimateActionInProgress = AtomicBoolean(false)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2340
    private var screenDensity: Int = 480
    private var lastFrameTime = 0L
    private var lastNativeShotMs = 0L
    private val windowShotFallbackUntilByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val windowShotFailStreakByPkg = mutableMapOf<String, Int>()
    @Volatile private var lastWindowClassName = ""
    private var currentSensitivity: Float = 0.25f
    private var activeBlurBoxes: List<BoundingBox> = emptyList()
    private var lastScreenSignature: IntArray? = null
    private var lastGenderFilter: GenderFilter? = null
    private var lastForegroundPackage: String? = null
    private var userJustScrolled = false
    private var lastScrollTimestamp = 0L
    private var lastContentTriggerMs = 0L
    private var lastGuardCheckMs = 0L
    private var lastGuardBlockMs = 0L
    private var lastScreenIsStatic = false
    private var notificationShown = false

    // Cached ContentGuard state for ultra-fast synchronous event checks (default OFF for new users)
    @Volatile private var cgWebsiteEnabled = false
    @Volatile private var cgKeywordEnabled = false
    @Volatile private var cgAppEnabled = false
    @Volatile private var cgTamperEnabled = false
    @Volatile private var cgBlockAdbWhenProtected = false
    @Volatile private var cgActiveDomains: Set<String> = ContentGuardLists.DEFAULT_ADULT_DOMAINS
    @Volatile private var cgCustomKeywords: Set<String> = emptySet()
    @Volatile private var cgBlockedApps: Set<String> = emptySet()
    @Volatile private var cgLockoutUntilMs = 0L
    @Volatile private var cgTamperUnlockUntilMs = 0L
    @Volatile private var cgHasMasterPassword = false
    @Volatile private var cgUnlockMethod = UnlockMethod.PASSWORD_AND_SENTENCE

    // Intimate Video & Audio Guard state (default OFF for new users)
    @Volatile private var isProtectionEnabled = false
    @Volatile private var intimateGuardEnabled = false
    @Volatile private var intimateAudioEnabled = false
    @Volatile private var autoMovieAudioCastEnabled = false
    @Volatile private var projectionPromptOpen = false
    @Volatile private var lastCastExitMs = 0L
    @Volatile private var lastCastGrantedMs = 0L
    private var stopCastDebounceJob: Job? = null
    private var financeVpnResumeJob: Job? = null
    private var financeRelaunchJob: Job? = null
    @Volatile private var preemptiveFinanceLaunchUntilMs = 0L
    @Volatile private var lastFinanceVpnPausedAtMs = 0L
    private val lastFinanceRelaunchMsByPkg = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var intimateActionMode = IntimateActionMode.SMART_CONTEXT
    @Volatile private var drmAppPolicy = DrmAppPolicy.WARN_ONLY
    @Volatile private var lastTreeHints: Set<String> = emptySet()
    @Volatile private var lastHasSeekBarOrPlayer = false
    @Volatile private var lastSceneSafety: SceneSafetyScores? = null
    @Volatile private var lastSceneSafetyMs = 0L
    @Volatile private var inSocialMediaDetail: Boolean = false
    @Volatile private var socialBrowseStreak: Int = 0
    private var lastIntimateHitMs: Long = 0L
    @Volatile private var lastClipScore: ClipIntimateScore? = null
    @Volatile private var lastClipScoredMs = 0L
    private var lastEvaluatedClipMs = 0L
    private var lastClipLaunchMs = 0L
    @Volatile private var staticClipEvaluated = false
    private val clipInferenceInFlight = AtomicBoolean(false)
    private val clipGeneration = AtomicInteger(0)
    private val scanGeneration = AtomicInteger(0)
    @Volatile private var lastAudioResult = AudioIntimateResult(0f, "", 0f, false)
    @Volatile private var lastAudioScoredMs = 0L
    private var lastFullInferenceMs = 0L
    private var changedFrameCounter = 0
    private var fastPassDone = false
    private var settledTilePassDone = false
    @Volatile private var staticCleanConfirmed = false
    private var consecutiveIntimateHits = 0
    private var consecutiveAudioHits = 0
    private var consecutiveSkipsOnSameVideo = 0
    private var cleanFramesSinceSkip = 0
    private var lastIntimateActionMs = 0L
    private val communitySkipRepository = CommunitySkipRepository()
    @Volatile private var communitySkipEnabled = false
    @Volatile private var severeNudityBlockerEnabled = false
    @Volatile private var blockedSevereTitles: List<SevereTitleEntry> = emptyList()
    private var lastSevereBlockMs = 0L
    private var lastSevereBlockTitle = ""
    private var lastSevereBlockPkg = ""
    private val severeNudityRepository = SevereNudityRepository { discovered ->
        serviceScope.launch {
            preferencesManager?.addBlockedSevereTitle(discovered)
        }
    }
    private var lastCommunityJumpMs = 0L
    private var lastSkippedSegmentKey = ""
    private var lastPublishedSkipInfo: String? = null
    @Volatile private var hasTimestampMatchActive = false
    private val drmWarnedPackages = mutableSetOf<String>()
    private var powerManager: PowerManager? = null
    private var keyguardManager: KeyguardManager? = null
    private var cachedAudioManager: AudioManager? = null

    private val trackedBoxes = mutableListOf<BlurTrackerRules.TrackedBox>()
    private val confirmedMaleRegions = mutableListOf<BlurTrackerRules.ConfirmedMaleRegion>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        keyguardManager = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        cachedAudioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        publishHealth { ProtectionHealth(serviceRunning = true) }

        BankingLockForegroundService.stop(applicationContext)
        restoreVpnIfPausedForBanking(applicationContext)

        preferencesManager = PreferencesManager(this)
        overlayManager = OverlayManager(this).also { manager ->
            manager.setOnVisibilityChangedListener { visible ->
                publishHealth { health ->
                    health.copy(
                        overlayActive = visible,
                        lastError = if (visible && health.lastError == OVERLAY_ERROR) null
                        else if (visible) health.lastError
                        else OVERLAY_ERROR
                    )
                }
            }
            manager.showOverlay()
        }

        observePreferences()

        onMediaProjectionGranted = {
            serviceScope.launch(Dispatchers.Main) {
                setupMediaProjection()
            }
        }

        serviceScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    genderPersonDetector = runCatching {
                        GenderPersonDetector(this@SaveGazeAccessibilityService)
                    }.getOrNull()
                    intimateSceneDetector = runCatching {
                        IntimateSceneDetector(this@SaveGazeAccessibilityService)
                    }.getOrNull()
                    audioIntimateDetector = runCatching {
                        AudioIntimateDetector(this@SaveGazeAccessibilityService)
                    }.onFailure { Log.e(TAG, "AudioIntimateDetector failed to load", it) }.getOrNull()
                    mobileClipDetector = runCatching {
                        MobileClipIntimateDetector(this@SaveGazeAccessibilityService)
                    }.onFailure { Log.e(TAG, "MobileClipIntimateDetector failed to load", it) }.getOrNull()
                    detector = NudeNetDetector(this@SaveGazeAccessibilityService)
                }
                publishHealth { it.copy(detectorStatus = DetectorStatus.READY) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load detectors", e)
                publishHealth {
                    it.copy(
                        detectorStatus = DetectorStatus.FAILED,
                        lastError = "AI detector failed to load: ${e.message ?: "unknown error"}"
                    )
                }
                return@launch
            }

            createNotificationChannel()
            val protectionEnabled = preferencesManager?.getIsEnabled() ?: false
            showPersistentNotification(paused = !protectionEnabled)

            if (mediaProjectionData != null) {
                setupMediaProjection()
            }
            startScanningLoop()
        }
    }

    private fun observePreferences() {
        val pm = preferencesManager ?: return
        serviceScope.launch {
            pm.sensitivityFlow.collect { s ->
                currentSensitivity = s
                detector?.confidenceThreshold = s
                genderPersonDetector?.confidenceThreshold = (s + 0.02f).coerceIn(0.22f, 0.45f)
            }
        }
        serviceScope.launch {
            pm.blurStyleFlow.collect { style ->
                overlayManager?.setStyleAndOpacity(style, pm.getBlurOpacity())
            }
        }
        serviceScope.launch {
            pm.blurOpacityFlow.collect { opacity ->
                overlayManager?.setStyleAndOpacity(pm.getBlurStyle(), opacity)
            }
        }
        serviceScope.launch {
            pm.blurFacesFlow.collect { enabled ->
                overlayManager?.setBlurFaces(enabled)
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                overlayManager?.clearBlurRegions()
                if (pm.getIsEnabled() && detector != null) performScan()
            }
        }
        serviceScope.launch {
            pm.isEnabledFlow.collect { enabled ->
                isProtectionEnabled = enabled
                if (!enabled) {
                    trackedBoxes.clear()
                    activeBlurBoxes = emptyList()
                    lastScreenSignature = null
                    overlayManager?.clearBlurRegions()
                } else if (detector != null) {
                    performScan()
                }
                updateNotification(paused = !enabled)
            }
        }
        serviceScope.launch {
            pm.genderFilterFlow.collect { filter ->
                if (filter != lastGenderFilter) {
                    lastGenderFilter = filter
                    trackedBoxes.clear()
                    confirmedMaleRegions.clear()
                    activeBlurBoxes = emptyList()
                    overlayManager?.clearBlurRegions()
                    if (pm.getIsEnabled() && detector != null) performScan()
                }
            }
        }
        serviceScope.launch { pm.websiteBlockerEnabledFlow.collect { cgWebsiteEnabled = it } }
        serviceScope.launch { pm.keywordBlockerEnabledFlow.collect { cgKeywordEnabled = it } }
        serviceScope.launch { pm.appBlockerEnabledFlow.collect { cgAppEnabled = it } }
        serviceScope.launch {
            pm.tamperGuardEnabledFlow.collect { enabled ->
                cgTamperEnabled = enabled
                DeviceAdminHelper.syncDeviceOwnerPolicies(applicationContext, enabled, cgBlockAdbWhenProtected)
            }
        }
        serviceScope.launch {
            pm.blockAdbWhenProtectedFlow.collect { blockAdb ->
                cgBlockAdbWhenProtected = blockAdb
                DeviceAdminHelper.syncDeviceOwnerPolicies(applicationContext, cgTamperEnabled, blockAdb)
            }
        }
        serviceScope.launch { pm.customKeywordsFlow.collect { cgCustomKeywords = it } }
        serviceScope.launch { pm.blockedAppsFlow.collect { cgBlockedApps = it } }
        serviceScope.launch { pm.tamperUnlockUntilMsFlow.collect { cgTamperUnlockUntilMs = it } }
        serviceScope.launch { pm.masterPasswordHashFlow.collect { cgHasMasterPassword = !it.isNullOrBlank() } }
        serviceScope.launch { pm.unlockMethodFlow.collect { cgUnlockMethod = it } }
        serviceScope.launch {
            pm.customWebsitesFlow.collect { custom ->
                cgActiveDomains = ContentGuardRules.buildActiveDomains(custom, pm.getBlockSocialDistractions())
            }
        }
        serviceScope.launch {
            pm.blockSocialDistractionsFlow.collect { social ->
                cgActiveDomains = ContentGuardRules.buildActiveDomains(pm.getCustomWebsites(), social)
            }
        }
        serviceScope.launch {
            pm.lockoutUntilMsFlow.collect { until ->
                cgLockoutUntilMs = until
                syncLockoutOverlay()
            }
        }
        serviceScope.launch { pm.intimateGuardEnabledFlow.collect { intimateGuardEnabled = it } }
        serviceScope.launch {
            pm.intimateAudioEnabledFlow.collect { enabled ->
                intimateAudioEnabled = enabled
                if (!enabled && !autoMovieAudioCastEnabled) {
                    audioIntimateDetector?.stop()
                    releaseMediaProjectionAudioOnly()
                } else if (enabled) {
                    startAudioCaptureIfReady()
                }
            }
        }
        serviceScope.launch {
            pm.autoMovieAudioCastEnabledFlow.collect { enabled ->
                autoMovieAudioCastEnabled = enabled
                if (!enabled && !intimateAudioEnabled) {
                    stopCastDebounceJob?.cancel()
                    audioIntimateDetector?.stop()
                    releaseMediaProjectionAudioOnly()
                } else if (enabled) {
                    evaluateAutoMovieCast()
                }
            }
        }
        serviceScope.launch { pm.intimateActionModeFlow.collect { intimateActionMode = it } }
        serviceScope.launch { pm.drmAppPolicyFlow.collect { drmAppPolicy = it } }
        serviceScope.launch {
            pm.communitySkipEnabledFlow.collect { enabled ->
                communitySkipEnabled = enabled
                if (!enabled) publishSkipInfo(null, activeMatch = false)
            }
        }
        serviceScope.launch {
            pm.customSkipEntriesFlow.collect { entries ->
                communitySkipRepository.updateCustomEntries(entries)
            }
        }
        serviceScope.launch {
            pm.severeNudityBlockerEnabledFlow.collect { enabled ->
                severeNudityBlockerEnabled = enabled
            }
        }
        serviceScope.launch {
            pm.blockedSevereTitlesFlow.collect { entries ->
                blockedSevereTitles = entries
                severeNudityRepository.seedPersistedEntries(entries)
            }
        }
    }

    private fun syncLockoutOverlay() {
        val now = System.currentTimeMillis()
        if (cgLockoutUntilMs > now) {
            overlayManager?.showLockoutOverlay(
                lockoutUntilMs = cgLockoutUntilMs,
                hasMasterPassword = cgHasMasterPassword || cgUnlockMethod != UnlockMethod.PASSWORD_AND_SENTENCE,
                onUnlockClick = {
                    val intent = Intent(this, ChallengeActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(ChallengeActivity.EXTRA_MODE, ChallengeActivity.MODE_UNLOCK_LOCKOUT)
                        putExtra(ChallengeActivity.EXTRA_TITLE, "Unlock Auto-Lockout")
                    }
                    startActivity(intent)
                },
                onLockoutExpired = {
                    serviceScope.launch { preferencesManager?.clearLockout() }
                }
            )
        } else {
            overlayManager?.hideLockoutOverlay()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && pkg.isNotBlank()) {
            var clickedLabel = buildString {
                event.contentDescription?.let { append(it).append(' ') }
                event.text?.forEach { append(it).append(' ') }
            }.trim()
            if (clickedLabel.isEmpty()) {
                val src = try { event.source } catch (_: Exception) { null }
                if (src != null) {
                    try {
                        clickedLabel = (src.contentDescription ?: src.text)?.toString()?.trim().orEmpty()
                    } finally {
                        @Suppress("DEPRECATION")
                        try { src.recycle() } catch (_: Exception) {}
                    }
                }
            }
            if (ContentGuardRules.isLauncherFinanceIconClick(pkg, clickedLabel)) {
                preemptivelyPauseVpnForFinanceLaunch()
            }
            val clickedLower = clickedLabel.lowercase()
            val isSocialNavOrActionTap = clickedLower.isNotEmpty() && (
                isReelRailActionLabel(clickedLower) ||
                    clickedLower == "follow" ||
                    clickedLower == "following" ||
                    clickedLower == "close" ||
                    clickedLower == "back" ||
                    clickedLower == "navigate up"
                )
            if (!isSocialNavOrActionTap &&
                IntimateExitRules.isSocialFeedApp(pkg) &&
                IntimateExitRules.classifyContext(
                    pkg,
                    lastTreeHints,
                    lastHasSeekBarOrPlayer,
                    resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                ) == MediaAppContext.BROWSER_OR_GENERAL
            ) {
                scanGeneration.incrementAndGet()
                trackedBoxes.clear()
                confirmedMaleRegions.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                fastPassDone = false
                settledTilePassDone = false
                staticCleanConfirmed = false
                resetIntimateVideoState()
                overlayManager?.clearBlurRegionsNow()
            }
        }
        if (pkg.isNotBlank()) {
            syncFinanceVpnState(pkg, event.className?.toString(), event.eventType)
        }

        // Keep Auto-Lockout enforced across everything except our ChallengeActivity
        if (cgLockoutUntilMs > System.currentTimeMillis() && pkg != packageName) {
            syncLockoutOverlay()
        }

        if (ContentGuardRules.isTrustedFinanceApp(pkg) && !(cgAppEnabled && pkg in cgBlockedApps)) {
            if (pkg != lastForegroundPackage) {
                scanGeneration.incrementAndGet()
                lastForegroundPackage = pkg
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                consecutiveIntimateHits = 0
                resetIntimateVideoState()
                overlayManager?.clearBlurRegionsNow()
            }
            return
        }

        val now = System.currentTimeMillis()
        if (pkg == "com.android.systemui" || pkg == packageName || pkg.contains("permissioncontroller", ignoreCase = true)) {
            val clsName = event.className?.toString() ?: ""
            val isOverlayPromptOrRecentDismiss = projectionPromptOpen ||
                (now - lastCastGrantedMs < 3_500L) ||
                clsName.contains("ProjectionPromptActivity") ||
                clsName.contains("ChallengeActivity")
            val ownAppIsActive = pkg == packageName && !isOverlayPromptOrRecentDismiss && (
                (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && clsName.contains("MainActivity")) ||
                    activeWindowPackage() == packageName
                )
            if (ownAppIsActive) {
                scanGeneration.incrementAndGet()
                lastForegroundPackage = packageName
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                staticCleanConfirmed = false
                consecutiveIntimateHits = 0
                resetIntimateVideoState()
                overlayManager?.clearBlurRegionsNow()
                evaluateAutoMovieCast()
            }
            return
        }

        // 1. Instant App Blocker, DRM Streaming Guard & Settings Tamper Guard
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val prevWindowCls = lastWindowClassName
            if (pkg.isNotBlank() && pkg != lastForegroundPackage) {
                lastWindowClassName = ""
            }
            val winCls = event.className?.toString()?.lowercase() ?: ""
            val isTopLevelWindowClass = winCls.contains("activity") ||
                winCls.contains("dialog") ||
                winCls.contains("bottomsheet") ||
                winCls.contains("alert")
            if (winCls.isNotBlank() && !winCls.startsWith("android.widget.") && isTopLevelWindowClass) {
                lastWindowClassName = winCls
                if (pkg == lastForegroundPackage &&
                    prevWindowCls.isNotBlank() &&
                    winCls != prevWindowCls &&
                    !winCls.contains("popup") &&
                    !winCls.contains("toast") &&
                    !winCls.contains("tooltip") &&
                    !winCls.contains("menu")
                ) {
                    scanGeneration.incrementAndGet()
                    trackedBoxes.clear()
                    activeBlurBoxes = emptyList()
                    lastScreenSignature = null
                    fastPassDone = false
                    settledTilePassDone = false
                    staticCleanConfirmed = false
                    overlayManager?.clearBlurRegionsNow()
                }
            }
            if (cgAppEnabled && pkg in cgBlockedApps) {
                triggerGuardBlock("App Blocked", "Blocked access to $pkg", goHome = true)
                return
            }
            if (pkg in ContentGuardLists.DRM_PROTECTED_PACKAGES) {
                when (drmAppPolicy) {
                    DrmAppPolicy.AUTO_BLOCK -> {
                        triggerGuardBlock(
                            "DRM Streaming App Blocked",
                            "Blocked $pkg (screen/audio scan disabled by DRM)",
                            goHome = true
                        )
                        return
                    }
                    DrmAppPolicy.WARN_ONLY -> {
                        if (drmWarnedPackages.add(pkg)) {
                            overlayManager?.showBlockBanner(
                                "DRM Notice ($pkg)",
                                "Android blocks screen & audio scanning inside DRM apps. Intimate auto-skip won't run here."
                            )
                        }
                    }
                    DrmAppPolicy.OFF -> Unit
                }
            }
            checkContentGuardWindow(pkg, forceCheck = true)

            val isIme = pkg.contains("inputmethod", ignoreCase = true) ||
                pkg.contains("keyboard", ignoreCase = true) ||
                pkg.contains("gboard", ignoreCase = true)
            if (!isIme && pkg.isNotBlank() && pkg != lastForegroundPackage) {
                val switchedApp = lastForegroundPackage != null
                lastForegroundPackage = pkg
                if (switchedApp) {
                    scanGeneration.incrementAndGet()
                    windowShotFallbackUntilByPkg.remove(pkg)
                    inSocialMediaDetail = false
                    socialBrowseStreak = 0
                    trackedBoxes.clear()
                    confirmedMaleRegions.clear()
                    activeBlurBoxes = emptyList()
                    lastScreenSignature = null
                    fastPassDone = false
                    settledTilePassDone = false
                    staticCleanConfirmed = false
                    consecutiveIntimateHits = 0
                    consecutiveAudioHits = 0
                    consecutiveSkipsOnSameVideo = 0
                    cleanFramesSinceSkip = 0
                    resetIntimateVideoState()
                    overlayManager?.clearBlurRegionsNow()
                }
            }
            evaluateAutoMovieCast()
            serviceScope.launch {
                if (preferencesManager?.getIsEnabled() == true) performScan()
            }
            return
        }

        // 2. Content & URL inspection + Instant AI Vision scan on scroll / page changes
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if ((lastForegroundPackage.isNullOrBlank() || lastForegroundPackage == packageName) &&
                    pkg.isNotBlank() && !isIdleOrSystemPackage(pkg)
                ) {
                    lastForegroundPackage = pkg
                }
                val cls = event.className?.toString()?.lowercase() ?: ""
                val deltaX = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaX else 0
                val deltaY = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0
                var srcW = 0
                var srcH = 0
                val src = try { event.source } catch (_: Exception) { null }
                if (src != null) {
                    try {
                        val r = Rect()
                        src.getBoundsInScreen(r)
                        srcW = r.width()
                        srcH = r.height()
                    } finally {
                        @Suppress("DEPRECATION")
                        try { src.recycle() } catch (_: Exception) {}
                    }
                }
                val screenW = resources.displayMetrics.widthPixels
                val screenH = resources.displayMetrics.heightPixels
                val meaningfulScroll = BlurTrackerRules.isMeaningfulContentScroll(
                    className = cls,
                    scrollDeltaX = deltaX,
                    scrollDeltaY = deltaY,
                    fromIndex = event.fromIndex,
                    toIndex = event.toIndex,
                    sourceWidthPx = srcW,
                    sourceHeightPx = srcH,
                    screenWidthPx = screenW,
                    screenHeightPx = screenH
                )
                if (meaningfulScroll) {
                    val isHorizontalGallerySwipe = BlurTrackerRules.isHorizontalGallerySwipe(
                        className = cls,
                        scrollDeltaX = deltaX,
                        scrollDeltaY = deltaY,
                        sourceHeightPx = srcH,
                        screenHeightPx = screenH
                    )
                    if (isHorizontalGallerySwipe || abs(deltaY) > 40 || abs(deltaX) > 40) {
                        scanGeneration.incrementAndGet()
                    }
                    if (pkg.isNotBlank()) windowShotFallbackUntilByPkg.remove(pkg)
                    userJustScrolled = true
                    lastScrollTimestamp = now
                    fastPassDone = false
                    settledTilePassDone = false
                    staticCleanConfirmed = false
                    if (isHorizontalGallerySwipe) {
                        trackedBoxes.clear()
                        confirmedMaleRegions.clear()
                        activeBlurBoxes = emptyList()
                        lastScreenSignature = null
                        overlayManager?.clearBlurRegionsNow()
                    }
                    // Invalidate previous Reel/post CLIP & SwiftFormer scores immediately on manual scroll/swipe
                    resetIntimateVideoState()
                }
                if (now - lastGuardCheckMs >= 450L) {
                    checkContentGuardWindow(pkg, forceCheck = false)
                    evaluateAutoMovieCast()
                }
                serviceScope.launch {
                    if (preferencesManager?.getIsEnabled() == true) performScan()
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if ((lastForegroundPackage.isNullOrBlank() || lastForegroundPackage == packageName) &&
                    pkg.isNotBlank() && !isIdleOrSystemPackage(pkg)
                ) {
                    lastForegroundPackage = pkg
                }
                val isTamperPkg = cgTamperEnabled && (
                    pkg in ContentGuardLists.SETTINGS_PACKAGES ||
                        pkg.contains("launcher", ignoreCase = true) ||
                        pkg == "com.miui.home"
                    )
                val guardInterval = if (isTamperPkg) 150L else 450L
                if (now - lastGuardCheckMs >= guardInterval) {
                    checkContentGuardWindow(pkg, forceCheck = isTamperPkg)
                    evaluateAutoMovieCast()
                }
                if (now - lastContentTriggerMs >= 320L) {
                    lastContentTriggerMs = now
                    serviceScope.launch {
                        if (preferencesManager?.getIsEnabled() == true) performScan()
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (now - lastGuardCheckMs >= 200L) {
                    checkContentGuardWindow(pkg, forceCheck = true)
                }
            }
        }
    }

    private fun collectLimitedNodeText(node: AccessibilityNodeInfo?, out: StringBuilder, remaining: IntArray) {
        if (node == null || remaining[0] <= 0) return
        remaining[0]--
        node.text?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        node.contentDescription?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        for (i in 0 until minOf(node.childCount, 24)) {
            if (remaining[0] <= 0) break
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            collectLimitedNodeText(child, out, remaining)
            @Suppress("DEPRECATION")
            try { child.recycle() } catch (_: Exception) {}
        }
    }

    private fun checkContentGuardWindow(pkg: String, forceCheck: Boolean) {
        val now = System.currentTimeMillis()
        if (!forceCheck && now - lastGuardCheckMs < 450L) return
        lastGuardCheckMs = now

        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val rootPkg = root.packageName?.toString() ?: ""
            val effectivePkg = ContentGuardRules.resolveEffectiveWindowPackage(pkg, rootPkg)
            if (ContentGuardRules.shouldSkipGuardWindow(pkg, rootPkg, packageName)) {
                if (cgTamperEnabled && now > cgTamperUnlockUntilMs &&
                    (effectivePkg == "com.android.systemui" || effectivePkg == "android")
                ) {
                    val sysText = StringBuilder()
                    collectLimitedNodeText(root, sysText, intArrayOf(80))
                    if (ContentGuardRules.isSafeModePrompt(effectivePkg, sysText.toString())) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        overlayManager?.showBlockBanner(
                            "SaveGaze Protection Shield",
                            "Safe Mode is blocked while Uninstall Protection is active."
                        )
                        return
                    }
                }
                if (rootPkg == packageName && !projectionPromptOpen) {
                    lastForegroundPackage = packageName
                    trackedBoxes.clear()
                    activeBlurBoxes = emptyList()
                    consecutiveIntimateHits = 0
                    overlayManager?.clearBlurRegionsNow()
                }
                return
            }

            val urls = mutableListOf<String>()
            val searchTexts = mutableListOf<String>()
            val visibleLines = mutableListOf<String>()
            val treeHints = mutableSetOf<String>()
            if (lastWindowClassName.isNotBlank()) treeHints.add(lastWindowClassName)
            val hasPlayerFlag = booleanArrayOf(false)
            val texts = StringBuilder()
            val rightEdgeActionCats = mutableSetOf<String>()
            val tmpRect = Rect()
            collectNodeInfo(root, urls, searchTexts, visibleLines, texts, treeHints, hasPlayerFlag, rightEdgeActionCats, tmpRect, depth = 0, visited = intArrayOf(0))
            if (rightEdgeActionCats.size >= 3 && "post_comment_composer" !in treeHints) {
                treeHints.add("reel_right_action_stack")
            }
            if (IntimateExitRules.isSocialFeedApp(effectivePkg)) {
                val ctxNow = IntimateExitRules.classifyContext(
                    effectivePkg,
                    treeHints,
                    hasPlayerFlag[0],
                    resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                )
                val hasPostComposer = "post_comment_composer" in treeHints
                val isDetailNow = (ctxNow == MediaAppContext.REELS_SHORT) || hasPostComposer
                if (isDetailNow) {
                    socialBrowseStreak = 0
                    if (!inSocialMediaDetail) {
                        inSocialMediaDetail = true
                        scanGeneration.incrementAndGet()
                        trackedBoxes.clear()
                        activeBlurBoxes = emptyList()
                        lastScreenSignature = null
                        fastPassDone = false
                        settledTilePassDone = false
                        staticCleanConfirmed = false
                        resetIntimateVideoState()
                        overlayManager?.clearBlurRegionsNow()
                    }
                } else if (inSocialMediaDetail) {
                    socialBrowseStreak++
                    if (socialBrowseStreak < 2 && "reel_right_action_stack" in lastTreeHints) {
                        // Transient 1-frame AccessibilityNodeInfo drop during Reel UI animation: keep Reel context sticky!
                        treeHints.add("reel_right_action_stack")
                    } else if (socialBrowseStreak >= 2) {
                        inSocialMediaDetail = false
                        socialBrowseStreak = 0
                    }
                }
            }
            lastTreeHints = treeHints
            lastHasSeekBarOrPlayer = hasPlayerFlag[0]
            val allText = texts.toString()

            // A. Tamper / Settings / Launcher Uninstall Shield
            val isTamperCandidate = effectivePkg in ContentGuardLists.SETTINGS_PACKAGES ||
                effectivePkg.contains("launcher", ignoreCase = true) ||
                effectivePkg == "com.miui.home"
            if (cgTamperEnabled && now > cgTamperUnlockUntilMs && isTamperCandidate) {
                if (ContentGuardRules.isSafeModePrompt(effectivePkg, allText)) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    overlayManager?.showBlockBanner(
                        "SaveGaze Protection Shield",
                        "Safe Mode is blocked while Uninstall Protection is active."
                    )
                    return
                }
                if (ContentGuardRules.isTamperSettingsScreen(effectivePkg, allText, DeviceAdminHelper.isActive(this))) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    overlayManager?.showBlockBanner(
                        "SaveGaze Protection Shield",
                        "Disable Uninstall Protection in SaveGaze before uninstalling or changing protection settings."
                    )
                    return
                }
            }

            // B. App Blocker fallback (if another launcher/split window hosts blocked package)
            if (cgAppEnabled && effectivePkg in cgBlockedApps) {
                triggerGuardBlock("App Blocked", "Blocked app: $effectivePkg", goHome = true)
                return
            }

            // C. Browser URL Bar, Search Input (e.g. Facebook/Social/Search), & Visible Text Blocker
            val skipTextGuard = effectivePkg in ContentGuardLists.SETTINGS_PACKAGES ||
                effectivePkg in ContentGuardLists.SKIP_TEXT_GUARD_PACKAGES ||
                effectivePkg.contains("launcher", ignoreCase = true) ||
                effectivePkg.contains("inputmethod", ignoreCase = true) ||
                effectivePkg.contains("keyboard", ignoreCase = true) ||
                effectivePkg.contains("gboard", ignoreCase = true)

            // B2. Cross-App & Cross-Browser Severe/Extreme Nudity Movie & Series Blocker (Nuvio Parents Guide)
            if (severeNudityBlockerEnabled && !skipTextGuard && effectivePkg != packageName) {
                val activePlaybackTitle = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, effectivePkg)?.title
                val isNuvioApp = effectivePkg.contains("nuvio", ignoreCase = true)
                val allowAllTextSevereScan = SevereNudityRules.shouldScanVisibleScreenText(
                    pkg = effectivePkg,
                    urls = urls,
                    searchTexts = searchTexts,
                    activePlaybackTitle = activePlaybackTitle
                )
                val isMediaContext = SevereNudityRules.isStreamingOrVideoApp(effectivePkg) ||
                    !activePlaybackTitle.isNullOrBlank() ||
                    urls.any { SevereNudityRules.hasMediaIntent(it) } ||
                    searchTexts.any { SevereNudityRules.hasMediaIntent(it) } ||
                    (allowAllTextSevereScan && SevereNudityRules.hasMediaIntent(allText.take(2_000)))

                // 1. Instant zero-network block when Nuvio itself displays Severe/Extreme Nudity warning
                if (isNuvioApp && SevereNudityRules.detectSevereNudityInNuvioUi(allText)) {
                    val candidates = SevereNudityRules.extractMediaTitleCandidates(
                        pkg = effectivePkg,
                        urls = urls,
                        searchTexts = searchTexts,
                        visibleLines = visibleLines,
                        mediaSessionTitle = activePlaybackTitle
                    )
                    val title = candidates.firstOrNull() ?: activePlaybackTitle ?: "Severe Nudity Title"
                    val key = SevereNudityRules.normalizeTitleKey(title)
                    if (key.length >= 4 && title != "Severe Nudity Title") {
                        val imdb = SevereNudityRules.extractImdbId(allText)
                        val discovered = SevereTitleEntry(key = key, title = title, imdbId = imdb, severity = "severe")
                        serviceScope.launch { preferencesManager?.addBlockedSevereTitle(discovered) }
                    }
                    blockSevereNudityTitle(title, effectivePkg)
                    return
                }

                // 2. Instant 0ms match against built-in + cached Severe/Extreme titles across URLs, search inputs, playback & screen
                val activeSevereList = SevereNudityRules.buildActiveSevereTitles(blockedSevereTitles)
                if (activeSevereList.isNotEmpty()) {
                    if (!activePlaybackTitle.isNullOrBlank()) {
                        SevereNudityRules.matchesBlockedSevereTitle(activePlaybackTitle, activeSevereList, isMediaContext = true)?.let { hit ->
                            blockSevereNudityTitle(hit.title, effectivePkg)
                            return
                        }
                    }
                    for (u in urls) {
                        SevereNudityRules.matchesBlockedSevereTitle(u, activeSevereList, isMediaContext = true)?.let { hit ->
                            blockSevereNudityTitle(hit.title, effectivePkg)
                            return
                        }
                    }
                    for (q in searchTexts) {
                        SevereNudityRules.matchesBlockedSevereTitle(q, activeSevereList, isMediaContext = true)?.let { hit ->
                            blockSevereNudityTitle(hit.title, effectivePkg)
                            return
                        }
                    }
                    if (allowAllTextSevereScan && allText.isNotEmpty()) {
                        SevereNudityRules.matchesBlockedSevereTitle(allText, activeSevereList, isMediaContext = isMediaContext)?.let { hit ->
                            blockSevereNudityTitle(hit.title, effectivePkg)
                            return
                        }
                    }
                }

                // 3. Live api.tiffara.com Parents Guide check for IMDb IDs & media title candidates
                val liveQueries = LinkedHashSet<String>()
                for (u in urls) SevereNudityRules.extractImdbId(u)?.let { liveQueries.add(it) }
                if (allowAllTextSevereScan) {
                    SevereNudityRules.extractImdbId(allText.take(4_000))?.let { liveQueries.add(it) }
                }
                SevereNudityRules.extractMediaTitleCandidates(
                    pkg = effectivePkg,
                    urls = urls,
                    searchTexts = searchTexts,
                    visibleLines = visibleLines,
                    mediaSessionTitle = activePlaybackTitle
                ).forEach { liveQueries.add(it) }

                for (query in liveQueries.take(2)) {
                    val state = severeNudityRepository.checkNonBlocking(query, serviceScope) { entry ->
                        serviceScope.launch(Dispatchers.Main) {
                            if (severeNudityBlockerEnabled && lastForegroundPackage == effectivePkg) {
                                blockSevereNudityTitle(entry.title, effectivePkg)
                            }
                        }
                    }
                    if (state is SevereCheckState.Blocked) {
                        blockSevereNudityTitle(state.entry.title, effectivePkg)
                        return
                    }
                }
            }

            if ((cgWebsiteEnabled || cgKeywordEnabled) && !skipTextGuard) {
                val activeDomains = if (cgWebsiteEnabled) cgActiveDomains else emptySet()
                for (u in urls) {
                    val res = ContentGuardRules.checkUrl(
                        rawUrl = u,
                        blockedDomains = activeDomains,
                        customKeywords = cgCustomKeywords,
                        keywordBlockerEnabled = cgKeywordEnabled
                    )
                    if (res.blocked) {
                        triggerGuardBlock(res.reason, res.matchedItem, goHome = false)
                        return
                    }
                }

                for (queryText in searchTexts) {
                    val res = ContentGuardRules.checkSearchOrInputText(
                        rawInput = queryText,
                        blockedDomains = activeDomains,
                        customKeywords = cgCustomKeywords,
                        keywordBlockerEnabled = cgKeywordEnabled
                    )
                    if (res.blocked) {
                        triggerGuardBlock(res.reason, res.matchedItem, goHome = false)
                        return
                    }
                }

                if (cgKeywordEnabled && allText.isNotEmpty()) {
                    val threshold = if (effectivePkg in ContentGuardLists.BROWSER_PACKAGES) 3 else 2
                    val textRes = ContentGuardRules.checkVisibleScreenText(
                        screenText = allText,
                        customKeywords = cgCustomKeywords,
                        blockedDomains = activeDomains,
                        threshold = threshold
                    )
                    if (textRes.blocked) {
                        triggerGuardBlock(textRes.reason, textRes.matchedItem, goHome = false)
                        return
                    }
                }

                // Zero-cast subtitle/caption intimate scene detection
                if (intimateGuardEnabled && isProtectionEnabled && !intimateActionInProgress.get() && allText.isNotEmpty()) {
                    val captionHit = IntimateCaptionRules.detectIntimateCaption(allText)
                    if (captionHit != null && (System.currentTimeMillis() - lastIntimateActionMs >= 2_500L)) {
                        triggerIntimateAction(
                            IntimateSignals(
                                triggered = true,
                                instant = true,
                                reason = "Intimate Caption ($captionHit)",
                                confidence = 0.85f,
                                isKissOrBedCue = false
                            )
                        )
                        return
                    }
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun isReelRailActionLabel(l: String): Boolean {
        return l == "like" || l == "comment" || l == "share" || l == "send" ||
            l == "save" || l == "bookmark" || l == "save video" || l == "remix" ||
            l == "more" || l == "more options" ||
            l == "audio" || l == "mute" || l == "unmute" || l == "pause" ||
            l.startsWith("like ") || l.startsWith("comment") || l.contains("comment") ||
            l.contains("view comment") || l.startsWith("share") ||
            l.contains("like button") || l.contains("comment button") || l.contains("share button") ||
            l.contains("audio page") || l.contains("original audio")
    }

    private fun reelRailActionCategory(l: String): String? = when {
        !isReelRailActionLabel(l) -> null
        l == "like" || l.startsWith("like ") || l.contains("like button") -> "like"
        l == "comment" || l.startsWith("comment") || l.contains("comment") -> "comment"
        l == "share" || l.startsWith("share") || l.contains("share button") || l == "send" -> "share"
        l == "save" || l == "bookmark" || l == "save video" || l == "remix" -> "save"
        l == "more" || l == "more options" -> "more"
        else -> "audio"
    }

    private fun collectNodeInfo(
        node: AccessibilityNodeInfo?,
        urls: MutableList<String>,
        searchTexts: MutableList<String>,
        visibleLines: MutableList<String>,
        texts: StringBuilder,
        treeHints: MutableSet<String>,
        hasPlayerFlag: BooleanArray,
        rightEdgeActionCats: MutableSet<String>,
        tmpRect: Rect,
        depth: Int,
        visited: IntArray
    ) {
        if (node == null || depth > 26 || visited[0] >= 600 || texts.length > 20_000) return
        visited[0]++
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val clsName = node.className?.toString()?.lowercase() ?: ""
        if (viewId.isNotEmpty() && treeHints.size < 80) {
            treeHints.add(viewId)
        }
        if (clsName.contains("seekbar") || viewId.contains("player") || viewId.contains("exo_") || viewId.contains("seek")) {
            hasPlayerFlag[0] = true
        }
        val labelLower = (desc ?: text)?.trim()?.lowercase() ?: ""
        if (labelLower.isNotEmpty()) {
            if (labelLower.contains("what's on your mind") ||
                labelLower.contains("create a post") ||
                labelLower.contains("create post") ||
                labelLower.contains("write something")
            ) {
                treeHints.add("social_home_composer")
            }
            if (labelLower.contains("comment on reel") || labelLower.contains("like reel") ||
                labelLower.contains("share reel") || labelLower.contains("save reel") ||
                labelLower.contains("original audio") || labelLower.contains("use audio") ||
                labelLower.contains("remix this reel") || labelLower.contains("shorts player") ||
                labelLower.contains("fb_shorts")
            ) {
                treeHints.add(labelLower.take(40))
            }
            if (labelLower.contains("fast forward") || labelLower.contains("skip forward")) {
                hasPlayerFlag[0] = true
            }
            if (labelLower.contains("write a public comment")) {
                treeHints.add("post_comment_composer")
            }
            val railCategory = if (labelLower.length <= 36) reelRailActionCategory(labelLower) else null
            if (railCategory != null) {
                val dispW = resources.displayMetrics.widthPixels
                val dispH = resources.displayMetrics.heightPixels
                node.getBoundsInScreen(tmpRect)
                if (dispW > 0 && tmpRect.width() > 0 && tmpRect.height() > 0 &&
                    tmpRect.left >= (dispW * 0.78f).toInt() &&
                    tmpRect.top >= (dispH * 0.35f).toInt()
                ) {
                    rightEdgeActionCats.add(railCategory)
                }
            }
        }
        val isSearchOrInput = node.isEditable || ContentGuardLists.SEARCH_BAR_ID_HINTS.any { viewId.contains(it) }

        if (!text.isNullOrBlank()) {
            val looksLikeUrlBar = ContentGuardLists.URL_BAR_ID_HINTS.any { viewId.contains(it) } ||
                text.contains("http://") || text.contains("https://") ||
                (text.contains('.') && !text.contains(' ') && text.length in 4..180)
            if (looksLikeUrlBar) {
                urls.add(text)
            } else if (isSearchOrInput && text.length in 2..200) {
                searchTexts.add(text)
            }
            if (texts.isNotEmpty()) texts.append(' ')
            texts.append(text)
            val trimmedLine = text.trim()
            if (visibleLines.size < 40 && trimmedLine.length in 2..90 && !looksLikeUrlBar) {
                visibleLines.add(trimmedLine)
            }
        }
        if (!desc.isNullOrBlank() && desc != text) {
            if (isSearchOrInput && desc.length in 2..200) {
                searchTexts.add(desc)
            }
            if (texts.isNotEmpty()) texts.append(' ')
            texts.append(desc)
        }

        val count = minOf(node.childCount, 50)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectNodeInfo(child, urls, searchTexts, visibleLines, texts, treeHints, hasPlayerFlag, rightEdgeActionCats, tmpRect, depth + 1, visited)
            @Suppress("DEPRECATION")
            try { child.recycle() } catch (_: Exception) {}
        }
    }

    private fun blockSevereNudityTitle(title: String, pkg: String) {
        if (activeWindowPackage() == packageName) return
        val now = System.currentTimeMillis()
        if (now - lastSevereBlockMs < 1_400L) return
        val repeatedSameScreen = (pkg == lastSevereBlockPkg && title.equals(lastSevereBlockTitle, ignoreCase = true) && now - lastSevereBlockMs < 4_500L)
        lastSevereBlockMs = now
        lastSevereBlockTitle = title
        lastSevereBlockPkg = pkg

        try {
            val am = cachedAudioManager ?: (getSystemService(AUDIO_SERVICE) as AudioManager)
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                am.requestAudioFocus(req)
                am.abandonAudioFocusRequest(req)
            }
        } catch (_: Exception) {
        }

        if (repeatedSameScreen) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        overlayManager?.showBlockBanner(
            "Severe Nudity Content Blocked",
            "$title is rated Severe/Extreme for Nudity and cannot be opened in any app or browser."
        )

        serviceScope.launch {
            val update = preferencesManager?.recordCrossBlockAndMaybeLockout(now)
            if (update?.triggeredLockout == true) {
                cgLockoutUntilMs = update.lockoutUntilMs
                syncLockoutOverlay()
            }
        }
    }

    private fun triggerGuardBlock(reason: String, detail: String, goHome: Boolean) {
        if (activeWindowPackage() == packageName) return
        val now = System.currentTimeMillis()
        if (now - lastGuardBlockMs < 1_800L) return
        lastGuardBlockMs = now

        if (goHome) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        overlayManager?.showBlockBanner(reason, "Blocked: $detail")

        serviceScope.launch {
            val update = preferencesManager?.recordCrossBlockAndMaybeLockout(now)
            if (update?.triggeredLockout == true) {
                cgLockoutUntilMs = update.lockoutUntilMs
                syncLockoutOverlay()
            }
        }
    }

    override fun onInterrupt() {
        cleanup()
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanup()
    }

    private fun isScreenAwakeAndUnlocked(): Boolean {
        val screenOn = powerManager?.isInteractive ?: true
        if (!screenOn) return false
        val locked = keyguardManager?.isKeyguardLocked ?: false
        return !locked
    }

    private fun activeWindowPackage(): String? = try {
        val root = rootInActiveWindow
        val rPkg = root?.packageName?.toString()
        @Suppress("DEPRECATION")
        try { root?.recycle() } catch (_: Exception) {}
        rPkg
    } catch (_: Exception) {
        null
    }

    private fun preemptivelyPauseVpnForFinanceLaunch() {
        preemptiveFinanceLaunchUntilMs = System.currentTimeMillis() + 4_500L
        financeVpnResumeJob?.cancel()
        financeVpnResumeJob = null
        if (SaveGazeVpnService.isRunningFlow.value) {
            lastFinanceVpnPausedAtMs = System.currentTimeMillis()
            SaveGazeVpnService.pauseForFinanceApp(applicationContext)
        }
        financeVpnResumeJob = serviceScope.launch {
            delay(4_600L)
            val curr = activeWindowPackage()
            if (SaveGazeVpnService.isPausedForFinance() && !ContentGuardRules.shouldKeepFinanceVpnPause(curr)) {
                SaveGazeVpnService.resumeFromFinanceApp(applicationContext)
            }
        }
    }

    private fun syncFinanceVpnState(
        pkg: String,
        windowClassName: String? = null,
        eventType: Int = 0
    ) {
        if (ContentGuardRules.isTrustedFinanceApp(pkg)) {
            preemptiveFinanceLaunchUntilMs = 0L
            financeVpnResumeJob?.cancel()
            financeVpnResumeJob = null
            val now = System.currentTimeMillis()
            val wasVpnRunning = SaveGazeVpnService.isRunningFlow.value
            if (wasVpnRunning) {
                lastFinanceVpnPausedAtMs = now
                SaveGazeVpnService.pauseForFinanceApp(applicationContext)
            }
            if (activeBlurBoxes.isNotEmpty() || trackedBoxes.isNotEmpty()) {
                scanGeneration.incrementAndGet()
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                overlayManager?.clearBlurRegionsNow()
            }
            val vpnJustPaused = wasVpnRunning ||
                (SaveGazeVpnService.isPausedForFinance() && (now - lastFinanceVpnPausedAtMs) <= 3_500L)
            val lastRelaunch = lastFinanceRelaunchMsByPkg[pkg] ?: 0L
            val cooldownOk = lastRelaunch == 0L || (now - lastRelaunch) >= ContentGuardRules.FINANCE_RELAUNCH_COOLDOWN_MS
            if (cooldownOk && financeRelaunchJob?.isActive != true && (vpnJustPaused || SaveGazeVpnService.isPausedForFinance())) {
                val fastMatch = vpnJustPaused &&
                    ContentGuardRules.isStrictVpnStartupFinanceApp(pkg) &&
                    ContentGuardRules.isStartupOrDialogClassName(windowClassName)
                val shouldInspectText = !fastMatch && (
                    eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                        windowClassName?.contains("dialog", ignoreCase = true) == true ||
                        windowClassName?.contains("alert", ignoreCase = true) == true
                    )
                val visibleText = if (shouldInspectText) extractQuickVisibleText() else null
                if (ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                        pkg = pkg,
                        vpnJustPaused = vpnJustPaused,
                        windowClassName = windowClassName,
                        visibleText = visibleText,
                        lastRelaunchAtMs = lastRelaunch,
                        nowMs = now
                    )
                ) {
                    scheduleFinanceAppRelaunch(pkg, now)
                }
            }
            return
        }
        if (ContentGuardRules.isLocalNetworkVpnExemptPackage(pkg)) {
            preemptiveFinanceLaunchUntilMs = 0L
            financeVpnResumeJob?.cancel()
            financeVpnResumeJob = null
            if (SaveGazeVpnService.isRunningFlow.value) {
                lastFinanceVpnPausedAtMs = System.currentTimeMillis()
                SaveGazeVpnService.pauseForFinanceApp(applicationContext)
            }
            if (activeBlurBoxes.isNotEmpty() || trackedBoxes.isNotEmpty()) {
                scanGeneration.incrementAndGet()
                trackedBoxes.clear()
                confirmedMaleRegions.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                overlayManager?.clearBlurRegionsNow()
            }
            return
        }
        if (SaveGazeVpnService.isPausedForFinance() && !ContentGuardRules.shouldKeepFinanceVpnPause(pkg)) {
            val activePkg = activeWindowPackage()
            if (activePkg != null && ContentGuardRules.shouldKeepFinanceVpnPause(activePkg)) {
                return
            }
            if (System.currentTimeMillis() < preemptiveFinanceLaunchUntilMs &&
                pkg != packageName &&
                pkg !in ContentGuardLists.BROWSER_PACKAGES
            ) {
                return
            }
            if ((pkg == packageName && activePkg == packageName) || pkg in ContentGuardLists.BROWSER_PACKAGES) {
                preemptiveFinanceLaunchUntilMs = 0L
                financeVpnResumeJob?.cancel()
                financeVpnResumeJob = null
                SaveGazeVpnService.resumeFromFinanceApp(applicationContext)
            } else if (financeVpnResumeJob?.isActive != true) {
                financeVpnResumeJob = serviceScope.launch {
                    delay(2_500L)
                    val curr = activeWindowPackage() ?: pkg
                    if (SaveGazeVpnService.isPausedForFinance() && !ContentGuardRules.shouldKeepFinanceVpnPause(curr)) {
                        SaveGazeVpnService.resumeFromFinanceApp(applicationContext)
                    }
                }
            }
        }
    }

    private fun hasActiveSystemVpn(): Boolean = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.allNetworks?.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } == true
    } catch (_: Exception) {
        false
    }

    private fun extractQuickVisibleText(maxChars: Int = 800): String {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return ""
        val sb = StringBuilder()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 10 || sb.length >= maxChars) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                sb.append(it).append(' ')
            }
            if (sb.length >= maxChars) return
            val count = node.childCount
            for (i in 0 until count) {
                if (sb.length >= maxChars) break
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                try {
                    walk(child, depth + 1)
                } finally {
                    @Suppress("DEPRECATION")
                    try { child.recycle() } catch (_: Exception) {}
                }
            }
        }
        return try {
            walk(root, 0)
            sb.toString().trim()
        } finally {
            @Suppress("DEPRECATION")
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun scheduleFinanceAppRelaunch(pkg: String, triggerMs: Long) {
        lastFinanceRelaunchMsByPkg[pkg] = triggerMs
        financeRelaunchJob?.cancel()
        financeRelaunchJob = serviceScope.launch {
            delay(300L)
            var vpnStillUp = hasActiveSystemVpn()
            var attempts = 0
            while (vpnStillUp && attempts < 10) {
                delay(150L)
                vpnStillUp = hasActiveSystemVpn()
                attempts++
            }
            if (vpnStillUp) {
                Log.w(TAG, "Skipping $pkg relaunch — another VPN transport is still active")
                return@launch
            }
            delay(200L)
            if (!SaveGazeVpnService.isPausedForFinance() || SaveGazeVpnService.isRunningFlow.value) {
                return@launch
            }
            if (activeWindowPackage() != pkg) return@launch
            val currText = extractQuickVisibleText()
            if (ContentGuardRules.isFinanceLoginReadyText(currText)) {
                Log.i(TAG, "Skipping $pkg relaunch — login screen already active")
                return@launch
            }
            if (ContentGuardRules.isFinanceVpnWarningText(currText)) {
                val root = try { rootInActiveWindow } catch (_: Exception) { null }
                if (root != null) {
                    var clicked = false
                    try {
                        val okNodes = root.findAccessibilityNodeInfosByText("OK").orEmpty()
                        for (n in okNodes) {
                            try {
                                if (!clicked) {
                                    if (n.isClickable) {
                                        clicked = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    } else {
                                        val parent = try { n.parent } catch (_: Exception) { null }
                                        if (parent != null) {
                                            try {
                                                if (parent.isClickable) {
                                                    clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                                }
                                            } finally {
                                                @Suppress("DEPRECATION")
                                                try { parent.recycle() } catch (_: Exception) {}
                                            }
                                        }
                                    }
                                }
                            } finally {
                                @Suppress("DEPRECATION")
                                try { n.recycle() } catch (_: Exception) {}
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        try { root.recycle() } catch (_: Exception) {}
                    }
                    if (clicked) {
                        delay(250L)
                    }
                }
            }
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            } ?: return@launch
            try {
                Log.i(TAG, "Relaunching $pkg cleanly after pausing VPN TUN")
                startActivity(launchIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to relaunch $pkg after VPN pause: ${e.message}")
            }
        }
    }

    private fun isIdleOrSystemPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg == packageName ||
            pkg == "com.android.systemui" ||
            pkg in ContentGuardLists.SETTINGS_PACKAGES ||
            pkg in ContentGuardLists.SKIP_TEXT_GUARD_PACKAGES ||
            ContentGuardRules.isTrustedFinanceApp(pkg) ||
            pkg.contains("launcher", ignoreCase = true) ||
            pkg.contains("galaxyfinder", ignoreCase = true) ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true)
    }

    private fun releaseMediaProjectionAudioOnly() {
        // On Android 11+, screenshots use AccessibilityService.takeScreenshot(); stop MediaProjection cleanly so Screen Cast ends immediately
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stopCastDebounceJob?.cancel()
            audioIntimateDetector?.stop()
            mediaProjection?.stop()
            mediaProjection = null
            mediaProjectionData = null
            mediaProjectionResultCode = 0
            ScreenCastForegroundService.stop(this)
            Log.i(TAG, "Screen Cast stopped cleanly (auto-stop or toggle off)")
        }
    }

    private fun evaluateAutoMovieCast() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!isProtectionEnabled || !intimateGuardEnabled || !autoMovieAudioCastEnabled) return
        val now = System.currentTimeMillis()
        if (!isScreenAwakeAndUnlocked()) {
            if (mediaProjection != null && !intimateAudioEnabled) {
                releaseMediaProjectionAudioOnly()
            }
            return
        }
        if (projectionPromptOpen) return

        val pkg = lastForegroundPackage ?: ""
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val isMediaPlaying = cachedAudioManager?.isMusicActive == true
        val shouldCastNow = IntimateExitRules.shouldAutoCastAudio(
            packageName = pkg,
            treeHints = lastTreeHints,
            hasSeekBarOrPlayerControls = lastHasSeekBarOrPlayer,
            isLandscape = isLandscape,
            isMediaPlaying = isMediaPlaying
        )

        if (shouldCastNow) {
            stopCastDebounceJob?.cancel()
            if (mediaProjection == null && (now - lastCastExitMs >= 2_500L) && (now - lastCastGrantedMs >= 4_000L)) {
                projectionPromptOpen = true
                val promptIntent = Intent(this, ProjectionPromptActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(ProjectionPromptActivity.EXTRA_TARGET_PACKAGE, pkg)
                }
                startActivity(promptIntent)
            } else if (mediaProjection != null && audioIntimateDetector?.isCapturing() != true) {
                startAudioCaptureIfReady()
            }
        } else if (!intimateAudioEnabled && mediaProjection != null && (now - lastCastGrantedMs >= 4_000L) && stopCastDebounceJob?.isActive != true) {
            stopCastDebounceJob = serviceScope.launch {
                delay(3_200L)
                val checkNow = System.currentTimeMillis()
                val rePkg = lastForegroundPackage ?: ""
                val reLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                val rePlaying = cachedAudioManager?.isMusicActive == true
                val stillNeeded = IntimateExitRules.shouldAutoCastAudio(
                    packageName = rePkg,
                    treeHints = lastTreeHints,
                    hasSeekBarOrPlayerControls = lastHasSeekBarOrPlayer,
                    isLandscape = reLandscape,
                    isMediaPlaying = rePlaying
                ) || (rePlaying && (rePkg.contains("youtube") || rePkg in ContentGuardLists.BROWSER_PACKAGES))
                if (!stillNeeded && !intimateAudioEnabled && !projectionPromptOpen && mediaProjection != null && (checkNow - lastCastGrantedMs >= 4_000L)) {
                    releaseMediaProjectionAudioOnly()
                    overlayManager?.showBlockBanner(
                        "Screen Cast Stopped",
                        "Exited video player — Screen Cast turned off to save battery"
                    )
                }
            }
        }
    }

    private fun startScanningLoop() {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (!isScreenAwakeAndUnlocked()) {
                        if (SaveGazeVpnService.isPausedForFinance()) {
                            financeVpnResumeJob?.cancel()
                            financeVpnResumeJob = null
                            SaveGazeVpnService.resumeFromFinanceApp(applicationContext)
                        }
                        if (activeBlurBoxes.isNotEmpty()) {
                            trackedBoxes.clear()
                            activeBlurBoxes = emptyList()
                            overlayManager?.clearBlurRegions()
                        }
                        delay(1_500L)
                        continue
                    }

                    val enabled = isProtectionEnabled
                    val activeRootPkg = activeWindowPackage()
                    if (!activeRootPkg.isNullOrBlank()) {
                        syncFinanceVpnState(activeRootPkg)
                    }
                    if (activeRootPkg == packageName) {
                        if (!projectionPromptOpen) {
                            lastForegroundPackage = packageName
                        }
                        if (activeBlurBoxes.isNotEmpty()) {
                            trackedBoxes.clear()
                            activeBlurBoxes = emptyList()
                            overlayManager?.clearBlurRegions()
                        }
                        publishSkipInfo(null, activeMatch = false)
                        delay(1_100L)
                        continue
                    }
                    evaluateAutoMovieCast()
                    val activePkgForLoop = lastForegroundPackage ?: ""
                    val blockedSeverePlayback = if (severeNudityBlockerEnabled && !isIdleOrSystemPackage(activePkgForLoop)) {
                        tryBlockSevereMediaPlayback(activePkgForLoop)
                    } else {
                        false
                    }
                    val jumpedByTimestamp = if (!blockedSeverePlayback && enabled && !isIdleOrSystemPackage(lastForegroundPackage)) {
                        tryHandleCommunityTimestampSkip()
                    } else {
                        publishSkipInfo(null, activeMatch = false)
                        false
                    }
                    if (!blockedSeverePlayback && !jumpedByTimestamp && enabled && !isIdleOrSystemPackage(lastForegroundPackage)) {
                        performScan()
                    } else if (!enabled || isIdleOrSystemPackage(lastForegroundPackage)) {
                        if (activeBlurBoxes.isNotEmpty()) {
                            trackedBoxes.clear()
                            activeBlurBoxes = emptyList()
                            overlayManager?.clearBlurRegions()
                        }
                    }

                    val baseInterval = preferencesManager?.getScanInterval() ?: 250L
                    val verifyingPostSkip = consecutiveSkipsOnSameVideo in 1..15 &&
                        (System.currentTimeMillis() - lastIntimateActionMs <= 7_500L)
                    val activePkg = lastForegroundPackage ?: ""
                    val mediaOrSocialActive = cachedAudioManager?.isMusicActive == true ||
                        IntimateExitRules.isSocialFeedApp(activePkg) ||
                        IntimateExitRules.classifyContext(
                            activePkg,
                            lastTreeHints,
                            lastHasSeekBarOrPlayer,
                            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        ) != MediaAppContext.BROWSER_OR_GENERAL
                    val targetInterval = when {
                        !enabled || isIdleOrSystemPackage(activePkg) -> 1_100L
                        verifyingPostSkip || hasTimestampMatchActive -> 340L
                        mediaOrSocialActive || activeBlurBoxes.isNotEmpty() -> 340L
                        lastScreenIsStatic -> 850L
                        else -> maxOf(baseInterval, 340L)
                    }
                    val sinceLastShot = System.currentTimeMillis() - lastNativeShotMs
                    val sleepMs = if (targetInterval <= 350L && sinceLastShot in 1L until 340L) {
                        (342L - sinceLastShot).coerceIn(40L, 342L)
                    } else {
                        targetInterval
                    }
                    delay(sleepMs)
                } catch (_: Exception) {
                    delay(400L)
                }
            }
        }
    }

    private fun performScan(): Boolean {
        if (activeWindowPackage() == packageName) {
            if (!projectionPromptOpen) lastForegroundPackage = packageName
            if (activeBlurBoxes.isNotEmpty()) {
                trackedBoxes.clear()
                confirmedMaleRegions.clear()
                activeBlurBoxes = emptyList()
                overlayManager?.clearBlurRegionsNow()
            }
            return false
        }
        if (!isScreenAwakeAndUnlocked() || isIdleOrSystemPackage(lastForegroundPackage) || intimateActionInProgress.get()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Respect Android's 333ms AccessibilityService screenshot throttle to avoid dropped cycles
            val now = System.currentTimeMillis()
            if (now - lastNativeShotMs < 335L) return false
            if (!scanning.compareAndSet(false, true)) return false
            lastNativeShotMs = now
            performNativeScreenshot()
            return true
        } else if (virtualDisplay == null) {
            setupMediaProjection()
            return true
        }
        return false
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun performNativeScreenshot() {
        if (activeWindowPackage() == packageName) {
            if (!projectionPromptOpen) lastForegroundPackage = packageName
            scanning.set(false)
            return
        }
        val activePkg = lastForegroundPackage ?: ""
        // On Android 14+, takeScreenshotOfWindow captures ONLY the target app window (excluding our blur overlay)
        // so AI tracking, gender classification, and MobileCLIP never suffer self-occlusion flicker.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            activePkg.isNotBlank() &&
            (windowShotFallbackUntilByPkg[activePkg] ?: 0L) <= System.currentTimeMillis()
        ) {
            val targetWin = findActiveAppWindow()
            if (targetWin != null) {
                val (winId, winBounds) = targetWin
                try {
                    takeScreenshotOfWindow(
                        winId,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                windowShotFailStreakByPkg.remove(activePkg)
                                handleScreenshotResult(
                                    screenshot = screenshot,
                                    isCleanWindowCapture = true,
                                    winBounds = winBounds,
                                    capturePkg = activePkg
                                )
                            }

                            override fun onFailure(errorCode: Int) {
                                if (errorCode != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && activePkg.isNotBlank()) {
                                    val fails = (windowShotFailStreakByPkg[activePkg] ?: 0) + 1
                                    if (fails >= 3) {
                                        windowShotFailStreakByPkg.remove(activePkg)
                                        windowShotFallbackUntilByPkg[activePkg] = System.currentTimeMillis() + 15_000L
                                        Log.w(TAG, "takeScreenshotOfWindow failed $fails times (code=$errorCode) for $activePkg; using display capture for 15s")
                                    } else {
                                        windowShotFailStreakByPkg[activePkg] = fails
                                    }
                                }
                                scanning.set(false)
                            }
                        }
                    )
                    return
                } catch (_: Exception) {
                }
            }
        }
        performDisplayScreenshot()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun performDisplayScreenshot() {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        handleScreenshotResult(
                            screenshot = screenshot,
                            isCleanWindowCapture = false,
                            winBounds = null,
                            capturePkg = lastForegroundPackage ?: ""
                        )
                    }

                    override fun onFailure(errorCode: Int) {
                        scanning.set(false)
                    }
                }
            )
        } catch (_: Exception) {
            scanning.set(false)
        }
    }

    private fun findActiveAppWindow(): Pair<Int, Rect>? {
        return try {
            val allWindows = windows ?: return null
            var bestId = -1
            var bestBounds: Rect? = null
            var bestPriority = -1
            var bestLayer = Int.MIN_VALUE
            for (w in allWindows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = try { w.root } catch (_: Exception) { null }
                val pkg = root?.packageName?.toString()
                @Suppress("DEPRECATION")
                try { root?.recycle() } catch (_: Exception) {}
                if (pkg == packageName) continue
                val bounds = Rect()
                w.getBoundsInScreen(bounds)
                if (bounds.width() < 100 || bounds.height() < 100) continue
                val priority = (if (w.isActive) 4 else 0) + (if (w.isFocused) 2 else 0)
                val layer = w.layer
                val area = bounds.width().toLong() * bounds.height()
                val bestArea = bestBounds?.let { it.width().toLong() * it.height() } ?: -1L
                val isBetter = priority > bestPriority ||
                    (priority == bestPriority && layer > bestLayer) ||
                    (priority == bestPriority && layer == bestLayer && area > bestArea)
                if (isBetter) {
                    bestPriority = priority
                    bestLayer = layer
                    bestId = w.id
                    bestBounds = bounds
                }
            }
            if (bestId >= 0 && bestBounds != null) bestId to bestBounds else null
        } catch (_: Exception) {
            null
        }
    }

    private fun hasTransparentCenterHole(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return false
        val pts = arrayOf(
            w / 2 to h / 2,
            w / 3 to h / 2,
            (w * 2) / 3 to h / 2,
            w / 2 to h / 3,
            w / 2 to (h * 2) / 3
        )
        var transparentCount = 0
        for ((x, y) in pts) {
            if (((bmp.getPixel(x, y) ushr 24) and 0xFF) < 200) transparentCount++
        }
        return transparentCount >= 3
    }

    private fun resetIntimateVideoState() {
        clipGeneration.incrementAndGet()
        lastClipScore = null
        lastClipScoredMs = 0L
        lastEvaluatedClipMs = 0L
        lastSceneSafety = null
        lastSceneSafetyMs = 0L
        consecutiveIntimateHits = 0
        lastIntimateHitMs = 0L
        staticClipEvaluated = false
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun handleScreenshotResult(
        screenshot: ScreenshotResult,
        isCleanWindowCapture: Boolean,
        winBounds: Rect?,
        capturePkg: String
    ) {
        serviceScope.launch {
            var handedOffToDisplay = false
            try {
                val hwBuffer = screenshot.hardwareBuffer
                val colorSpace = screenshot.colorSpace
                val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                hwBuffer.close()
                if (hwBitmap != null) {
                    val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    hwBitmap.recycle()
                    if (softBitmap != null) {
                        if (isCleanWindowCapture && hasTransparentCenterHole(softBitmap)) {
                            softBitmap.recycle()
                            if (capturePkg.isNotBlank()) {
                                windowShotFallbackUntilByPkg[capturePkg] = System.currentTimeMillis() + 3_500L
                                Log.w(TAG, "SurfaceView hole detected in takeScreenshotOfWindow for $capturePkg; using display capture for 3.5s")
                            }
                            handedOffToDisplay = true
                            try {
                                mainExecutor.execute { performDisplayScreenshot() }
                            } catch (_: Exception) {
                                handedOffToDisplay = false
                            }
                            return@launch
                        }
                        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                        val metrics = DisplayMetrics()
                        @Suppress("DEPRECATION")
                        wm.defaultDisplay.getRealMetrics(metrics)
                        val dispW = metrics.widthPixels.coerceAtLeast(1)
                        val dispH = metrics.heightPixels.coerceAtLeast(1)
                        // takeScreenshotOfWindow can report transient mid-animation winBounds while returning the full surface buffer.
                        val isFullScreenCapture = softBitmap.width >= dispW * 0.92f && softBitmap.height >= dispH * 0.90f
                        val offsetX = if (isFullScreenCapture) 0f else (winBounds?.left?.toFloat() ?: 0f)
                        val offsetY = if (isFullScreenCapture) 0f else (winBounds?.top?.toFloat() ?: 0f)
                        val scaleX = if (isFullScreenCapture) {
                            1f
                        } else if (winBounds != null && softBitmap.width > 0) {
                            winBounds.width().toFloat() / softBitmap.width.toFloat()
                        } else 1f
                        val scaleY = if (isFullScreenCapture) {
                            1f
                        } else if (winBounds != null && softBitmap.height > 0) {
                            winBounds.height().toFloat() / softBitmap.height.toFloat()
                        } else 1f
                        processBitmap(softBitmap, isCleanWindowCapture, offsetX, offsetY, scaleX, scaleY)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error processing screenshot", e)
            } finally {
                if (!handedOffToDisplay) {
                    scanning.set(false)
                    if (isProtectionEnabled &&
                        !lastScreenIsStatic &&
                        (System.currentTimeMillis() - lastNativeShotMs >= 335L) &&
                        !isIdleOrSystemPackage(lastForegroundPackage)
                    ) {
                        serviceScope.launch(Dispatchers.Main) {
                            if (isProtectionEnabled && !isIdleOrSystemPackage(lastForegroundPackage)) {
                                performScan()
                            }
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun setupMediaProjection() {
        val data = mediaProjectionData ?: return
        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return

        if (mediaProjection == null) {
            mediaProjection = try {
                mpManager.getMediaProjection(mediaProjectionResultCode, data)?.also { mp ->
                    mp.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() {
                            Log.i(TAG, "MediaProjection.Callback.onStop() invoked")
                            audioIntimateDetector?.stop()
                            mediaProjection = null
                            mediaProjectionData = null
                            mediaProjectionResultCode = 0
                            ScreenCastForegroundService.stop(this@SaveGazeAccessibilityService)
                        }
                    }, Handler(Looper.getMainLooper()))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to get MediaProjection", e)
                ScreenCastForegroundService.stop(this)
                return
            }
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        // Start playback audio capture on Android 10+ regardless of whether VirtualDisplay is needed
        startAudioCaptureIfReady()

        // Android 11+ uses AccessibilityService.takeScreenshot() for display capture; VirtualDisplay is only for API < 30
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || virtualDisplay != null) return

        if (handlerThread == null) {
            handlerThread = HandlerThread("SaveGazeCaptureThread").apply { start() }
            backgroundHandler = Handler(handlerThread!!.looper)
        }

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener({ reader -> handleCapturedFrame(reader) }, backgroundHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SaveGazeVirtualDisplay",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            backgroundHandler
        )
    }

    private fun startAudioCaptureIfReady() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!intimateGuardEnabled || (!intimateAudioEnabled && !autoMovieAudioCastEnabled)) return
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPerm) return

        val mp = mediaProjection ?: return
        val audioDetector = audioIntimateDetector ?: return
        if (audioDetector.isCapturing()) return

        val started = audioDetector.start(mp, serviceScope) { result ->
            lastAudioResult = result
            lastAudioScoredMs = System.currentTimeMillis()
            handleAudioResult(result)
        }
        Log.i(TAG, "Audio playback capture started=$started")
    }

    private fun handleAudioResult(result: AudioIntimateResult) {
        if (!isProtectionEnabled || !intimateGuardEnabled || (!intimateAudioEnabled && !autoMovieAudioCastEnabled)) return
        if (intimateActionInProgress.get()) return
        val pkg = lastForegroundPackage ?: return
        if (isIdleOrSystemPackage(pkg) || IntimateExitRules.isSocialFeedApp(pkg)) return

        val now = System.currentTimeMillis()
        val freshClipScore = lastClipScore?.takeIf { now - lastClipScoredMs < 2_500L }
        val freshSafety = lastSceneSafety?.takeIf { now - lastFullInferenceMs < 2_500L }
        val hasFreshVisual = (freshClipScore != null) || (freshSafety != null)
        val visualUnclear = IntimateSceneRules.isVisualUnclearForAudio(
            sceneSafety = freshSafety,
            hasSemiNude = activeBlurBoxes.isNotEmpty(),
            kissOrBedCue = false,
            clipKissProb = freshClipScore?.intimateProb ?: 0f,
            clipMargin = freshClipScore?.margin ?: 0f,
            hasFreshVisual = hasFreshVisual
        )
        if (result.score >= 0.35f && result.topLabel.isNotBlank()) {
            Log.i(TAG, "Audio score=${result.score} label=${result.topLabel} unclear=$visualUnclear pkg=$pkg")
        }
        if (!visualUnclear) {
            consecutiveAudioHits = 0
            return
        }

        val requiredAudioHits = if (consecutiveSkipsOnSameVideo in 1..15 && (now - lastIntimateActionMs <= 7_500L)) 2 else 3
        if (result.score >= 0.55f && result.topLabel.isNotBlank()) {
            consecutiveAudioHits++
            if (consecutiveAudioHits >= requiredAudioHits) {
                consecutiveAudioHits = 0
                serviceScope.launch(Dispatchers.Main) {
                    val signals = IntimateSignals(
                        triggered = true,
                        instant = true,
                        reason = "Intimate Audio (${result.topLabel})",
                        confidence = result.score,
                        isKissOrBedCue = false
                    )
                    triggerIntimateAction(signals)
                }
            }
        } else {
            consecutiveAudioHits = 0
        }
    }

    private fun handleCapturedFrame(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        val now = System.currentTimeMillis()
        if (now - lastFrameTime < 140L || !scanning.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastFrameTime = now
        processImage(image)
    }

    private fun processImage(image: Image) {
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenWidth
            val bitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            image.close()

            val cleanBitmap = if (rowPadding > 0) {
                Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight).also {
                    if (it != bitmap) bitmap.recycle()
                }
            } else {
                bitmap
            }

            serviceScope.launch(Dispatchers.Default) {
                try {
                    processBitmap(cleanBitmap)
                } finally {
                    scanning.set(false)
                }
            }
        } catch (_: Exception) {
            image.close()
            scanning.set(false)
        }
    }

    private suspend fun processBitmap(
        bitmap: Bitmap,
        isCleanWindowCapture: Boolean = false,
        winOffsetX: Float = 0f,
        winOffsetY: Float = 0f,
        winScaleX: Float = 1f,
        winScaleY: Float = 1f
    ) {
        val currentDetector = detector ?: run {
            bitmap.recycle()
            return
        }

        try {
            val myScanGen = scanGeneration.get()
            if (preferencesManager?.getIsEnabled() == false) {
                overlayManager?.clearBlurRegions()
                return
            }

            val now = System.currentTimeMillis()
            val didScrollRecently = userJustScrolled && (now - lastScrollTimestamp < 450L)
            if (userJustScrolled && !didScrollRecently) {
                userJustScrolled = false
            }

            val activePkg = lastForegroundPackage ?: ""
            val isLandscapeFrame = bitmap.width > bitmap.height
            val activeContext = IntimateExitRules.classifyContext(
                activePkg, lastTreeHints, lastHasSeekBarOrPlayer, isLandscapeFrame
            )
            val isActiveVideoPlayback = activeContext == MediaAppContext.MOVIE_SERIES_PLAYER ||
                activeContext == MediaAppContext.REELS_SHORT

            val isFullScreenReel = activeContext == MediaAppContext.REELS_SHORT
            // Compute screen change BEFORE running heavy ONNX networks; clean window capture sees real video pixels everywhere
            val allExcluded = if (isCleanWindowCapture) emptyList() else (activeBlurBoxes + trackedBoxes.map { it.box })
            val currentSignature = computeScreenSignature(bitmap, allExcluded)
            val screenChange = BlurTrackerRules.analyzeScreenChange(lastScreenSignature, currentSignature)
            lastScreenIsStatic = screenChange.isStatic
            if (screenChange.isSceneCut && (!isFullScreenReel || didScrollRecently)) {
                trackedBoxes.clear()
                confirmedMaleRegions.clear()
                activeBlurBoxes = emptyList()
                overlayManager?.clearBlurRegionsNow()
            }
            if (didScrollRecently) {
                confirmedMaleRegions.clear()
            }
            if (!screenChange.isStatic || screenChange.isSceneCut || didScrollRecently) {
                staticClipEvaluated = false
                staticCleanConfirmed = false
                if (screenChange.isSceneCut || (activeBlurBoxes.isEmpty() && trackedBoxes.isEmpty())) {
                    fastPassDone = false
                    settledTilePassDone = false
                }
            }
            var scanGen = clipGeneration.get()
            if (screenChange.isSceneCut && isFullScreenReel) {
                if (didScrollRecently) {
                    resetIntimateVideoState()
                    scanGen = clipGeneration.get()
                } else {
                    lastSceneSafety = null
                    lastSceneSafetyMs = 0L
                    staticClipEvaluated = false
                }
            }

            if (staticCleanConfirmed && screenChange.isStatic && !isActiveVideoPlayback && !didScrollRecently && (now - lastFullInferenceMs < 5_000L)) {
                publishHealth {
                    it.copy(
                        lastFrameAtMillis = now,
                        lastError = if (it.overlayActive) null else it.lastError
                    )
                }
                return
            }

            val bWidth = bitmap.width.toFloat()
            val bHeight = bitmap.height.toFloat()
            val sensitivity = currentSensitivity
            currentDetector.confidenceThreshold = sensitivity
            genderPersonDetector?.confidenceThreshold = (sensitivity + 0.02f).coerceIn(0.22f, 0.45f)

            val includePordaTiles = !isFullScreenReel
            val includePordaSubBands = !isFullScreenReel && fastPassDone && !didScrollRecently && !screenChange.isSceneCut
            val runQuadrantTiles = !isFullScreenReel && (didScrollRecently || screenChange.isSceneCut || activeBlurBoxes.isNotEmpty() || trackedBoxes.isNotEmpty() || !settledTilePassDone || !staticCleanConfirmed || (changedFrameCounter++ % 4 == 0))
            val markSettled = !isFullScreenReel && includePordaSubBands && !didScrollRecently && !screenChange.isSceneCut
            val recentAudioActive = now - lastAudioScoredMs < 2_000L && lastAudioResult.score >= 0.25f

            val blueCastBand = bitmap.findStrongBlueCastBand()
            val inferenceBitmap = if (blueCastBand != null) bitmap.withWhiteBalancedBand(blueCastBand) else bitmap
            val genderFilter: GenderFilter
            val shouldBlurFaces: Boolean
            val personBoxes: List<PersonGenderBox>
            val sceneSafety: SceneSafetyScores?
            val detections: List<Detection>
            val filtered: com.savegaze.ml.FilteredDetections
            try {
                // Run NudeNet + PordaV4x3 + SwiftFormer concurrently on Dispatchers.Default
                val runSceneClassifier = intimateGuardEnabled && (
                    if (isFullScreenReel) {
                        lastSceneSafety == null || (now - lastSceneSafetyMs >= 1_600L) || recentAudioActive
                    } else {
                        !screenChange.isStatic || isActiveVideoPlayback || recentAudioActive
                    }
                )
                val (baseDetections: List<Detection>, detectedPersonBoxes: List<PersonGenderBox>, detectedSceneSafety: SceneSafetyScores?) = withContext(Dispatchers.Default) {
                    val nudeJob = async {
                        currentDetector.detect(
                            inferenceBitmap,
                            includeQuadrants = runQuadrantTiles,
                            extraFocusBand = blueCastBand
                        )
                    }
                    val genderJob = async {
                        genderPersonDetector?.detect(
                            bitmap,
                            includeTiles = includePordaTiles,
                            extraFocusBand = blueCastBand,
                            includeSubBands = includePordaSubBands
                        ) ?: emptyList()
                    }
                    val safetyJob = async { if (runSceneClassifier) intimateSceneDetector?.classify(bitmap) else null }
                    Triple(nudeJob.await(), genderJob.await(), safetyJob.await())
                }
                personBoxes = detectedPersonBoxes
                sceneSafety = detectedSceneSafety
                if (sceneSafety != null && clipGeneration.get() == scanGen) {
                    lastSceneSafety = sceneSafety
                    lastSceneSafetyMs = System.currentTimeMillis()
                }

                genderFilter = preferencesManager?.getGenderFilter() ?: GenderFilter.NONE
                if (lastGenderFilter != null && lastGenderFilter != genderFilter) {
                    trackedBoxes.clear()
                    activeBlurBoxes = emptyList()
                    overlayManager?.clearBlurRegions()
                }
                lastGenderFilter = genderFilter

                // Zoom-scan small collage/grid target-gender portraits that fall below NudeNet's 320px full-frame floor
                detections = if (((!isFullScreenReel && runQuadrantTiles) || blueCastBand != null) && (!didScrollRecently || screenChange.isStatic) && genderFilter != GenderFilter.NONE && personBoxes.isNotEmpty()) {
                    val candidatePersons = personBoxes
                        .asSequence()
                        .filter { pb ->
                            val matchesGender = when (genderFilter) {
                                GenderFilter.FEMALE_ONLY -> pb.gender == PersonGender.FEMALE
                                GenderFilter.MALE_ONLY -> pb.gender == PersonGender.MALE
                                GenderFilter.BOTH -> true
                                GenderFilter.NONE -> false
                            }
                            val hasOppositeFaceInside = when (genderFilter) {
                                GenderFilter.FEMALE_ONLY -> baseDetections.any { d ->
                                    d.label == com.savegaze.ml.NudeLabel.FACE_MALE &&
                                        (d.confidence >= 0.58f || pb.confidence < 0.70f || pb.oppositeConfidence >= 0.08f) &&
                                        baseDetections.none { same -> same.label.isFace && same.label != d.label && same.box.iou(d.box) > 0.35f } && (
                                        d.box.iou(pb.box) > 0.05f ||
                                            (d.box.centerX in pb.box.x1..pb.box.x2 &&
                                                d.box.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2)
                                        )
                                }
                                GenderFilter.MALE_ONLY -> baseDetections.any { d ->
                                    d.label == com.savegaze.ml.NudeLabel.FACE_FEMALE &&
                                        (d.confidence >= 0.58f || pb.confidence < 0.70f || pb.oppositeConfidence >= 0.08f) &&
                                        baseDetections.none { same -> same.label.isFace && same.label != d.label && same.box.iou(d.box) > 0.35f } && (
                                        d.box.iou(pb.box) > 0.05f ||
                                            (d.box.centerX in pb.box.x1..pb.box.x2 &&
                                                d.box.centerY in (pb.box.y1 - pb.box.height * 0.15f)..pb.box.y2)
                                        )
                                }
                                else -> false
                            }
                            matchesGender &&
                                !hasOppositeFaceInside &&
                                pb.confidence >= 0.25f &&
                                pb.confidence > pb.oppositeConfidence * 2.0f &&
                                pb.box.width in 42f..(bWidth * 0.90f) &&
                                pb.box.height in 68f..(bHeight * 0.70f) &&
                                !(pb.box.width > bWidth * 0.82f && pb.box.height > bHeight * 0.62f) &&
                                baseDetections.none { d ->
                                    ((d.label.isExposed && d.confidence >= 0.28f) || (!d.label.isFace && d.confidence >= 0.50f)) &&
                                        d.box.centerX in pb.box.x1..pb.box.x2 &&
                                        d.box.centerY in pb.box.y1..pb.box.y2
                                }
                        }
                        .sortedByDescending { it.confidence }
                        .toList()
                    val dedupedPersons = mutableListOf<com.savegaze.ml.PersonGenderBox>()
                    for (pb in candidatePersons) {
                        if (dedupedPersons.none { it.box.iou(pb.box) > 0.30f }) {
                            dedupedPersons.add(pb)
                            if (dedupedPersons.size >= (if (includePordaSubBands) 5 else 3)) break
                        }
                    }
                    val cropBoxes = dedupedPersons.map { pb ->
                        val padX = maxOf(pb.box.width * 0.14f, 22f)
                        val padTop = if (pb.box.height < bHeight * 0.22f) {
                            maxOf(pb.box.height * 0.28f, 32f)
                        } else {
                            maxOf(pb.box.height * 0.12f, 16f)
                        }
                        val padBottom = if (pb.box.height < bHeight * 0.22f) {
                            maxOf(pb.box.height * 0.48f, 36f)
                        } else {
                            maxOf(pb.box.height * 0.14f, 20f)
                        }
                        BoundingBox(
                            (pb.box.x1 - padX).coerceIn(0f, bWidth),
                            (pb.box.y1 - padTop).coerceIn(0f, bHeight),
                            (pb.box.x2 + padX).coerceIn(0f, bWidth),
                            (pb.box.y2 + padBottom).coerceIn(0f, bHeight)
                        )
                    }
                    if (cropBoxes.isNotEmpty()) {
                        currentDetector.detectInRegions(
                            bitmap = inferenceBitmap,
                            regions = cropBoxes,
                            existingDetections = baseDetections,
                            minCoveredConfidence = 0.28f
                        )
                    } else {
                        baseDetections
                    }
                } else {
                    baseDetections
                }

                shouldBlurFaces = preferencesManager?.getBlurFaces() ?: false
                filtered = currentDetector.filterDetections(
                    detections = detections,
                    personDetections = personBoxes,
                    genderFilter = genderFilter,
                    blurFaces = shouldBlurFaces,
                    bitmap = inferenceBitmap
                )
            } finally {
                if (inferenceBitmap !== bitmap) inferenceBitmap.recycle()
            }

            val matchingFaces = when (genderFilter) {
                GenderFilter.NONE -> emptyList()
                GenderFilter.BOTH -> filtered.faces
                GenderFilter.FEMALE_ONLY -> filtered.faces.filter { it.label.isFemale == true }
                GenderFilter.MALE_ONLY -> filtered.faces.filter { it.label.isFemale == false }
            }
            val oppositeFaces = when (genderFilter) {
                GenderFilter.NONE -> emptyList()
                GenderFilter.BOTH -> emptyList()
                GenderFilter.FEMALE_ONLY -> filtered.faces.filter { it.label.isFemale == false }
                GenderFilter.MALE_ONLY -> filtered.faces.filter { it.label.isFemale == true }
            }

            val matchingPersons = when (genderFilter) {
                GenderFilter.NONE -> emptyList()
                GenderFilter.BOTH -> personBoxes.map { it.box }
                GenderFilter.FEMALE_ONLY -> personBoxes.filter { it.gender == PersonGender.FEMALE && it.confidence >= 0.25f && it.confidence > it.oppositeConfidence * 2.0f }.map { it.box }
                GenderFilter.MALE_ONLY -> personBoxes.filter { it.gender == PersonGender.MALE && it.confidence >= 0.25f && it.confidence > it.oppositeConfidence * 2.0f }.map { it.box }
            }

            val needsTransform = winOffsetX != 0f || winOffsetY != 0f || winScaleX != 1f || winScaleY != 1f
            fun mapBox(b: BoundingBox): BoundingBox = if (!needsTransform) b else BoundingBox(
                winOffsetX + b.x1 * winScaleX,
                winOffsetY + b.y1 * winScaleY,
                winOffsetX + b.x2 * winScaleX,
                winOffsetY + b.y2 * winScaleY
            )
            val screenCandidatesRaw = if (needsTransform) filtered.mergedBlurBoxes.map(::mapBox) else filtered.mergedBlurBoxes
            val screenProtected = if (needsTransform) filtered.protectedFaces.map(::mapBox) else filtered.protectedFaces
            val screenMatchingFaces = if (needsTransform) matchingFaces.map { it.copy(box = mapBox(it.box)) } else matchingFaces
            val screenOppositeFaces = if (needsTransform) oppositeFaces.map { it.copy(box = mapBox(it.box)) } else oppositeFaces
            val screenMatchingPersons = if (needsTransform) matchingPersons.map(::mapBox) else matchingPersons
            val screenPersonBoxes = if (needsTransform) personBoxes.map { it.copy(box = mapBox(it.box)) } else personBoxes
            val screenAllFaces = if (needsTransform) filtered.faces.map { it.copy(box = mapBox(it.box)) } else filtered.faces
            val screenToBlur = if (needsTransform) filtered.toBlur.map { it.copy(box = mapBox(it.box)) } else filtered.toBlur
            val trackScreenW = if (needsTransform) maxOf(winOffsetX + bWidth * winScaleX, resources.displayMetrics.widthPixels.toFloat()) else bWidth
            val trackScreenH = if (needsTransform) maxOf(winOffsetY + bHeight * winScaleY, resources.displayMetrics.heightPixels.toFloat()) else bHeight

            // Abort painting stale ONNX results if the user swiped, scrolled, or switched apps mid-scan
            if (scanGeneration.get() != myScanGen) return
            BlurTrackerRules.updateConfirmedMaleRegions(
                regions = confirmedMaleRegions,
                personBoxes = screenPersonBoxes,
                faces = screenAllFaces,
                screenW = trackScreenW,
                screenH = trackScreenH,
                now = now,
                isSceneCut = screenChange.isSceneCut,
                topHalfCut = screenChange.topHalfCut,
                bottomHalfCut = screenChange.bottomHalfCut
            )
            val screenCandidates = BlurTrackerRules.filterCandidatesAgainstConfirmedMales(
                candidates = screenCandidatesRaw,
                explicitFemaleParts = screenToBlur,
                confirmedMales = confirmedMaleRegions,
                genderFilter = genderFilter,
                now = now
            )
            lastFullInferenceMs = System.currentTimeMillis()
            if (!isFullScreenReel && !includePordaSubBands) {
                fastPassDone = true
            }
            if (markSettled) {
                fastPassDone = true
                settledTilePassDone = true
            }

            val boxesToApply = BlurTrackerRules.updateTrackedBoxes(
                trackedBoxes = trackedBoxes,
                candidateBoxes = screenCandidates,
                matchingFaces = screenMatchingFaces,
                oppositeFaces = screenOppositeFaces,
                screenW = trackScreenW,
                screenH = trackScreenH,
                now = now,
                isStaticScreen = lastScreenIsStatic,
                isSceneCut = screenChange.isSceneCut,
                didScroll = didScrollRecently && !screenChange.isStatic,
                isCleanWindowCapture = isCleanWindowCapture,
                matchingPersons = screenMatchingPersons,
                topHalfCut = screenChange.topHalfCut,
                bottomHalfCut = screenChange.bottomHalfCut
            )

            if (markSettled && screenChange.isStatic && boxesToApply.isEmpty() && trackedBoxes.isEmpty() && screenCandidatesRaw.isEmpty()) {
                staticCleanConfirmed = true
            }

            if (preferencesManager?.getIsEnabled() != true || isIdleOrSystemPackage(lastForegroundPackage)) {
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = currentSignature
                overlayManager?.clearBlurRegionsNow()
            } else if (boxesToApply.isNotEmpty()) {
                activeBlurBoxes = boxesToApply
                if (currentSignature.count { it != -1 } >= 8) {
                    lastScreenSignature = currentSignature
                }
                overlayManager?.updateBlurRegions(boxesToApply, screenProtected)
            } else {
                activeBlurBoxes = emptyList()
                lastScreenSignature = currentSignature
                overlayManager?.clearBlurRegions()
            }

            // Evaluate Intimate Video / Kissing / Bed Scene / Audio Auto-Action ("blur first, then act")
            val skipIntimateExit = activePkg.isBlank() ||
                activePkg == packageName ||
                activePkg == "com.android.systemui" ||
                activePkg in ContentGuardLists.SETTINGS_PACKAGES ||
                activePkg in ContentGuardLists.SKIP_TEXT_GUARD_PACKAGES ||
                activePkg.contains("launcher", ignoreCase = true)
            val hasActiveMedia = if (!skipIntimateExit && activeContext == MediaAppContext.BROWSER_OR_GENERAL && !lastHasSeekBarOrPlayer && !isLandscapeFrame) {
                SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, activePkg) != null
            } else {
                false
            }
            val allowIntimateExit = !skipIntimateExit && IntimateExitRules.shouldEvaluateIntimateExit(
                packageName = activePkg,
                context = activeContext,
                hasSeekBarOrPlayerControls = lastHasSeekBarOrPlayer,
                isLandscape = isLandscapeFrame,
                isMediaPlaying = hasActiveMedia
            )
            if (!allowIntimateExit) {
                consecutiveIntimateHits = 0
            }

            if (intimateGuardEnabled && clipGeneration.get() == scanGen && allowIntimateExit && !intimateActionInProgress.get()) {
                val clipDetector = mobileClipDetector
                val isSocialFeedBrowse = IntimateExitRules.isSocialFeedApp(activePkg) &&
                    activeContext == MediaAppContext.BROWSER_OR_GENERAL
                if (clipDetector != null &&
                    (!screenChange.isStatic || (isActiveVideoPlayback && !staticClipEvaluated)) &&
                    !isSocialFeedBrowse &&
                    (activeContext != MediaAppContext.BROWSER_OR_GENERAL || lastHasSeekBarOrPlayer || isLandscapeFrame) &&
                    now - lastClipLaunchMs >= (if (activeContext == MediaAppContext.REELS_SHORT) 300L else 400L) &&
                    clipInferenceInFlight.compareAndSet(false, true)
                ) {
                    if (screenChange.isStatic) {
                        staticClipEvaluated = true
                    }
                    lastClipLaunchMs = now
                    val launchGen = scanGen
                    val clipFocusBoxes = filtered.faces.map { it.box }.ifEmpty { personBoxes.map { it.box } }
                    val clipCrop = createCenterSquareClipCrop(bitmap, clipFocusBoxes)
                    if (clipCrop != null) {
                        serviceScope.launch(Dispatchers.Default) {
                            try {
                                val score = clipDetector.classify(clipCrop)
                                if (score != null && clipGeneration.get() == launchGen) {
                                    lastClipScore = score
                                    lastClipScoredMs = System.currentTimeMillis()
                                    if (score.intimateProb >= 0.45f) {
                                        Log.i(TAG, "MobileCLIP score prob=${score.intimateProb} margin=${score.margin} pkg=$activePkg")
                                    }
                                }
                            } finally {
                                if (!clipCrop.isRecycled) clipCrop.recycle()
                                clipInferenceInFlight.set(false)
                            }
                        }
                    } else {
                        clipInferenceInFlight.set(false)
                    }
                }

                val hasConfidentRealFace = detections.any { it.label.isFace && it.confidence >= 0.45f }
                val nonSyntheticDetections = detections.filter { d ->
                    d.label.isFace || !bitmap.isLikelySyntheticOrAnimation(d.box, hasConfidentRealFace)
                }
                val onlySyntheticBodies = !hasConfidentRealFace &&
                    detections.any { !it.label.isFace } &&
                    nonSyntheticDetections.none { !it.label.isFace }
                if (onlySyntheticBodies) {
                    consecutiveIntimateHits = 0
                } else {
                    val audioActive = !IntimateExitRules.isSocialFeedApp(activePkg) &&
                        (intimateAudioEnabled || (autoMovieAudioCastEnabled && mediaProjection != null))
                    val freshAudioScore = if (now - lastAudioScoredMs < 2_000L && audioActive) lastAudioResult.score else 0f
                    val freshAudioLabel = if (now - lastAudioScoredMs < 2_000L && audioActive) lastAudioResult.topLabel else ""
                    val evalNow = System.currentTimeMillis()
                    val evalSafety = sceneSafety ?: if (!lastScreenIsStatic && !isActiveVideoPlayback) null else lastSceneSafety?.takeIf { evalNow - lastSceneSafetyMs < 3_000L }
                    val freshClip = if (!isSocialFeedBrowse) lastClipScore?.takeIf { evalNow - lastClipScoredMs < 2_200L } else null
                    val hasFreshVisual = (evalSafety != null) || (freshClip != null)
                    val continuingIntimateScene = (activeContext == MediaAppContext.MOVIE_SERIES_PLAYER) &&
                        consecutiveSkipsOnSameVideo in 1..15 &&
                        (evalNow - lastIntimateActionMs <= 7_500L)
                    val rawSignals = IntimateSceneRules.evaluate(
                        detections = nonSyntheticDetections,
                        personBoxes = personBoxes,
                        sceneSafety = evalSafety,
                        audioScore = freshAudioScore,
                        audioLabel = freshAudioLabel,
                        screenW = bWidth,
                        screenH = bHeight,
                        sensitivity = sensitivity,
                        clipKissProb = freshClip?.intimateProb ?: 0f,
                        clipMargin = freshClip?.margin ?: 0f,
                        allowDarkClipFallback = (activeContext == MediaAppContext.MOVIE_SERIES_PLAYER),
                        continuingIntimateScene = continuingIntimateScene,
                        hasFreshVisual = hasFreshVisual,
                        isSocialReel = (activeContext == MediaAppContext.REELS_SHORT),
                        clipNakedCoupleSim = freshClip?.nakedCoupleSim ?: 0f,
                        clipNakedCoupleMargin = freshClip?.nakedCoupleMargin ?: -1f
                    )
                    // On social home feeds (reading text/posts), blur boxes still protect media; never auto-scroll/back unless explicit nudity
                    val signals = if (isSocialFeedBrowse && rawSignals.triggered && !rawSignals.reason.contains("Explicit")) {
                        rawSignals.copy(triggered = false, instant = false)
                    } else {
                        rawSignals
                    }
                    if (signals.triggered) {
                        val isClipTrigger = signals.reason.contains("CLIP")
                        val isDuplicateClipSample = !signals.instant && isClipTrigger && freshClip != null && lastClipScoredMs == lastEvaluatedClipMs
                        if (!isDuplicateClipSample) {
                            if (isClipTrigger && freshClip != null) {
                                lastEvaluatedClipMs = lastClipScoredMs
                            }
                            consecutiveIntimateHits++
                            lastIntimateHitMs = evalNow
                            val neededHits = if (signals.instant) 1 else 2
                            if (consecutiveIntimateHits >= neededHits && (evalNow - lastIntimateActionMs >= 1_400L)) {
                                Log.i(TAG, "Triggering intimate action: ${signals.reason} (conf=${signals.confidence}, pkg=$activePkg)")
                                consecutiveIntimateHits = 0
                                lastIntimateHitMs = 0L
                                cleanFramesSinceSkip = 0
                                serviceScope.launch(Dispatchers.Main) {
                                    triggerIntimateAction(signals)
                                }
                            } else if (consecutiveIntimateHits < neededHits) {
                                Log.i(TAG, "Intimate hit $consecutiveIntimateHits/$neededHits: ${signals.reason} (prob=${freshClip?.intimateProb}, margin=${freshClip?.margin}, pkg=$activePkg)")
                            }
                        }
                    } else {
                        val waitingForNewReelClip = isFullScreenReel && freshClip != null && lastClipScoredMs == lastEvaluatedClipMs
                        val soloFaceCount = nonSyntheticDetections.count { it.label.isFace }
                        val hasClearSoloFaceNow = soloFaceCount == 1 && personBoxes.size < 2 &&
                            !rawSignals.isKissOrBedCue &&
                            nonSyntheticDetections.any { it.label.isFace && it.confidence >= 0.45f }
                        val preserveHit = BlurTrackerRules.shouldPreserveReelIntimateHit(
                            isFullScreenReel = isFullScreenReel,
                            currentHits = consecutiveIntimateHits,
                            msSinceLastHit = evalNow - lastIntimateHitMs,
                            hasFreshClip = freshClip != null,
                            freshClipProb = freshClip?.intimateProb ?: 0f,
                            freshClipMargin = freshClip?.margin ?: -1f,
                            waitingForNewClip = waitingForNewReelClip,
                            hasClearSoloFace = hasClearSoloFaceNow
                        )
                        if (!preserveHit) {
                            consecutiveIntimateHits = (consecutiveIntimateHits - 1).coerceAtLeast(0)
                        }
                        if (consecutiveSkipsOnSameVideo > 0 && (freshClip != null || (!isActiveVideoPlayback && sceneSafety != null))) {
                            cleanFramesSinceSkip++
                        }
                        if ((cleanFramesSinceSkip >= 2 && (evalNow - lastIntimateActionMs >= 1_800L)) || (evalNow - lastIntimateActionMs >= 8_000L)) {
                            consecutiveSkipsOnSameVideo = 0
                            cleanFramesSinceSkip = 0
                        }
                    }
                }
            }

            publishHealth {
                it.copy(
                    lastFrameAtMillis = System.currentTimeMillis(),
                    lastError = if (it.overlayActive) null else it.lastError
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in processBitmap", e)
        } finally {
            bitmap.recycle()
        }
    }

    private fun computeScreenSignature(bitmap: Bitmap, excludeBoxes: List<BoundingBox>): IntArray {
        val sig = IntArray(196)
        val w = bitmap.width
        val h = bitmap.height
        var idx = 0
        for (row in 1..14) {
            for (col in 1..14) {
                val x = (w * col / 15).coerceIn(0, w - 1)
                val y = (h * row / 15).coerceIn(0, h - 1)
                val inside = excludeBoxes.any { b ->
                    x.toFloat() in (b.x1 - 6f)..(b.x2 + 6f) && y.toFloat() in (b.y1 - 6f)..(b.y2 + 6f)
                }
                sig[idx++] = if (inside) -1 else bitmap.getPixel(x, y)
            }
        }
        return sig
    }

    private fun findActiveVideoBandY(source: Bitmap): Pair<Int, Int>? {
        val w = source.width
        val h = source.height
        if (w < 100 || h < 200) return null
        val yStart = (h * 0.10f).toInt()
        val yEnd = (h * 0.82f).toInt()
        val yStep = maxOf(12, h / 120)
        val xStart = (w * 0.08f).toInt()
        val xEnd = (w * 0.92f).toInt()
        val xSamples = 24
        val xStep = maxOf(1, (xEnd - xStart) / xSamples)

        var bestStart = -1
        var bestEnd = -1
        var currStart = -1
        var y = yStart
        while (y < yEnd) {
            var sum = 0f
            var sumSq = 0f
            var count = 0
            var x = xStart
            while (x < xEnd) {
                val px = source.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                sum += luma
                sumSq += luma * luma
                count++
                x += xStep
            }
            val mean = if (count > 0) sum / count else 0f
            val variance = if (count > 0) (sumSq / count - mean * mean).coerceAtLeast(0f) else 0f
            val std = kotlin.math.sqrt(variance)
            val isBanner = (mean < 18f && std < 15f) || (mean > 138f && std < 24f)
            if (!isBanner) {
                if (currStart < 0) currStart = y
                if (y - currStart > bestEnd - bestStart) {
                    bestStart = currStart
                    bestEnd = y
                }
            } else {
                currStart = -1
            }
            y += yStep
        }
        val bandH = bestEnd - bestStart
        return if (bestStart >= 0 && bandH >= (h * 0.24f).toInt() && bandH < (h * 0.90f).toInt()) {
            bestStart to bestEnd
        } else {
            null
        }
    }

    private fun createCenterSquareClipCrop(source: Bitmap, faceBoxes: List<BoundingBox> = emptyList()): Bitmap? {
        return try {
            val w = source.width
            val h = source.height
            val (activeTop, activeBottom) = when {
                // On widescreen cinema (e.g. 21:9 movies), trim horizontal top/bottom letterbox bars before cropping
                w >= h * 1.45f -> {
                    val pad = (h * 0.10f).toInt()
                    pad to (h - pad)
                }
                // On portrait Reels, trim solid black letterbox bars and uniform bright/gray meme header/footer banners
                h > w * 1.25f -> findActiveVideoBandY(source) ?: (0 to h)
                else -> 0 to h
            }
            val activeH = (activeBottom - activeTop).coerceAtLeast(1)
            val activeBoxes = faceBoxes.filter { it.centerY in activeTop.toFloat()..activeBottom.toFloat() }
                .ifEmpty { faceBoxes }
            val primaryBoxes = if (activeBoxes.size > 2) {
                activeBoxes.sortedByDescending { it.width * it.height }.take(2)
            } else {
                activeBoxes
            }
            val cropSize = minOf(w, activeH).coerceAtLeast(1)
            val cropX = if (primaryBoxes.isNotEmpty() && w > cropSize) {
                val centerFocus = primaryBoxes.map { it.centerX }.average().toFloat()
                (centerFocus - cropSize / 2f).toInt().coerceIn(0, w - cropSize)
            } else {
                ((w - cropSize) / 2).coerceAtLeast(0)
            }
            val cropY = if (primaryBoxes.isNotEmpty() && activeH > cropSize) {
                val centerFocusY = primaryBoxes.map { it.centerY }.average().toFloat()
                (centerFocusY - cropSize / 2f).toInt().coerceIn(activeTop, (activeBottom - cropSize).coerceAtLeast(activeTop))
            } else {
                (activeTop + (activeH - cropSize) / 2).coerceIn(0, (h - cropSize).coerceAtLeast(0))
            }
            val square = Bitmap.createBitmap(source, cropX, cropY, cropSize, cropSize)
            if (cropSize == 256) {
                square
            } else {
                val scaled = Bitmap.createScaledBitmap(square, 256, 256, true)
                square.recycle()
                scaled
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun publishSkipInfo(info: String?, activeMatch: Boolean) {
        hasTimestampMatchActive = activeMatch
        if (lastPublishedSkipInfo != info) {
            lastPublishedSkipInfo = info
            publishHealth { it.copy(activeSkipMatchInfo = info) }
        }
    }

    private fun tryBlockSevereMediaPlayback(pkg: String): Boolean {
        if (!severeNudityBlockerEnabled || pkg.isBlank() || isIdleOrSystemPackage(pkg)) return false
        val snapshot = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, pkg) ?: return false
        val rawTitle = snapshot.title.trim()
        if (rawTitle.length < 3) return false

        val activeSevereList = SevereNudityRules.buildActiveSevereTitles(blockedSevereTitles)
        SevereNudityRules.matchesBlockedSevereTitle(rawTitle, activeSevereList, isMediaContext = true)?.let { hit ->
            blockSevereNudityTitle(hit.title, pkg)
            return true
        }
        val state = severeNudityRepository.checkNonBlocking(rawTitle, serviceScope) { entry ->
            serviceScope.launch(Dispatchers.Main) {
                if (severeNudityBlockerEnabled && lastForegroundPackage == pkg) {
                    blockSevereNudityTitle(entry.title, pkg)
                }
            }
        }
        if (state is SevereCheckState.Blocked) {
            blockSevereNudityTitle(state.entry.title, pkg)
            return true
        }
        return false
    }

    private fun tryHandleCommunityTimestampSkip(): Boolean {
        if (!isProtectionEnabled || !intimateGuardEnabled || !communitySkipEnabled) {
            publishSkipInfo(null, activeMatch = false)
            return false
        }
        val pkg = lastForegroundPackage ?: ""
        if (pkg.isBlank() || isIdleOrSystemPackage(pkg)) {
            publishSkipInfo(null, activeMatch = false)
            return false
        }
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val mediaCtx = IntimateExitRules.classifyContext(pkg, lastTreeHints, lastHasSeekBarOrPlayer, isLandscape)
        if (mediaCtx != MediaAppContext.MOVIE_SERIES_PLAYER && pkg !in ContentGuardLists.DRM_PROTECTED_PACKAGES) {
            publishSkipInfo(null, activeMatch = false)
            return false
        }

        val snapshot = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, pkg)
        if (snapshot == null || snapshot.title.isBlank()) {
            publishSkipInfo(null, activeMatch = false)
            return false
        }

        val lookup = communitySkipRepository.resolveNonBlocking(snapshot.title, snapshot.subtitle, serviceScope)
        when (lookup) {
            is SkipLookupState.Found -> {
                val info = "${lookup.sourceLabel}: ${lookup.displayTitle} (${lookup.segments.size} skips)"
                publishSkipInfo(info, activeMatch = true)
                if (snapshot.positionMs < 0L || intimateActionInProgress.get()) return false

                val match = CommunitySkipRules.findActiveSkipWindow(snapshot.positionMs, lookup.segments) ?: return false
                val segKey = "${lookup.cacheKey}:${match.segment.startMs}:${match.segment.endMs}"
                val now = System.currentTimeMillis()
                val sameSegCooldown = (segKey == lastSkippedSegmentKey) && (now - lastCommunityJumpMs < 8_000L)
                if (sameSegCooldown || (now - lastCommunityJumpMs < 2_500L) || (now - lastIntimateActionMs < 1_400L)) {
                    return false
                }
                triggerExactTimestampSkip(pkg, lookup, match, segKey)
                return true
            }
            is SkipLookupState.Loading -> {
                publishSkipInfo("Checking timestamps: ${lookup.normalizedTitle}…", activeMatch = false)
            }
            is SkipLookupState.NotFound -> {
                publishSkipInfo("AI Fallback: ${lookup.normalizedTitle}", activeMatch = false)
            }
            SkipLookupState.Idle -> publishSkipInfo(null, activeMatch = false)
        }
        return false
    }

    private fun triggerExactTimestampSkip(
        pkg: String,
        lookup: SkipLookupState.Found,
        match: MatchedSkipWindow,
        segKey: String
    ) {
        if (!intimateActionInProgress.compareAndSet(false, true)) return
        val startStr = CommunitySkipRules.formatMs(match.segment.startMs)
        val endStr = CommunitySkipRules.formatMs(match.segment.endMs)
        val reason = "${lookup.sourceLabel} Skip ($startStr → $endStr)"

        lastSkippedSegmentKey = segKey
        lastCommunityJumpMs = System.currentTimeMillis()

        val (w, h) = currentDisplaySize()
        overlayManager?.showIntimateShieldOverlay(reason, "Jumping past ${lookup.displayTitle} scene…")
        overlayManager?.updateBlurRegions(listOf(BoundingBox(0f, 0f, w.toFloat(), h.toFloat())), emptyList())

        serviceScope.launch(Dispatchers.Main) {
            try {
                delay(160L)
                val sought = SaveGazeMediaListenerService.seekActivePlaybackTo(this@SaveGazeAccessibilityService, pkg, match.targetEndMs)
                Log.i(TAG, "Hybrid timestamp skip [${lookup.sourceLabel}] ${lookup.displayTitle}: $startStr -> $endStr (seekTo=$sought)")
                delay(550L)

                val after = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this@SaveGazeAccessibilityService, pkg)
                val moved = sought && after != null && (
                    after.positionMs >= match.segment.startMs + 2_000L ||
                        abs(after.positionMs - match.targetEndMs) <= 4_500L
                    )
                if (!moved && pkg !in ContentGuardLists.DRM_PROTECTED_PACKAGES) {
                    performSkipSceneForward(w, h)
                    dispatchMediaFastForward()
                    delay(950L)
                }
            } finally {
                overlayManager?.clearBlurRegions()
                overlayManager?.hideIntimateShieldOverlay()
                audioIntimateDetector?.resetWindow()
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                staticClipEvaluated = false
                clipGeneration.incrementAndGet()
                lastClipScore = null
                lastClipScoredMs = 0L
                lastEvaluatedClipMs = 0L
                lastClipLaunchMs = 0L
                lastSceneSafety = null
                lastSceneSafetyMs = 0L
                lastAudioScoredMs = 0L
                consecutiveIntimateHits = 0
                consecutiveAudioHits = 0
                cleanFramesSinceSkip = 0
                try {
                    delay(200L)
                } finally {
                    lastIntimateActionMs = System.currentTimeMillis()
                    intimateActionInProgress.set(false)
                }
            }
        }
    }

    private fun triggerIntimateAction(signals: com.savegaze.ml.IntimateSignals) {
        val now = System.currentTimeMillis()
        if (now - lastIntimateActionMs < 1_400L) return
        if (!intimateActionInProgress.compareAndSet(false, true)) return

        val pkg = lastForegroundPackage ?: ""
        val (freshHints, freshSeekBar) = inspectCurrentMediaHints()
        val combinedHints = lastTreeHints + freshHints
        val hasSeekOrPlayer = lastHasSeekBarOrPlayer || freshSeekBar || (mediaProjection != null && !intimateAudioEnabled)
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val mediaContext = IntimateExitRules.classifyContext(
            packageName = pkg,
            treeHints = combinedHints,
            hasSeekBarOrPlayerControls = hasSeekOrPlayer,
            isLandscape = isLandscape
        )
        val action = IntimateExitRules.chooseAction(
            context = mediaContext,
            mode = intimateActionMode,
            consecutiveSkipsOnSameVideo = consecutiveSkipsOnSameVideo
        )
        val skipSeconds = IntimateExitRules.chooseSkipSeconds(
            consecutiveSkipsBeforeAction = consecutiveSkipsOnSameVideo,
            isTwoPersonFullyNudeIntimate = signals.isTwoPersonFullyNudeIntimate
        )
        val actionDetail = when (action) {
            ExitActionType.NEXT_REEL_SWIPE -> "Blurring first & swiping to next reel..."
            ExitActionType.SKIP_SCENE_FORWARD -> when (skipSeconds) {
                30 -> "Explicit 2-person nude scene — blurring & skipping +30s..."
                20 -> "Scene still active — blurring & skipping +20s..."
                else -> "Blurring first & skipping +10s..."
            }
            ExitActionType.PAUSE_AND_BACK -> "Blurring first & exiting video..."
        }

        // Step 1: BLUR FIRST immediately across full screen so nothing stays visible
        val (w, h) = currentDisplaySize()
        overlayManager?.showIntimateShieldOverlay(signals.reason, actionDetail)
        overlayManager?.updateBlurRegions(listOf(BoundingBox(0f, 0f, w.toFloat(), h.toFloat())), emptyList())

        serviceScope.launch(Dispatchers.Main) {
            try {
                // Keep shield drawn before navigation/skip gesture fires
                delay(240L)

                when (action) {
                    ExitActionType.NEXT_REEL_SWIPE -> {
                        consecutiveSkipsOnSameVideo++
                        performSwipeNextReel(w, h)
                        delay(780L)
                    }
                    ExitActionType.SKIP_SCENE_FORWARD -> {
                        consecutiveSkipsOnSameVideo++
                        performVariableForwardSkip(pkg, w, h, skipSeconds)
                        delay(if (skipSeconds >= 20) 1_350L else 1_150L)
                    }
                    ExitActionType.PAUSE_AND_BACK -> {
                        consecutiveSkipsOnSameVideo = 0
                        performPauseAndBack(signals.reason)
                        delay(650L)
                    }
                }
            } finally {
                overlayManager?.clearBlurRegions()
                overlayManager?.hideIntimateShieldOverlay()
                audioIntimateDetector?.resetWindow()
                trackedBoxes.clear()
                activeBlurBoxes = emptyList()
                lastScreenSignature = null
                staticClipEvaluated = false
                clipGeneration.incrementAndGet()
                lastClipScore = null
                lastClipScoredMs = 0L
                lastEvaluatedClipMs = 0L
                lastClipLaunchMs = 0L
                lastSceneSafety = null
                lastSceneSafetyMs = 0L
                lastAudioScoredMs = 0L
                consecutiveIntimateHits = 0
                consecutiveAudioHits = 0
                cleanFramesSinceSkip = 0
                try {
                    delay(250L)
                } finally {
                    lastIntimateActionMs = System.currentTimeMillis()
                    intimateActionInProgress.set(false)
                }
            }
        }
    }

    private fun currentDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }

    private fun inspectCurrentMediaHints(): Pair<Set<String>, Boolean> {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return emptySet<String>() to false
        val hints = mutableSetOf<String>()
        if (lastWindowClassName.isNotBlank()) hints.add(lastWindowClassName)
        val hasPlayer = booleanArrayOf(false)
        try {
            val urls = mutableListOf<String>()
            val searches = mutableListOf<String>()
            val lines = mutableListOf<String>()
            val sb = StringBuilder()
            val railCats = mutableSetOf<String>()
            collectNodeInfo(root, urls, searches, lines, sb, hints, hasPlayer, railCats, Rect(), depth = 0, visited = intArrayOf(0))
            if (railCats.size >= 3 && "post_comment_composer" !in hints) {
                hints.add("reel_right_action_stack")
            }
        } finally {
            @Suppress("DEPRECATION")
            try { root.recycle() } catch (_: Exception) {}
        }
        return hints to hasPlayer[0]
    }

    private fun performSwipeNextReel(w: Int, h: Int) {
        // Start above bottom Reel caption/audio bar and left of right-edge action rail so ViewPager2 swipes cleanly
        val x = w * 0.45f
        val path = Path().apply {
            moveTo(x, h * 0.72f)
            lineTo(x, h * 0.18f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 220L))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private suspend fun performVariableForwardSkip(pkg: String, w: Int, h: Int, skipSeconds: Int) {
        val deltaMs = skipSeconds * 1_000L

        // Tier 1: Exact MediaSession seekTo (+10s / +20s / +30s) when playback position is available
        val before = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, pkg)
        if (before != null && before.positionMs >= 0L) {
            val targetPos = before.positionMs + deltaMs
            val sought = SaveGazeMediaListenerService.seekActivePlaybackTo(this, pkg, targetPos)
            if (sought) {
                delay(350L)
                val after = SaveGazeMediaListenerService.getActivePlaybackSnapshot(this, pkg)
                if (after != null && after.positionMs >= before.positionMs + deltaMs / 2L) {
                    Log.i(TAG, "Exact MediaSession skip +${skipSeconds}s succeeded in $pkg")
                    return
                }
            }
        }

        // Tier 2: Accessible forward button click(s) matching requested skipSeconds
        val firstStepSec = tryClickForwardNodeStepSeconds()
        if (firstStepSec > 0) {
            val remainingClicks = ((skipSeconds - firstStepSec + firstStepSec - 1) / firstStepSec).coerceIn(0, 2)
            repeat(remainingClicks) {
                delay(160L)
                tryClickForwardNodeStepSeconds()
            }
            return
        }

        // Tier 3: Multi-tap right-side seek gesture (2 taps = +10s, 3 taps = +20s, 4 taps = +30s)
        performSkipSceneForward(w, h, skipSeconds)
        if (skipSeconds == 10 && before == null) {
            dispatchMediaFastForward()
        }
    }

    private fun tryClickForwardNodeStepSeconds(): Int {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return 0
        return try {
            findAndClickForwardStep(root, depth = 0)
        } finally {
            @Suppress("DEPRECATION")
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun findAndClickForwardStep(node: AccessibilityNodeInfo?, depth: Int): Int {
        if (node == null || depth > 14) return 0
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val combined = "$desc $text $viewId"
        val matchesForward = (desc.contains("forward") || desc.contains("skip forward") ||
            desc.contains("seek forward") || desc.contains("+10") || desc.contains("10s") ||
            desc.contains("10 seconds") || desc.contains("15 seconds") || desc.contains("30 seconds") ||
            text.contains("forward") || text.contains("+10") ||
            viewId.contains("fast_forward") || viewId.contains("ffwd") || viewId.contains("forward_10")) &&
            node.isClickable
        if (matchesForward) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return when {
                    combined.contains("30") -> 30
                    combined.contains("15") -> 15
                    else -> 10
                }
            }
        }
        for (i in 0 until minOf(node.childCount, 30)) {
            val child = node.getChild(i) ?: continue
            val hit = findAndClickForwardStep(child, depth + 1)
            @Suppress("DEPRECATION")
            try { child.recycle() } catch (_: Exception) {}
            if (hit > 0) return hit
        }
        return 0
    }

    private fun dispatchMediaFastForward() {
        try {
            val am = cachedAudioManager ?: (getSystemService(AUDIO_SERVICE) as AudioManager)
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        } catch (_: Exception) {
        }
    }

    private fun performSkipSceneForward(w: Int, h: Int, skipSeconds: Int = 10) {
        val tapX = w * 0.82f
        val tapY = h * 0.48f
        val totalTaps = (1 + (skipSeconds / 10)).coerceIn(2, 4)
        val builder = GestureDescription.Builder()
        // Crisp right-side multi-tap triggers +10s (2 taps), +20s (3 taps), +30s (4 taps) in YouTube, ExoPlayer, Nuvio, Stremio, VLC & web players
        for (i in 0 until totalTaps) {
            val p = Path().apply { moveTo(tapX, tapY) }
            builder.addStroke(GestureDescription.StrokeDescription(p, i * 95L, 25L))
        }
        dispatchGesture(builder.build(), null, null)
    }

    private fun performPauseAndBack(reason: String) {
        if (activeWindowPackage() == packageName) return
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                am.requestAudioFocus(req)
                am.abandonAudioFocusRequest(req)
            }
        } catch (_: Exception) {
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
        overlayManager?.showBlockBanner("Exited Intimate Scene", reason)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID,
            getString(R.string.service_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.accessibility_service_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun showPersistentNotification(paused: Boolean = false) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (paused) R.string.service_paused else R.string.service_running))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        getSystemService(NotificationManager::class.java).notify(Constants.NOTIFICATION_ID, notification)
        notificationShown = true
    }

    private fun updateNotification(paused: Boolean) {
        if (notificationShown) showPersistentNotification(paused = paused)
    }

    private fun cleanup() {
        instance = null
        isRunning = false
        scanJob?.cancel()
        scanJob = null
        financeVpnResumeJob?.cancel()
        financeVpnResumeJob = null
        financeRelaunchJob?.cancel()
        financeRelaunchJob = null
        lastFinanceRelaunchMsByPkg.clear()
        if (SaveGazeVpnService.isPausedForFinance()) {
            SaveGazeVpnService.resumeFromFinanceApp(applicationContext)
        }
        scanGeneration.incrementAndGet()
        trackedBoxes.clear()
        confirmedMaleRegions.clear()
        activeBlurBoxes = emptyList()
        lastScreenSignature = null
        inSocialMediaDetail = false
        socialBrowseStreak = 0
        lastIntimateHitMs = 0L
        fastPassDone = false
        settledTilePassDone = false
        staticCleanConfirmed = false
        windowShotFallbackUntilByPkg.clear()
        windowShotFailStreakByPkg.clear()
        notificationShown = false
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(Constants.NOTIFICATION_ID) }

        virtualDisplay?.release(); virtualDisplay = null
        imageReader?.close(); imageReader = null
        mediaProjection?.stop(); mediaProjection = null
        ScreenCastForegroundService.stop(this)
        handlerThread?.quitSafely(); handlerThread = null
        backgroundHandler = null

        overlayManager?.setOnVisibilityChangedListener(null)
        overlayManager?.destroy()
        overlayManager = null

        try { detector?.close() } catch (e: Exception) { Log.e(TAG, "Error closing NudeNet", e) }
        detector = null
        try { genderPersonDetector?.close() } catch (e: Exception) { Log.e(TAG, "Error closing GenderPersonDetector", e) }
        genderPersonDetector = null
        try { intimateSceneDetector?.close() } catch (e: Exception) { Log.e(TAG, "Error closing IntimateSceneDetector", e) }
        intimateSceneDetector = null
        try { audioIntimateDetector?.close() } catch (e: Exception) { Log.e(TAG, "Error closing AudioIntimateDetector", e) }
        audioIntimateDetector = null
        try { mobileClipDetector?.close() } catch (e: Exception) { Log.e(TAG, "Error closing MobileClipIntimateDetector", e) }
        mobileClipDetector = null

        serviceScope.cancel()
        publishHealth { ProtectionHealth() }
    }
}
