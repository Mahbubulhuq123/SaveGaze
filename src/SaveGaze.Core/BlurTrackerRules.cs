namespace SaveGaze.Core;

public sealed record ScreenChangeResult(bool IsStatic, bool IsSceneCut, float MatchRate);

public sealed class TrackedBoxState
{
    public BoundingBox Box { get; set; }
    public long LastSeenMs { get; set; }
    public BoundingBox? AssociatedFace { get; set; }
    public BoundingBox? AssociatedPerson { get; set; }

    public TrackedBoxState(
        BoundingBox box,
        long lastSeenMs,
        BoundingBox? associatedFace = null,
        BoundingBox? associatedPerson = null)
    {
        Box = box;
        LastSeenMs = lastSeenMs;
        AssociatedFace = associatedFace;
        AssociatedPerson = associatedPerson;
    }
}

/// <summary>
/// Pure temporal blur tracking, letterbox-aware scene-cut detection, collage zoom-crop selection,
/// and inline marquee/ticker scroll filtering (ported from SaveGaze Android v5.7-v5.11).
/// </summary>
public static class BlurTrackerRules
{
    public const long CleanStaticHoldMs = 350L;
    public const long CleanMovingHoldMs = 850L;
    public const long FallbackStaticHoldMs = 2400L;
    public const long FallbackMovingHoldMs = 1100L;

    public static ScreenChangeResult AnalyzeScreenChange(int[]? sig1, int[]? sig2)
    {
        if (sig1 == null || sig2 == null || sig1.Length != sig2.Length)
        {
            return new ScreenChangeResult(IsStatic: false, IsSceneCut: false, MatchRate: 0f);
        }

        int totalValid = 0;
        int totalMatches = 0;
        int activeValid = 0;
        int activeMatches = 0;

        for (int i = 0; i < sig1.Length; i++)
        {
            int c1 = sig1[i];
            int c2 = sig2[i];
            if (c1 == -1 || c2 == -1) continue;

            int r1 = (c1 >> 16) & 0xFF;
            int g1 = (c1 >> 8) & 0xFF;
            int b1 = c1 & 0xFF;
            int r2 = (c2 >> 16) & 0xFF;
            int g2 = (c2 >> 8) & 0xFF;
            int b2 = c2 & 0xFF;

            int diff = Math.Abs(r1 - r2) + Math.Abs(g1 - g2) + Math.Abs(b1 - b2);
            bool isMatch = diff < 18;
            totalValid++;
            if (isMatch) totalMatches++;

            // Exclude dark letterbox bars and dark-theme gallery chrome (max <= 26 in both frames)
            bool bothDarkChrome = Math.Max(r1, Math.Max(g1, b1)) <= 26 &&
                                  Math.Max(r2, Math.Max(g2, b2)) <= 26;
            if (!bothDarkChrome)
            {
                activeValid++;
                if (isMatch) activeMatches++;
            }
        }

        if (totalValid < 8)
        {
            return new ScreenChangeResult(IsStatic: true, IsSceneCut: false, MatchRate: 1f);
        }

        float rate = activeValid >= 12
            ? (float)activeMatches / activeValid
            : (float)totalMatches / totalValid;

        return new ScreenChangeResult(
            IsStatic: rate >= 0.92f,
            IsSceneCut: rate < 0.28f,
            MatchRate: rate);
    }

    public static bool MatchesTrackingFilter(PersonGenderBox pb, GenderFilter genderFilter)
    {
        if (genderFilter == GenderFilter.None) return false;
        bool genderMatch = genderFilter switch
        {
            GenderFilter.FemaleOnly => pb.Gender == PersonGender.Female,
            GenderFilter.MaleOnly => pb.Gender == PersonGender.Male,
            GenderFilter.Both => true,
            _ => false
        };
        return genderMatch && pb.Confidence >= 0.25f && pb.Confidence > pb.OppositeConfidence * 2.0f;
    }

    /// <summary>
    /// Selects up to 6 small-portrait collage regions for 320x320 zoom-crop NudeNet re-scanning
    /// (SaveGaze v5.7 / v5.11).
    /// </summary>
    public static List<BoundingBox> SelectCollageZoomRegions(
        IReadOnlyList<PersonGenderBox> personBoxes,
        IReadOnlyList<Detection> baseDetections,
        GenderFilter genderFilter,
        float frameW,
        float frameH)
    {
        if (genderFilter == GenderFilter.None || personBoxes.Count == 0 || frameW <= 0f || frameH <= 0f)
        {
            return [];
        }

        float maxW = frameW * 0.38f;
        float maxH = frameH * 0.28f;
        var nonFaceBase = baseDetections.Where(d => !d.Label.IsFace()).ToList();
        var baseFaces = baseDetections.Where(d => d.Label.IsFace()).ToList();

        return personBoxes
            .Where(pb =>
            {
                if (!MatchesTrackingFilter(pb, genderFilter)) return false;
                if (pb.Box.Width < 70f || pb.Box.Width > maxW || pb.Box.Height < 70f || pb.Box.Height > maxH) return false;
                if (nonFaceBase.Any(d =>
                    d.Box.CenterX >= pb.Box.X1 && d.Box.CenterX <= pb.Box.X2 &&
                    d.Box.CenterY >= pb.Box.Y1 && d.Box.CenterY <= pb.Box.Y2))
                {
                    return false;
                }
                bool hasOppositeFaceInside = baseFaces.Any(f =>
                    ((pb.Gender == PersonGender.Female && f.Label == NudeLabel.FaceMale) ||
                     (pb.Gender == PersonGender.Male && f.Label == NudeLabel.FaceFemale)) &&
                    f.Box.CenterX >= pb.Box.X1 && f.Box.CenterX <= pb.Box.X2 &&
                    f.Box.CenterY >= pb.Box.Y1 && f.Box.CenterY <= pb.Box.Y2);
                return !hasOppositeFaceInside;
            })
            .OrderByDescending(pb => pb.Confidence)
            .Take(6)
            .Select(pb =>
            {
                float padX = pb.Box.Width * 0.12f;
                float padY = pb.Box.Height * 0.12f;
                return new BoundingBox(
                    Math.Clamp(pb.Box.X1 - padX, 0f, frameW),
                    Math.Clamp(pb.Box.Y1 - padY, 0f, frameH),
                    Math.Clamp(pb.Box.X2 + padX, 0f, frameW),
                    Math.Clamp(pb.Box.Y2 + padY, 0f, frameH));
            })
            .Where(b => b.Width >= 64f && b.Height >= 64f)
            .ToList();
    }

    /// <summary>
    /// Returns true when a scroll event comes from a small inline ticker/marquee/progress control
    /// or micro-scroll (&lt;= 20px) that must NOT abort in-flight scans or clear blurs (SaveGaze v5.10).
    /// </summary>
    public static bool ShouldIgnoreInlineScroll(
        string className,
        int sourceHeightPx,
        int screenHeightPx,
        int scrollDeltaX,
        int scrollDeltaY,
        int fromIndex = -1,
        int toIndex = -1)
    {
        string cls = className ?? "";
        if (cls.Contains("SeekBar", StringComparison.OrdinalIgnoreCase) ||
            cls.Contains("ProgressBar", StringComparison.OrdinalIgnoreCase) ||
            cls.Contains("TextView", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        if (sourceHeightPx > 0 && screenHeightPx > 0 && sourceHeightPx < screenHeightPx * 0.22f)
        {
            return true;
        }

        bool isHorizontalStrip = cls.Contains("HorizontalScrollView", StringComparison.OrdinalIgnoreCase) &&
                                 Math.Abs(scrollDeltaY) <= 4;
        if (isHorizontalStrip) return true;

        bool isPageSwitch = cls.Contains("ViewPager", StringComparison.OrdinalIgnoreCase) ||
                            (fromIndex >= 0 && toIndex >= 0 && fromIndex != toIndex);
        if (!isPageSwitch && Math.Abs(scrollDeltaX) <= 20 && Math.Abs(scrollDeltaY) <= 20)
        {
            return true;
        }

        return false;
    }

    public static List<BoundingBox> UpdateTrackedBoxes(
        List<TrackedBoxState> trackedBoxes,
        IReadOnlyList<BoundingBox> candidates,
        IReadOnlyList<Detection> matchingFaces,
        IReadOnlyList<Detection> oppositeFaces,
        IReadOnlyList<PersonGenderBox> matchingPersons,
        float boundsLeft,
        float boundsTop,
        float boundsRight,
        float boundsBottom,
        long nowMs,
        bool isStaticScreen,
        bool isSceneCut,
        bool didScroll,
        bool isCleanCapture)
    {
        var confidentOpposite = oppositeFaces.Where(f => f.Confidence >= 0.55f).ToList();
        if (confidentOpposite.Count > 0)
        {
            trackedBoxes.RemoveAll(tracked => confidentOpposite.Any(opp =>
            {
                bool touchesFace = tracked.Box.Iou(opp.Box) > 0.08f;
                float bodyTop = opp.Box.Y1;
                float bodyBottom = opp.Box.Y2 + opp.Box.Height * 5.0f;
                float colLeft = opp.Box.CenterX - opp.Box.Width;
                float colRight = opp.Box.CenterX + opp.Box.Width;
                bool underOpp = tracked.Box.CenterY >= bodyTop && tracked.Box.CenterY <= bodyBottom &&
                    tracked.Box.CenterX >= colLeft && tracked.Box.CenterX <= colRight;
                bool closerSame = matchingFaces.Any(mf =>
                    MathF.Sqrt(MathF.Pow(mf.Box.CenterX - tracked.Box.CenterX, 2f) + MathF.Pow(Math.Max(0f, mf.Box.Y2 - tracked.Box.Y1), 2f)) <
                    MathF.Sqrt(MathF.Pow(opp.Box.CenterX - tracked.Box.CenterX, 2f) + MathF.Pow(Math.Max(0f, opp.Box.Y2 - tracked.Box.Y1), 2f)));
                return touchesFace || (!closerSame && underOpp);
            }));
        }

        long holdTime = isCleanCapture
            ? (isStaticScreen ? CleanStaticHoldMs : CleanMovingHoldMs)
            : (isStaticScreen ? FallbackStaticHoldMs : FallbackMovingHoldMs);

        if (candidates.Count == 0 && (didScroll || isSceneCut))
        {
            trackedBoxes.Clear();
            return [];
        }

        if (candidates.Count == 0 && matchingFaces.Count == 0 && matchingPersons.Count == 0)
        {
            if (!isCleanCapture && isStaticScreen && confidentOpposite.Count == 0 && trackedBoxes.Count > 0)
            {
                foreach (var t in trackedBoxes) t.LastSeenMs = nowMs;
                return trackedBoxes.Select(t => t.Box).ToList();
            }
            trackedBoxes.RemoveAll(t => nowMs - t.LastSeenMs > holdTime);
            return trackedBoxes.Select(t => t.Box).ToList();
        }

        var matched = new HashSet<int>();
        foreach (var cand in candidates)
        {
            int bestIdx = -1;
            float bestIou = 0f;
            for (int i = 0; i < trackedBoxes.Count; i++)
            {
                if (matched.Contains(i)) continue;
                var t = trackedBoxes[i];
                float iou = cand.Iou(t.Box);
                if (iou > 0.10f && iou > bestIou)
                {
                    bestIou = iou;
                    bestIdx = i;
                }
                else if (bestIou == 0f)
                {
                    float dx = MathF.Abs(cand.CenterX - t.Box.CenterX);
                    float dy = MathF.Abs(cand.CenterY - t.Box.CenterY);
                    if (dx < Math.Max(cand.Width, t.Box.Width) * 0.55f && dy < Math.Max(cand.Height, t.Box.Height) * 0.55f)
                    {
                        bestIdx = i;
                    }
                }
            }

            var clamped = new BoundingBox(
                Math.Clamp(cand.X1, boundsLeft, boundsRight),
                Math.Clamp(cand.Y1, boundsTop, boundsBottom),
                Math.Clamp(cand.X2, boundsLeft, boundsRight),
                Math.Clamp(cand.Y2, boundsTop, boundsBottom));

            BoundingBox? nearFace = matchingFaces
                .FirstOrDefault(f => MathF.Abs(f.Box.CenterX - clamped.CenterX) < Math.Max(clamped.Width, f.Box.Width * 1.8f) &&
                                     f.Box.Y2 <= clamped.Y2 + 40f)?.Box;
            BoundingBox? nearPerson = matchingPersons
                .Where(p => p.Box.Iou(clamped) > 0.12f)
                .OrderByDescending(p => p.Box.Iou(clamped))
                .FirstOrDefault()?.Box;

            if (bestIdx >= 0)
            {
                matched.Add(bestIdx);
                var t = trackedBoxes[bestIdx];
                t.LastSeenMs = nowMs;
                if (nearFace != null) t.AssociatedFace = nearFace;
                if (nearPerson != null) t.AssociatedPerson = nearPerson;
                float deadband = isStaticScreen ? 12f : 6f;
                bool withinDeadband =
                    MathF.Abs(clamped.X1 - t.Box.X1) <= deadband &&
                    MathF.Abs(clamped.Y1 - t.Box.Y1) <= deadband &&
                    MathF.Abs(clamped.X2 - t.Box.X2) <= deadband &&
                    MathF.Abs(clamped.Y2 - t.Box.Y2) <= deadband;
                bool overlapsTracked = bestIou > 0.05f || clamped.Iou(t.Box) > 0.05f;
                bool isOccludedShrink = !isSceneCut && !didScroll && overlapsTracked &&
                    (clamped.Width < t.Box.Width * 0.85f || clamped.Height < t.Box.Height * 0.85f);
                if (!withinDeadband && !isOccludedShrink)
                {
                    float alpha = isStaticScreen ? 0.45f : (isSceneCut || didScroll || bestIou < 0.35f) ? 1.0f : 0.85f;
                    float cx = t.Box.CenterX * (1f - alpha) + clamped.CenterX * alpha;
                    float cy = t.Box.CenterY * (1f - alpha) + clamped.CenterY * alpha;
                    float w = t.Box.Width * (1f - alpha) + clamped.Width * alpha;
                    float h = t.Box.Height * (1f - alpha) + clamped.Height * alpha;
                    t.Box = new BoundingBox(
                        Math.Clamp(cx - w * 0.5f, boundsLeft, boundsRight),
                        Math.Clamp(cy - h * 0.5f, boundsTop, boundsBottom),
                        Math.Clamp(cx + w * 0.5f, boundsLeft, boundsRight),
                        Math.Clamp(cy + h * 0.5f, boundsTop, boundsBottom));
                }
            }
            else
            {
                trackedBoxes.Add(new TrackedBoxState(clamped, nowMs, nearFace, nearPerson));
                matched.Add(trackedBoxes.Count - 1);
            }
        }

        // On scroll or scene cut, drop all unmatched old boxes immediately so gallery swipes never stick
        if (didScroll || isSceneCut)
        {
            var kept = new List<TrackedBoxState>(matched.Count);
            for (int i = 0; i < trackedBoxes.Count; i++)
            {
                if (matched.Contains(i)) kept.Add(trackedBoxes[i]);
            }
            trackedBoxes.Clear();
            trackedBoxes.AddRange(kept);
            return trackedBoxes.Select(t => t.Box).ToList();
        }

        // For clean capture on a static screen, never refresh anchors on unmatched boxes:
        // stale boxes expire after CleanStaticHoldMs (350ms).
        if (!isStaticScreen || !isCleanCapture)
        {
            for (int i = 0; i < trackedBoxes.Count; i++)
            {
                if (matched.Contains(i)) continue;
                var t = trackedBoxes[i];
                if (!isCleanCapture && isStaticScreen && confidentOpposite.Count == 0)
                {
                    t.LastSeenMs = nowMs;
                }
                else if (!isStaticScreen && t.AssociatedFace is { } af)
                {
                    var bestFace = matchingFaces
                        .Where(f => MathF.Abs(f.Box.CenterX - af.CenterX) <= Math.Max(af.Width, f.Box.Width) * 1.25f &&
                                    MathF.Abs(f.Box.CenterY - af.CenterY) <= Math.Max(af.Height, f.Box.Height) * 1.25f)
                        .OrderBy(f => MathF.Pow(f.Box.CenterX - af.CenterX, 2f) + MathF.Pow(f.Box.CenterY - af.CenterY, 2f))
                        .FirstOrDefault();
                    if (bestFace != null)
                    {
                        float dx = bestFace.Box.CenterX - af.CenterX;
                        float dy = bestFace.Box.CenterY - af.CenterY;
                        float w = t.Box.Width, h = t.Box.Height;
                        float nx = Math.Clamp(t.Box.X1 + dx, boundsLeft, Math.Max(boundsLeft, boundsRight - w));
                        float ny = Math.Clamp(t.Box.Y1 + dy, boundsTop, Math.Max(boundsTop, boundsBottom - h));
                        t.Box = new BoundingBox(nx, ny, Math.Min(boundsRight, nx + w), Math.Min(boundsBottom, ny + h));
                        t.AssociatedFace = bestFace.Box;
                        t.LastSeenMs = nowMs;
                        continue;
                    }
                }
                else if (!isStaticScreen && t.AssociatedPerson is { } ap)
                {
                    var bestPerson = matchingPersons
                        .Where(p => p.Box.Iou(ap) > 0.25f)
                        .OrderByDescending(p => p.Box.Iou(ap))
                        .FirstOrDefault();
                    if (bestPerson != null)
                    {
                        float dx = bestPerson.Box.CenterX - ap.CenterX;
                        float dy = bestPerson.Box.CenterY - ap.CenterY;
                        float w = t.Box.Width, h = t.Box.Height;
                        float nx = Math.Clamp(t.Box.X1 + dx, boundsLeft, Math.Max(boundsLeft, boundsRight - w));
                        float ny = Math.Clamp(t.Box.Y1 + dy, boundsTop, Math.Max(boundsTop, boundsBottom - h));
                        t.Box = new BoundingBox(nx, ny, Math.Min(boundsRight, nx + w), Math.Min(boundsBottom, ny + h));
                        t.AssociatedPerson = bestPerson.Box;
                        t.LastSeenMs = nowMs;
                    }
                }
            }
        }

        trackedBoxes.RemoveAll(t => nowMs - t.LastSeenMs > holdTime);
        return trackedBoxes.Select(t => t.Box).ToList();
    }
}
