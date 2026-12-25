namespace SaveGaze.Core;

public static class NudeNetFilterEngine
{
    public const int ModelWidth = 320;
    public const int ModelHeight = 320;
    public const int NumClasses = 18;
    public const int NumPredictions = 2100;

    private enum ClusterGender
    {
        Female,
        Male,
        Unknown
    }

    private sealed class PersonCluster
    {
        public List<PersonGenderBox> PersonBoxes { get; } = [];
        public List<Detection> Faces { get; } = [];
        public List<Detection> IntimateDetections { get; } = [];

        public IEnumerable<BoundingBox> AllBoxes =>
            PersonBoxes.Select(p => p.Box)
                .Concat(Faces.Select(f => f.Box))
                .Concat(IntimateDetections.Select(d => d.Box));

        public float MinX => AllBoxes.Any() ? AllBoxes.Min(b => b.X1) : 0f;
        public float MaxX => AllBoxes.Any() ? AllBoxes.Max(b => b.X2) : 0f;
        public float MinY => AllBoxes.Any() ? AllBoxes.Min(b => b.Y1) : 0f;
        public float MaxY => AllBoxes.Any() ? AllBoxes.Max(b => b.Y2) : 0f;
        public float Width => AllBoxes.Any() ? Math.Max(MaxX - MinX, 1f) : 1f;
        public float Height => AllBoxes.Any() ? Math.Max(MaxY - MinY, 1f) : 1f;
        public float CenterX => AllBoxes.Any() ? AllBoxes.Average(b => b.CenterX) : 0f;

        public PersonGenderBox? PrimaryPersonBox =>
            PersonBoxes.Where(p => !p.FromCroppedTile && p.Confidence >= 0.24f).MaxBy(p => p.Confidence)
            ?? (PersonBoxes.Count == 0 ? null : PersonBoxes.MaxBy(p => p.Confidence));

        public ClusterGender InferGender()
        {
            bool hasFemaleFace = Faces.Any(f => f.Label == NudeLabel.FaceFemale);
            bool hasMaleFace = Faces.Any(f => f.Label == NudeLabel.FaceMale);
            float maxMaleFaceConf = Faces
                .Where(f => f.Label == NudeLabel.FaceMale)
                .Select(f => f.Confidence)
                .DefaultIfEmpty(0f)
                .Max();

            bool hasStrongFemaleGen = IntimateDetections.Any(d =>
                d.Label == NudeLabel.FemaleGenitaliaExposed && d.Confidence >= 0.42f);
            bool hasBareFemaleBreast = IntimateDetections.Any(d =>
                d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.40f);
            float maleBreastThresh = hasFemaleFace ? 0.28f : 0.24f;
            bool hasMaleAnatomy = IntimateDetections.Any(d =>
                d.Label == NudeLabel.MaleGenitaliaExposed ||
                (d.Label == NudeLabel.MaleBreastExposed && d.Confidence >= maleBreastThresh));

            var femaleBreastCovered = IntimateDetections.Where(d => d.Label == NudeLabel.FemaleBreastCovered).ToList();
            float maxBreastCov = femaleBreastCovered.Count > 0 ? femaleBreastCovered.Max(d => d.Confidence) : 0f;
            float maxGenCov = IntimateDetections
                .Where(d => d.Label == NudeLabel.FemaleGenitaliaCovered)
                .Select(d => d.Confidence)
                .DefaultIfEmpty(0f)
                .Max();
            float maxBelly = IntimateDetections
                .Where(d => d.Label == NudeLabel.BellyExposed)
                .Select(d => d.Confidence)
                .DefaultIfEmpty(0f)
                .Max();
            bool hasBikiniLowerOrBelly = maxBelly >= 0.40f || maxGenCov >= 0.45f;
            bool hasStrongFemaleSwimwear = !hasMaleAnatomy && (
                (maxBreastCov >= 0.60f && hasBikiniLowerOrBelly) ||
                (maxGenCov >= 0.55f && maxBreastCov >= 0.40f) ||
                (femaleBreastCovered.Count >= 2 && maxBreastCov >= 0.55f && hasBikiniLowerOrBelly));
            bool hasDualCoveredBreasts = !hasMaleAnatomy && femaleBreastCovered.Count >= 2 && maxBreastCov >= 0.55f;
            bool hasFullFemaleBikiniTrio = !hasMaleAnatomy &&
                femaleBreastCovered.Count >= 2 &&
                ((maxBreastCov >= 0.60f && maxBelly >= 0.50f && maxGenCov >= 0.28f) ||
                 (maxBreastCov >= 0.70f && maxBelly >= 0.55f));

            if (hasMaleAnatomy && !hasStrongFemaleGen) return ClusterGender.Male;
            if (hasStrongFemaleGen && !hasMaleAnatomy) return ClusterGender.Female;

            var rawBestPerson = PrimaryPersonBox;
            var bestPerson = rawBestPerson != null &&
                !(rawBestPerson.FromCroppedTile && rawBestPerson.Box.Height < rawBestPerson.Box.Width * 0.55f)
                ? rawBestPerson
                : null;
            if (bestPerson != null && bestPerson.Confidence >= 0.24f)
            {
                float margin = bestPerson.Confidence - bestPerson.OppositeConfidence;
                bool isCloseTie = bestPerson.OppositeConfidence > 0f && margin < 0.14f && bestPerson.Confidence < 0.48f;
                if (bestPerson.Gender == PersonGender.Male)
                {
                    bool contradictedByFemale =
                        (hasBareFemaleBreast && !hasMaleFace && (isCloseTie || bestPerson.Confidence < 0.48f)) ||
                        (hasFemaleFace && !hasMaleFace && (
                            isCloseTie ||
                            (((bestPerson.FromCroppedTile && bestPerson.Confidence < 0.65f) || bestPerson.Confidence < 0.45f) &&
                             (bestPerson.OppositeConfidence >= 0.08f || hasBareFemaleBreast || hasStrongFemaleSwimwear || maxBreastCov >= 0.40f)))) ||
                        (hasStrongFemaleSwimwear && (!hasMaleFace || hasFemaleFace)) ||
                        (hasDualCoveredBreasts && !hasMaleFace && (isCloseTie || bestPerson.Confidence < 0.70f || bestPerson.FromCroppedTile)) ||
                        (hasFullFemaleBikiniTrio && bestPerson.Confidence < 0.65f);
                    if (!contradictedByFemale) return ClusterGender.Male;
                }
                else
                {
                    bool hasAnyClearMalePerson = PersonBoxes.Any(p =>
                        p.Gender == PersonGender.Male && p.Confidence >= 0.28f && p.OppositeConfidence < 0.08f);
                    if (hasMaleFace && !hasFemaleFace && !hasStrongFemaleGen && !hasFullFemaleBikiniTrio && (
                        hasAnyClearMalePerson ||
                        (!hasStrongFemaleSwimwear && !hasBareFemaleBreast && (
                            isCloseTie ||
                            bestPerson.Confidence < 0.78f ||
                            bestPerson.FromCroppedTile ||
                            (maxMaleFaceConf >= 0.25f && bestPerson.Confidence < 0.90f)))))
                    {
                        return ClusterGender.Male;
                    }
                    bool weakUnverifiedFemale = Faces.Count == 0 && !hasBareFemaleBreast && !hasStrongFemaleGen && !hasStrongFemaleSwimwear &&
                        (bestPerson.Confidence < 0.38f || (bestPerson.OppositeConfidence > 0f && margin < 0.14f));
                    if (!weakUnverifiedFemale && !(bestPerson.OppositeConfidence > 0f && margin < 0.06f && bestPerson.Confidence < 0.45f))
                    {
                        return ClusterGender.Female;
                    }
                }
            }

            if (hasFullFemaleBikiniTrio) return ClusterGender.Female;
            if (hasMaleFace && !hasFemaleFace) return ClusterGender.Male;
            if (hasFemaleFace && !hasMaleFace) return ClusterGender.Female;

            if ((hasBareFemaleBreast || hasStrongFemaleSwimwear) && !hasMaleAnatomy && !hasMaleFace)
            {
                return ClusterGender.Female;
            }

            bool hasFemaleCovered = IntimateDetections.Any(d =>
                d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleGenitaliaCovered);
            if (hasFemaleCovered && !hasMaleFace && !hasMaleAnatomy)
            {
                return Faces.Count == 0 && PersonBoxes.Count == 0
                    ? ClusterGender.Unknown
                    : ClusterGender.Female;
            }

            return ClusterGender.Unknown;
        }
    }

    private static readonly HashSet<NudeLabel> NsfwLabels =
    [
        NudeLabel.FemaleBreastExposed,
        NudeLabel.FemaleGenitaliaExposed,
        NudeLabel.MaleGenitaliaExposed,
        NudeLabel.MaleBreastExposed,
        NudeLabel.ButtocksExposed,
        NudeLabel.AnusExposed,
        NudeLabel.FemaleBreastCovered,
        NudeLabel.FemaleGenitaliaCovered,
        NudeLabel.ButtocksCovered,
        NudeLabel.AnusCovered,
        NudeLabel.BellyExposed,
        NudeLabel.ArmpitsExposed,
        NudeLabel.FeetExposed
    ];

    public static List<Detection> PostProcess(
        float[][] output,
        float tileWidth,
        float tileHeight,
        float offsetX = 0f,
        float offsetY = 0f,
        float confidenceThreshold = 0.25f) =>
        PostProcessScaled(output, tileWidth / ModelWidth, tileHeight / ModelHeight, offsetX, offsetY, confidenceThreshold);

    public static List<Detection> PostProcessScaled(
        float[][] output,
        float scaleX,
        float scaleY,
        float offsetX = 0f,
        float offsetY = 0f,
        float confidenceThreshold = 0.25f)
    {
        var candidates = new List<Detection>();

        for (int i = 0; i < NumPredictions; i++)
        {
            float cx = output[0][i];
            float cy = output[1][i];
            float w = output[2][i];
            float h = output[3][i];

            int bestClassIdx = 0;
            float bestClassScore = output[4][i];
            for (int c = 1; c < NumClasses; c++)
            {
                float score = output[4 + c][i];
                if (score > bestClassScore)
                {
                    bestClassScore = score;
                    bestClassIdx = c;
                }
            }

            float femaleFaceScore = output[4 + (int)NudeLabel.FaceFemale][i];
            float maleFaceScore = output[4 + (int)NudeLabel.FaceMale][i];
            if (bestClassIdx == (int)NudeLabel.FaceFemale &&
                maleFaceScore >= femaleFaceScore * 0.92f &&
                maleFaceScore >= 0.30f)
            {
                bestClassIdx = (int)NudeLabel.FaceMale;
                bestClassScore = maleFaceScore;
            }

            var labelOpt = NudeLabelExtensions.FromIndex(bestClassIdx);
            if (labelOpt is null) continue;
            var label = labelOpt.Value;

            float minThreshold = label switch
            {
                NudeLabel.FaceFemale => 0.18f,
                NudeLabel.FaceMale => maleFaceScore >= femaleFaceScore * 1.5f ? 0.15f : 0.18f,
                NudeLabel.FemaleBreastExposed or NudeLabel.FemaleGenitaliaExposed => Math.Min(confidenceThreshold, 0.16f),
                NudeLabel.ButtocksExposed or NudeLabel.AnusExposed => Math.Min(confidenceThreshold, 0.18f),
                NudeLabel.FeetExposed => Math.Min(confidenceThreshold, 0.16f),
                NudeLabel.ArmpitsExposed => Math.Min(confidenceThreshold, 0.20f),
                NudeLabel.BellyExposed => Math.Max(confidenceThreshold, 0.26f),
                NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed => Math.Min(confidenceThreshold, 0.18f),
                NudeLabel.FemaleGenitaliaCovered or NudeLabel.ButtocksCovered => Math.Min(confidenceThreshold, 0.24f),
                NudeLabel.FemaleBreastCovered => Math.Min(confidenceThreshold, 0.24f),
                _ => confidenceThreshold
            };
            if (bestClassScore < minThreshold) continue;

            var (padW, padH) = GetLabelPadding(label, w, h);
            var box = new BoundingBox(
                X1: Math.Max(0f, (cx - w * 0.5f - padW) * scaleX + offsetX),
                Y1: Math.Max(0f, (cy - h * 0.5f - padH) * scaleY + offsetY),
                X2: Math.Max(0f, (cx + w * 0.5f + padW) * scaleX + offsetX),
                Y2: Math.Max(0f, (cy + h * 0.5f + padH) * scaleY + offsetY)
            );
            if (box.Width > 4f && box.Height > 4f)
            {
                candidates.Add(new Detection(label, bestClassScore, box));
            }
        }

        return candidates;
    }

    public static List<Detection> Nms(IReadOnlyList<Detection> detections, float iouThreshold = 0.45f)
    {
        if (detections.Count == 0) return [];
        var perClass = new List<Detection>();
        foreach (var group in detections.GroupBy(d => d.Label))
        {
            var sorted = group.OrderByDescending(d => d.Confidence).ToList();
            while (sorted.Count > 0)
            {
                var best = sorted[0];
                sorted.RemoveAt(0);
                perClass.Add(best);
                sorted.RemoveAll(other =>
                {
                    if (best.Box.Iou(other.Box) > iouThreshold) return true;
                    if (best.Label.IsFace())
                    {
                        float bestArea = Math.Max(1f, best.Box.Width * best.Box.Height);
                        float otherArea = Math.Max(1f, other.Box.Width * other.Box.Height);
                        if (otherArea <= bestArea * 1.6f)
                        {
                            float ix = Math.Max(0f, Math.Min(best.Box.X2, other.Box.X2) - Math.Max(best.Box.X1, other.Box.X1));
                            float iy = Math.Max(0f, Math.Min(best.Box.Y2, other.Box.Y2) - Math.Max(best.Box.Y1, other.Box.Y1));
                            float minArea = Math.Max(1f, Math.Min(bestArea, otherArea));
                            if ((ix * iy) / minArea >= 0.65f) return true;
                        }
                    }
                    return false;
                });
            }
        }
        var faces = SuppressOverlappingOppositeFaces(
            SuppressContainedSameGenderFaces(perClass.Where(d => d.Label.IsFace()).ToList()));
        var nonFaces = perClass.Where(d => !d.Label.IsFace());
        faces.AddRange(nonFaces);
        return faces;
    }

    public static List<Detection> SuppressContainedSameGenderFaces(IReadOnlyList<Detection> faces)
    {
        if (faces.Count <= 1) return faces.ToList();
        var sorted = faces.OrderByDescending(f => f.Confidence).ToList();
        var kept = new List<Detection>(sorted.Count);
        foreach (var cand in sorted)
        {
            int overlapIdx = kept.FindIndex(ex =>
            {
                if (ex.Label != cand.Label) return false;
                var a = ex.Box;
                var b = cand.Box;
                float ix = Math.Max(0f, Math.Min(a.X2, b.X2) - Math.Max(a.X1, b.X1));
                float iy = Math.Max(0f, Math.Min(a.Y2, b.Y2) - Math.Max(a.Y1, b.Y1));
                float minArea = Math.Max(1f, Math.Min(a.Width * a.Height, b.Width * b.Height));
                return (ix * iy) / minArea >= 0.65f;
            });
            if (overlapIdx < 0)
            {
                kept.Add(cand);
            }
            else
            {
                var ex = kept[overlapIdx];
                float exArea = ex.Box.Width * ex.Box.Height;
                float candArea = cand.Box.Width * cand.Box.Height;
                if (candArea > exArea * 1.6f && cand.Confidence >= ex.Confidence * 0.80f)
                {
                    kept[overlapIdx] = cand;
                }
            }
        }
        return kept;
    }

    public static List<Detection> SuppressOverlappingOppositeFaces(IReadOnlyList<Detection> faces)
    {
        if (faces.Count <= 1) return faces.ToList();
        var sorted = faces.OrderByDescending(f => f.Confidence).ToList();
        var kept = new List<Detection>(sorted.Count);
        foreach (var cand in sorted)
        {
            int overlapIdx = kept.FindIndex(existing =>
            {
                var a = existing.Box;
                var b = cand.Box;
                if (a.Iou(b) > 0.40f) return true;
                float ix = Math.Max(0f, Math.Min(a.X2, b.X2) - Math.Max(a.X1, b.X1));
                float iy = Math.Max(0f, Math.Min(a.Y2, b.Y2) - Math.Max(a.Y1, b.Y1));
                float minArea = Math.Max(1f, Math.Min(a.Width * a.Height, b.Width * b.Height));
                float minDim = Math.Max(1f, Math.Min(Math.Max(a.Width, a.Height), Math.Max(b.Width, b.Height)));
                float dist = MathF.Sqrt(MathF.Pow(a.CenterX - b.CenterX, 2f) + MathF.Pow(a.CenterY - b.CenterY, 2f));
                return (ix * iy) / minArea > 0.65f && dist < minDim * 0.45f;
            });
            if (overlapIdx < 0)
            {
                kept.Add(cand);
            }
            else
            {
                var existing = kept[overlapIdx];
                if (existing.Label == NudeLabel.FaceFemale &&
                    cand.Label == NudeLabel.FaceMale &&
                    cand.Confidence >= existing.Confidence * 0.92f &&
                    cand.Confidence >= 0.30f)
                {
                    kept[overlapIdx] = cand;
                }
            }
        }
        return kept;
    }

    public static bool IsTileSeamClipped(
        BoundingBox box,
        int tileX,
        int tileY,
        int tileW,
        int tileH,
        int fullW,
        int fullH,
        int overlapMinX = 0,
        int overlapMaxX = -1,
        int overlapMinY = 0,
        int overlapMaxY = -1,
        float marginPx = 14f)
    {
        int effMaxX = overlapMaxX < 0 ? fullW : overlapMaxX;
        int effMaxY = overlapMaxY < 0 ? fullH : overlapMaxY;
        if (tileY == 0 && tileH < fullH)
        {
            if (box.Y2 >= tileH - marginPx && box.Y1 >= overlapMinY + marginPx) return true;
        }
        if (tileY > 0 && tileY + tileH <= fullH)
        {
            if (box.Y1 <= tileY + marginPx && box.Y2 <= effMaxY - marginPx) return true;
        }
        if (tileX == 0 && tileW < fullW)
        {
            if (box.X2 >= tileW - marginPx && box.X1 >= overlapMinX + marginPx) return true;
        }
        if (tileX > 0 && tileX + tileW <= fullW)
        {
            if (box.X1 <= tileX + marginPx && box.X2 <= effMaxX - marginPx) return true;
        }
        return false;
    }

    private static (float PadW, float PadH) GetLabelPadding(NudeLabel label, float w, float h) => label switch
    {
        NudeLabel.FemaleBreastCovered or NudeLabel.FemaleBreastExposed => (w * 0.25f, h * 0.30f),
        NudeLabel.FemaleGenitaliaCovered or NudeLabel.FemaleGenitaliaExposed => (w * 0.20f, h * 0.22f),
        NudeLabel.BellyExposed => (w * 0.35f, h * 0.35f),
        NudeLabel.ButtocksCovered or NudeLabel.ButtocksExposed => (w * 0.18f, h * 0.20f),
        NudeLabel.ArmpitsExposed => (w * 0.30f, h * 0.30f),
        NudeLabel.FeetExposed => (w * 0.20f, h * 0.25f),
        NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed => (w * 0.10f, h * 0.12f),
        NudeLabel.AnusCovered or NudeLabel.AnusExposed => (w * 0.10f, h * 0.10f),
        NudeLabel.FaceFemale or NudeLabel.FaceMale => (0f, 0f),
        _ => (w * 0.10f, h * 0.10f)
    };

    private static BoundingBox PadFaceBox(BoundingBox box)
    {
        float w = box.Width;
        float h = box.Height;
        return new BoundingBox(
            Math.Max(0f, box.X1 - w * 0.18f),
            Math.Max(0f, box.Y1 - h * 0.24f),
            box.X2 + w * 0.18f,
            box.Y2 + h * 0.14f
        );
    }

    private static BoundingBox EstimateHeadBoxFromPerson(BoundingBox person)
    {
        float pw = person.Width;
        float ph = person.Height;
        float insetX = pw * 0.10f;
        float headBottom = ph <= pw * 1.45f
            ? person.Y1 + ph * 0.72f
            : person.Y1 + Math.Min(ph * 0.36f, pw * 0.90f);
        return new BoundingBox(
            Math.Max(0f, person.X1 + insetX),
            Math.Max(0f, person.Y1 - ph * 0.04f),
            Math.Max(person.X1 + 8f, person.X2 - insetX),
            Math.Max(person.Y1 + 12f, headBottom)
        );
    }

    public static FilteredDetections FilterDetectionsPure(
        IReadOnlyList<Detection> detections,
        IReadOnlyList<PersonGenderBox>? personDetections = null,
        GenderFilter genderFilter = GenderFilter.Both,
        bool blurFaces = false,
        ISkinImageSampler? frame = null,
        bool isStandaloneWebImage = false)
    {
        if (genderFilter == GenderFilter.None)
        {
            return new FilteredDetections([], [], false, [], [], []);
        }

        personDetections ??= [];
        var rawFaces = SuppressOverlappingOppositeFaces(
            SuppressContainedSameGenderFaces(detections.Where(d => d.Label.IsFace()).ToList()));
        var allFaces = frame != null
            ? rawFaces.Select(f =>
                f.Label == NudeLabel.FaceFemale && frame.HasLikelyMaleFacialHair(f.Box, f.Confidence)
                    ? f with { Label = NudeLabel.FaceMale }
                    : f).ToList()
            : rawFaces;

        var rawNsfwParts = detections.Where(det =>
            NsfwLabels.Contains(det.Label) &&
            allFaces.All(face => det.Box.Iou(face.Box) <= 0.35f)).ToList();

        var validNsfwParts = frame != null
            ? rawNsfwParts.Where(det =>
            {
                bool nearFace = allFaces.Any(f =>
                    MathF.Abs(f.Box.CenterX - det.Box.CenterX) < Math.Max(f.Box.Width * 2.5f, det.Box.Width * 1.5f));
                var expandedContextBox = new BoundingBox(
                    Math.Max(0f, det.Box.X1 - det.Box.Width * 0.25f),
                    Math.Max(0f, det.Box.Y1 - det.Box.Height * 0.25f),
                    det.Box.X2 + det.Box.Width * 0.25f,
                    det.Box.Y2 + det.Box.Height * 0.25f);
                return det.Label switch
                {
                    NudeLabel.FemaleBreastCovered =>
                        (det.Confidence >= 0.50f && frame.HasHumanSkin(expandedContextBox, 0.06f, nearFace)) ||
                        (det.Confidence >= 0.30f && frame.GetSkinFraction(det.Box) >= 0.14f),
                    NudeLabel.MaleBreastExposed => frame.GetSkinFraction(det.Box) >= 0.10f,
                    NudeLabel.ArmpitsExposed =>
                        det.Confidence >= 0.38f && frame.GetSkinFraction(det.Box) >= 0.18f,
                    NudeLabel.BellyExposed =>
                        det.Confidence >= 0.28f && frame.GetSkinFraction(det.Box) >= 0.16f,
                    NudeLabel.ButtocksCovered or NudeLabel.FemaleGenitaliaCovered or NudeLabel.AnusCovered =>
                        (det.Confidence >= 0.50f && frame.HasHumanSkin(expandedContextBox, 0.06f, nearFace)) ||
                        (det.Confidence >= 0.34f && frame.GetSkinFraction(expandedContextBox) >= 0.10f),
                    _ => true
                };
            }).ToList()
            : rawNsfwParts;

        // 1. Seed PersonClusters with fast PordaV4x3 person boxes
        var clusters = new List<PersonCluster>();
        foreach (var person in personDetections.OrderByDescending(p => p.Confidence))
        {
            var overlapping = clusters.FirstOrDefault(c => c.PersonBoxes.Any(pb =>
            {
                float minW = Math.Min(person.Box.Width, pb.Box.Width);
                bool closeCenter = MathF.Abs(person.Box.CenterX - pb.Box.CenterX) <= minW * 0.40f;
                bool inside = person.Box.CenterX >= pb.Box.X1 && person.Box.CenterX <= pb.Box.X2 &&
                    person.Box.CenterY >= pb.Box.Y1 && person.Box.CenterY <= pb.Box.Y2 &&
                    pb.Confidence >= person.Confidence * 1.20f && closeCenter;
                return person.Box.Iou(pb.Box) > 0.35f || inside;
            }));
            if (overlapping != null)
            {
                overlapping.PersonBoxes.Add(person);
            }
            else
            {
                var nc = new PersonCluster();
                nc.PersonBoxes.Add(person);
                clusters.Add(nc);
            }
        }

        // 2. Attach NudeNet faces to nearest matching person box (preferring strict X containment, never mixing distinct opposite faces)
        foreach (var face in allFaces)
        {
            var candidates = clusters.Where(c =>
                c.Faces.All(f => !(f.Label != face.Label && f.Box.Iou(face.Box) < 0.20f)) &&
                c.PersonBoxes.Any(pb =>
                {
                    bool insideX = face.Box.CenterX >= pb.Box.X1 - pb.Box.Width * 0.15f &&
                                   face.Box.CenterX <= pb.Box.X2 + pb.Box.Width * 0.15f;
                    bool insideTop = face.Box.CenterY >= pb.Box.Y1 - pb.Box.Height * 0.15f &&
                                     face.Box.CenterY <= pb.Box.Y2;
                    return face.Box.Iou(pb.Box) > 0.05f || (insideX && insideTop);
                })).ToList();
            var strictX = candidates.Where(c => c.PersonBoxes.Any(pb =>
                face.Box.CenterX >= pb.Box.X1 && face.Box.CenterX <= pb.Box.X2)).ToList();
            var matching = (strictX.Count > 0 ? strictX : candidates)
                .MinBy(c => c.PersonBoxes.Min(pb =>
                    MathF.Abs(face.Box.CenterX - pb.Box.CenterX) + MathF.Abs(face.Box.Y1 - pb.Box.Y1) * 0.35f));

            if (matching != null)
            {
                matching.Faces.Add(face);
            }
            else
            {
                var nc = new PersonCluster();
                nc.Faces.Add(face);
                clusters.Add(nc);
            }
        }

        // 2.5 Merge head-only clusters (with face) into a headless torso person box directly below the chin
        var mergedHeads = new HashSet<PersonCluster>();
        foreach (var head in clusters)
        {
            if (mergedHeads.Contains(head) || head.Faces.Count == 0) continue;
            bool isHeadOnly = head.PersonBoxes.Count == 0 ||
                head.PersonBoxes.All(p => p.Box.Height <= p.Box.Width * 1.55f);
            if (!isHeadOnly) continue;
            var face = head.Faces.MinBy(f => f.Box.Y1);
            if (face == null) continue;

            var targetBody = clusters
                .Where(body => body != head && !mergedHeads.Contains(body) && body.Faces.Count == 0 && body.PersonBoxes.Count > 0)
                .Where(body =>
                {
                    bool horizAligned = face.Box.CenterX >= body.MinX - body.Width * 0.15f &&
                                        face.Box.CenterX <= body.MaxX + body.Width * 0.15f;
                    float vertGap = body.MinY - face.Box.Y2;
                    return horizAligned && vertGap >= -face.Box.Height * 0.60f && vertGap <= face.Box.Height * 0.90f;
                })
                .MinBy(body => MathF.Abs(face.Box.CenterX - body.CenterX) + MathF.Abs(body.MinY - face.Box.Y2));

            if (targetBody != null)
            {
                targetBody.PersonBoxes.AddRange(head.PersonBoxes);
                targetBody.Faces.AddRange(head.Faces);
                mergedHeads.Add(head);
            }
        }
        if (mergedHeads.Count > 0)
        {
            clusters.RemoveAll(mergedHeads.Contains);
        }

        // 3. Assign intimate body parts (explicit male anatomy first so clusterHasMaleAnat populates before female pec checks)
        var orderedParts = validNsfwParts.OrderBy(d =>
            d.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed ? 0 : 1);
        foreach (var det in orderedParts)
        {
            var box = det.Box;
            PersonCluster? bestCluster = null;
            float bestScore = float.MaxValue;
            PersonCluster? bestBlockedMaleCluster = null;
            float bestBlockedMaleScore = float.MaxValue;

            foreach (var c in clusters)
            {
                bool isStrictMaleDet = det.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed;
                bool isStrictFemaleDet =
                    (det.Label == NudeLabel.FemaleGenitaliaExposed && det.Confidence >= 0.38f) ||
                    (det.Label == NudeLabel.FemaleBreastExposed && det.Confidence >= 0.34f) ||
                    (det.Label == NudeLabel.FemaleBreastCovered && det.Confidence >= 0.30f);
                bool clusterIsConfirmedFemale =
                    (c.Faces.Any(f => f.Label == NudeLabel.FaceFemale && f.Confidence >= 0.72f) &&
                     c.Faces.All(f => f.Label != NudeLabel.FaceMale)) ||
                    (c.PrimaryPersonBox is { Gender: PersonGender.Female, FromCroppedTile: false, Confidence: >= 0.72f, OppositeConfidence: < 0.05f } &&
                     c.Faces.All(f => f.Label != NudeLabel.FaceMale));
                bool clusterHasExplicitFemaleAnat = c.IntimateDetections.Any(d =>
                    (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.34f) ||
                    (d.Label == NudeLabel.FemaleGenitaliaExposed && d.Confidence >= 0.38f));
                bool clusterHasMaleAnat = c.IntimateDetections.Any(d =>
                    d.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed);
                bool clusterIsConfirmedMale =
                    c.Faces.Any(f => f.Label == NudeLabel.FaceMale) ||
                    clusterHasMaleAnat ||
                    (c.PrimaryPersonBox is { Gender: PersonGender.Male } mpb &&
                     ((!mpb.FromCroppedTile && mpb.Confidence >= 0.70f && mpb.OppositeConfidence < 0.12f && c.Faces.All(f => f.Label != NudeLabel.FaceFemale)) ||
                      (mpb.Confidence >= 0.65f && mpb.OppositeConfidence < 0.08f && (!mpb.FromCroppedTile || mpb.Confidence >= 0.72f || c.Faces.All(f => f.Label != NudeLabel.FaceFemale)))));

                if (isStrictMaleDet && clusterIsConfirmedFemale &&
                    !(det.Label == NudeLabel.MaleBreastExposed && det.Confidence >= 0.35f && !clusterHasExplicitFemaleAnat))
                {
                    continue;
                }

                bool strictInsidePerson = c.PersonBoxes.Any(pb =>
                    box.CenterX >= pb.Box.X1 && box.CenterX <= pb.Box.X2 &&
                    box.CenterY >= pb.Box.Y1 && box.CenterY <= pb.Box.Y2);
                bool insidePerson = strictInsidePerson || c.PersonBoxes.Any(pb =>
                    box.Iou(pb.Box) > 0.05f ||
                    (box.CenterX >= pb.Box.X1 - pb.Box.Width * 0.15f &&
                     box.CenterX <= pb.Box.X2 + pb.Box.Width * 0.15f &&
                     box.CenterY >= pb.Box.Y1 - 16f &&
                     box.CenterY <= pb.Box.Y2 + Math.Min(pb.Box.Height * 0.15f, 40f)));

                float clusterCenterY = (c.MinY + c.MaxY) * 0.5f;
                float dist2d = MathF.Sqrt(
                    MathF.Pow(box.CenterX - c.CenterX, 2f) +
                    MathF.Pow((box.CenterY - clusterCenterY) * 1.35f, 2f));

                float faceW = c.Faces.Count > 0 ? c.Faces.Max(f => f.Box.Width) : c.Width;
                float faceBottom = c.Faces.Count > 0 ? c.Faces.Max(f => f.Box.Y2) : 0f;
                float faceTop = c.Faces.Count > 0 ? c.Faces.Min(f => f.Box.Y1) : 0f;
                float faceH = c.Faces.Count > 0 ? c.Faces.Max(f => f.Box.Height) : c.Height;

                bool pBoxOnlyHeadCrop = c.PersonBoxes.Count > 0 && (
                    (c.Faces.Count > 0 && c.PersonBoxes.All(p => p.Box.Y2 <= faceBottom + faceH * 1.2f)) ||
                    (c.Faces.Count == 0 && c.PersonBoxes.All(p => p.Box.Height <= p.Box.Width * 1.45f)));

                bool matchesBelowHead = false;
                if (c.PersonBoxes.Count == 0 || pBoxOnlyHeadCrop)
                {
                    if (c.Faces.Count > 0)
                    {
                        float vertDist = box.Y1 - faceBottom;
                        bool isBelowFace = box.Y1 >= faceTop - 20f;
                        bool isWithinTorsoReach = vertDist <= faceH * 4.5f;
                        float allowHorizDist = Math.Max(faceW * 1.6f, box.Width * 1.2f);
                        float dx = MathF.Abs(box.CenterX - c.CenterX);
                        matchesBelowHead = isBelowFace && isWithinTorsoReach && dx < allowHorizDist;
                    }
                    else if (pBoxOnlyHeadCrop && c.PrimaryPersonBox is { } headPb)
                    {
                        var pb = headPb.Box;
                        float vertDist = box.Y1 - pb.Y2;
                        bool isBelowHead = box.Y1 >= pb.Y1 - 20f;
                        bool isWithinTorsoReach = vertDist <= pb.Height * 3.8f;
                        float allowHorizDist = Math.Max(pb.Width * 1.45f, box.Width * 1.2f);
                        float dx = MathF.Abs(box.CenterX - pb.CenterX);
                        matchesBelowHead = isBelowHead && isWithinTorsoReach && dx < allowHorizDist;
                    }
                }

                // Sink male-chest female-breast hallucinations instead of spawning orphan UNKNOWN clusters
                if (isStrictFemaleDet && clusterIsConfirmedMale)
                {
                    bool isBreastHallucination = det.Label is NudeLabel.FemaleBreastExposed or NudeLabel.FemaleBreastCovered;
                    bool adjacentToMaleAnat = clusterHasMaleAnat && c.IntimateDetections.Any(m =>
                        m.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed &&
                        (box.Iou(m.Box) > 0.05f ||
                         (MathF.Abs(box.CenterY - m.Box.CenterY) <= Math.Max(box.Height, m.Box.Height) * 0.9f &&
                          MathF.Abs(box.CenterX - m.Box.CenterX) <= Math.Max(box.Width, m.Box.Width) * 1.8f)));
                    if (isBreastHallucination && (insidePerson || matchesBelowHead || adjacentToMaleAnat) && dist2d < bestBlockedMaleScore)
                    {
                        bestBlockedMaleScore = dist2d;
                        bestBlockedMaleCluster = c;
                    }
                    continue;
                }

                if (insidePerson)
                {
                    float effectiveScore = strictInsidePerson ? dist2d - 1000f : dist2d;
                    if (effectiveScore < bestScore)
                    {
                        bestScore = effectiveScore;
                        bestCluster = c;
                    }
                    continue;
                }

                // Allow FEET_EXPOSED on seated/angled legs to attach to the person cluster
                if (det.Label == NudeLabel.FeetExposed && (c.PersonBoxes.Count > 0 || c.Faces.Count > 0))
                {
                    float maxReachY = c.MaxY + Math.Max(c.Height * 1.15f, faceH * 6.5f);
                    float maxReachX = Math.Max(c.Width * 1.40f, faceW * 4.5f);
                    if (box.Y1 >= c.MinY && box.Y1 <= maxReachY && MathF.Abs(box.CenterX - c.CenterX) <= maxReachX && dist2d < bestScore)
                    {
                        bestScore = dist2d;
                        bestCluster = c;
                        continue;
                    }
                }

                if (matchesBelowHead)
                {
                    if (dist2d < bestScore)
                    {
                        bestScore = dist2d;
                        bestCluster = c;
                    }
                }
                else if (c.PersonBoxes.Count == 0 && c.Faces.Count == 0 && c.IntimateDetections.Count > 0)
                {
                    float vertGap = Math.Max(Math.Max(box.Y1 - c.MaxY, c.MinY - box.Y2), 0f);
                    float maxReachY = Math.Max(c.Height, box.Height) * 0.9f;
                    float allowHorizDist = Math.Max(c.Width, box.Width) * 0.95f;
                    float dx = MathF.Abs(box.CenterX - c.CenterX);
                    if (vertGap <= maxReachY && dx <= allowHorizDist && dist2d < bestScore)
                    {
                        bestScore = dist2d;
                        bestCluster = c;
                    }
                }
            }

            var target = bestCluster ?? bestBlockedMaleCluster;
            if (target == null)
            {
                target = new PersonCluster();
                clusters.Add(target);
            }
            target.IntimateDetections.Add(det);
        }

        // Compute resolved gender & correct face labels
        var clusterGenderMap = clusters.ToDictionary(c => c, c => c.InferGender());
        var faceCorrectionMap = new Dictionary<Detection, Detection>();

        foreach (var c in clusters)
        {
            var g = clusterGenderMap[c];
            var updated = new List<Detection>(c.Faces.Count);
            foreach (var f in c.Faces)
            {
                var corrected = g switch
                {
                    ClusterGender.Male when f.Label != NudeLabel.FaceMale => f with { Label = NudeLabel.FaceMale },
                    ClusterGender.Female when f.Label != NudeLabel.FaceFemale => f with { Label = NudeLabel.FaceFemale },
                    _ => f
                };
                faceCorrectionMap[f] = corrected;
                updated.Add(corrected);
            }
            c.Faces.Clear();
            c.Faces.AddRange(updated);
        }

        var correctedFaces = allFaces.Select(f => faceCorrectionMap.GetValueOrDefault(f, f)).ToList();
        var updatedMaleFaces = correctedFaces.Where(f => f.Label == NudeLabel.FaceMale).ToList();
        var updatedFemaleFaces = correctedFaces.Where(f => f.Label == NudeLabel.FaceFemale).ToList();

        // 4. Face blur boxes when blurFaces == true
        var faceBlurBoxes = new List<BoundingBox>();
        if (blurFaces)
        {
            foreach (var c in clusters)
            {
                var g = clusterGenderMap[c];
                bool matchesFilter = genderFilter switch
                {
                    GenderFilter.Both => g is ClusterGender.Female or ClusterGender.Male,
                    GenderFilter.FemaleOnly => g == ClusterGender.Female,
                    GenderFilter.MaleOnly => g == ClusterGender.Male,
                    _ => false
                };
                if (!matchesFilter) continue;

                if (c.Faces.Count > 0)
                {
                    foreach (var f in c.Faces) faceBlurBoxes.Add(PadFaceBox(f.Box));
                }
                else if (c.PrimaryPersonBox is { Confidence: >= 0.34f } pb)
                {
                    faceBlurBoxes.Add(EstimateHeadBoxFromPerson(pb.Box));
                }
            }
        }

        bool sceneHasFemaleFace = updatedFemaleFaces.Count > 0;
        bool sceneHasMaleFace = updatedMaleFaces.Count > 0;

        // 4.5 Detect female light neck-to-ankle exposure (V-neck/shoulders/bare legs) and confirmed male bodies in MaleOnly
        var neckToAnkleExposedClusters = new HashSet<PersonCluster>();
        if (frame != null && (genderFilter is GenderFilter.FemaleOnly or GenderFilter.Both))
        {
            foreach (var c in clusters)
            {
                if (clusterGenderMap[c] != ClusterGender.Female) continue;
                if (c.Faces.Any(f => f.Label == NudeLabel.FaceMale)) continue;
                var topFemaleFace = c.Faces
                    .Where(f => f.Label == NudeLabel.FaceFemale && f.Confidence >= 0.24f)
                    .MinBy(f => f.Box.Y1);
                if (topFemaleFace == null) continue;
                bool hasConfidentFemaleGender = c.Faces.Any(f => f.Label == NudeLabel.FaceFemale && f.Confidence >= 0.45f) ||
                    (c.PrimaryPersonBox is { Gender: PersonGender.Female, Confidence: >= 0.42f, OppositeConfidence: < 0.12f });
                if (!hasConfidentFemaleGender) continue;
                var clusterBounds = new BoundingBox(c.MinX, c.MinY, c.MaxX, c.MaxY);
                bool hasConfidentRealFace = c.Faces.Any(f => f.Confidence >= 0.45f);
                if (frame.IsLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace)) continue;
                var otherFaceBoxes = correctedFaces.Where(f => !c.Faces.Contains(f)).Select(f => f.Box).ToList();
                if (frame.HasExposedFemaleNeckToAnkle(topFemaleFace.Box, c.PrimaryPersonBox?.Box, otherFaceBoxes))
                {
                    neckToAnkleExposedClusters.Add(c);
                }
            }
        }

        var maleBodyOnlyClusters = new HashSet<PersonCluster>();
        if (genderFilter == GenderFilter.MaleOnly)
        {
            foreach (var c in clusters)
            {
                if (clusterGenderMap[c] != ClusterGender.Male) continue;
                bool hasRealMaleBody = (c.PrimaryPersonBox is { Gender: PersonGender.Male, Confidence: >= 0.30f }) ||
                    c.Faces.Any(f => f.Label == NudeLabel.FaceMale && f.Confidence >= 0.24f) ||
                    c.IntimateDetections.Any(d => d.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed);
                if (!hasRealMaleBody) continue;
                if (frame != null && c.AllBoxes.Any())
                {
                    var clusterBounds = new BoundingBox(c.MinX, c.MinY, c.MaxX, c.MaxY);
                    bool hasConfidentRealFace = c.Faces.Any(f => f.Confidence >= 0.45f);
                    if (frame.IsLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace)) continue;
                }
                maleBodyOnlyClusters.Add(c);
            }
        }

        // 5. Filter semi-nude / nude clusters matching target gender
        var keptBodyClusters = clusters.Where(c =>
        {
            if (neckToAnkleExposedClusters.Contains(c) || maleBodyOnlyClusters.Contains(c)) return true;
            if (c.IntimateDetections.Count == 0) return false;

            bool hasSemiOrNudeCue = c.IntimateDetections.Any(d =>
                d.Label is NudeLabel.FemaleBreastExposed or NudeLabel.FemaleGenitaliaExposed or
                NudeLabel.MaleGenitaliaExposed or NudeLabel.MaleBreastExposed or
                NudeLabel.ButtocksExposed or NudeLabel.AnusExposed or
                NudeLabel.FemaleGenitaliaCovered or NudeLabel.ButtocksCovered or
                NudeLabel.AnusCovered ||
                (d.Label == NudeLabel.BellyExposed && d.Confidence >= 0.28f) ||
                (d.Label == NudeLabel.ArmpitsExposed && d.Confidence >= 0.72f && c.Faces.Count > 0) ||
                (d.Label == NudeLabel.FemaleBreastCovered && (d.Confidence >= 0.28f || frame != null)));
            if (!hasSemiOrNudeCue) return false;

            // Reject 2D cartoons, vector graphics, and noiseless 3D CGI workout/app animations
            if (frame != null && c.AllBoxes.Any())
            {
                var clusterBounds = new BoundingBox(c.MinX, c.MinY, c.MaxX, c.MaxY);
                bool hasConfidentRealFace = c.Faces.Any(f => f.Confidence >= 0.45f);
                bool hasStrongExplicitWithFace = c.Faces.Any(f => f.Confidence >= 0.50f) &&
                    c.IntimateDetections.Any(d =>
                        d.Label is NudeLabel.FemaleBreastExposed or NudeLabel.FemaleGenitaliaExposed &&
                        d.Confidence >= 0.55f);
                if (!hasStrongExplicitWithFace && frame.IsLikelySyntheticOrAnimation(clusterBounds, hasConfidentRealFace))
                {
                    return false;
                }
            }

            var g = clusterGenderMap[c];
            bool hasMaleFace = c.Faces.Any(f => f.Label == NudeLabel.FaceMale);
            bool hasFemaleFace = c.Faces.Any(f => f.Label == NudeLabel.FaceFemale);

            switch (genderFilter)
            {
                case GenderFilter.Both:
                    if (g == ClusterGender.Male || (hasMaleFace && !hasFemaleFace))
                    {
                        return c.IntimateDetections.Any(d =>
                            d.Label is NudeLabel.MaleBreastExposed or NudeLabel.FemaleBreastExposed or
                            NudeLabel.BellyExposed or NudeLabel.ArmpitsExposed or
                            NudeLabel.ButtocksCovered or NudeLabel.ButtocksExposed or
                            NudeLabel.AnusCovered or NudeLabel.AnusExposed or
                            NudeLabel.MaleGenitaliaExposed);
                    }
                    if (g == ClusterGender.Unknown && c.Faces.Count == 0 && c.PersonBoxes.Count == 0)
                    {
                        if (isStandaloneWebImage && !sceneHasMaleFace &&
                            c.IntimateDetections.All(d => d.Label is not (NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed)) &&
                            c.IntimateDetections.Any(d =>
                                (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.24f) ||
                                (d.Label == NudeLabel.ButtocksExposed && d.Confidence >= 0.36f) ||
                                (d.Label == NudeLabel.FemaleBreastCovered && d.Confidence >= 0.32f && (frame == null || frame.GetSkinFraction(d.Box) >= 0.16f))))
                        {
                            return true;
                        }
                        return c.IntimateDetections.Any(d => d.Label.IsExposed() && d.Confidence >= 0.36f) ||
                               c.IntimateDetections.Any(d => d.Confidence >= 0.55f);
                    }
                    return true;

                case GenderFilter.FemaleOnly:
                    if (g == ClusterGender.Male || (hasMaleFace && !hasFemaleFace)) return false;
                    bool hasFemaleGenExposed = c.IntimateDetections.Any(d =>
                        d.Label == NudeLabel.FemaleGenitaliaExposed && d.Confidence >= 0.38f);
                    if (g == ClusterGender.Female || hasFemaleFace)
                    {
                        if (c.Faces.Count == 0 && !hasFemaleGenExposed)
                        {
                            bool directlyUnderMaleFace = updatedMaleFaces.Any(mf =>
                            {
                                bool horizAligned = mf.Box.CenterX >= c.MinX - c.Width * 0.15f &&
                                                    mf.Box.CenterX <= c.MaxX + c.Width * 0.15f;
                                float vertGap = c.MinY - mf.Box.Y2;
                                bool closerFemale = updatedFemaleFaces.Any(ff =>
                                    MathF.Sqrt(MathF.Pow(ff.Box.CenterX - c.CenterX, 2f) + MathF.Pow(ff.Box.Y2 - c.MinY, 2f)) <
                                    MathF.Sqrt(MathF.Pow(mf.Box.CenterX - c.CenterX, 2f) + MathF.Pow(mf.Box.Y2 - c.MinY, 2f)));
                                return !closerFemale && horizAligned &&
                                       vertGap >= -mf.Box.Height * 0.60f && vertGap <= mf.Box.Height * 1.40f;
                            });
                            if (directlyUnderMaleFace) return false;

                            // Require real swimwear/nudity evidence on headless clusters (prevents dressed props/mascots/mannequins from blurring)
                            bool hasHeadlessNudityEvidence = c.IntimateDetections.Any(d =>
                                (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.34f) ||
                                (d.Label == NudeLabel.ButtocksExposed && d.Confidence >= 0.42f) ||
                                (d.Label == NudeLabel.FemaleBreastCovered && d.Confidence >= 0.60f) ||
                                (d.Label == NudeLabel.FemaleGenitaliaCovered && d.Confidence >= 0.55f) ||
                                (d.Label == NudeLabel.ButtocksCovered && d.Confidence >= 0.55f) ||
                                (d.Label == NudeLabel.BellyExposed && d.Confidence >= 0.50f)) ||
                                c.IntimateDetections.Count(d =>
                                    d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleGenitaliaCovered or
                                    NudeLabel.BellyExposed or NudeLabel.ButtocksCovered or NudeLabel.ButtocksExposed) >= 2 ||
                                (isStandaloneWebImage && !sceneHasMaleFace && c.IntimateDetections.Any(d =>
                                    (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.24f) ||
                                    (d.Label == NudeLabel.ButtocksExposed && d.Confidence >= 0.34f) ||
                                    (d.Label == NudeLabel.FemaleBreastCovered && d.Confidence >= 0.32f && (frame == null || frame.GetSkinFraction(d.Box) >= 0.16f)) ||
                                    (d.Label == NudeLabel.FemaleGenitaliaCovered && d.Confidence >= 0.42f)));
                            if (!hasHeadlessNudityEvidence) return false;
                        }
                        return c.IntimateDetections.Any(d =>
                            d.Label != NudeLabel.MaleBreastExposed &&
                            d.Label != NudeLabel.MaleGenitaliaExposed);
                    }

                    bool nearFemaleCluster = clusters.Any(fc =>
                        clusterGenderMap[fc] == ClusterGender.Female &&
                        c.CenterX >= fc.MinX - fc.Width * 0.25f &&
                        c.CenterX <= fc.MaxX + fc.Width * 0.25f &&
                        c.MinY >= fc.MinY - 20f &&
                        c.MinY <= fc.MaxY + 120f);
                    bool underOrInsideMaleCluster = !hasFemaleGenExposed && !nearFemaleCluster && clusters.Any(mc =>
                    {
                        if (clusterGenderMap[mc] != ClusterGender.Male) return false;
                        float headW = mc.Faces.Count > 0 ? mc.Faces.Max(f => f.Box.Width) : mc.Width;
                        bool isHeadOnly = mc.Faces.Count > 0 && mc.Width <= headW * 1.80f && mc.Height <= headW * 2.00f;
                        float padX = isHeadOnly ? headW * 1.35f : Math.Min(mc.Width * 0.25f, headW * 0.85f);
                        float reachY = Math.Max(mc.Height * 3.5f, Math.Max(headW * 5.0f, 380f));
                        return c.CenterX >= mc.MinX - padX && c.CenterX <= mc.MaxX + padX &&
                               c.MinY >= mc.MinY - 20f && c.MinY <= mc.MaxY + reachY;
                    });
                    if (underOrInsideMaleCluster) return false;

                    bool hasStrongExplicitFemale = c.IntimateDetections.Any(d =>
                        (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.38f) ||
                        (d.Label == NudeLabel.FemaleGenitaliaExposed && d.Confidence >= 0.32f));
                    bool hasMaleAnat = c.IntimateDetections.Any(d =>
                        d.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed);
                    if (hasMaleAnat) return false;
                    if (sceneHasMaleFace && !sceneHasFemaleFace && !hasStrongExplicitFemale) return false;

                    int semiCueCount = c.IntimateDetections.Count(d =>
                        d.Label is NudeLabel.BellyExposed or
                        NudeLabel.FemaleBreastCovered or NudeLabel.FemaleGenitaliaCovered or
                        NudeLabel.ButtocksExposed or NudeLabel.ButtocksCovered);
                    float maxFemaleCovered = c.IntimateDetections
                        .Where(d => d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleGenitaliaCovered)
                        .Select(d => d.Confidence)
                        .DefaultIfEmpty(0f)
                        .Max();

                    return hasStrongExplicitFemale ||
                        maxFemaleCovered >= 0.68f ||
                        c.IntimateDetections.Any(d => d.Label == NudeLabel.ButtocksExposed && d.Confidence >= 0.50f) ||
                        (semiCueCount >= 2 && c.IntimateDetections.Any(d =>
                            d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleGenitaliaCovered)) ||
                        (isStandaloneWebImage && !sceneHasMaleFace && c.IntimateDetections.Any(d =>
                            (d.Label == NudeLabel.FemaleBreastExposed && d.Confidence >= 0.24f) ||
                            (d.Label == NudeLabel.ButtocksExposed && d.Confidence >= 0.36f) ||
                            (d.Label == NudeLabel.FemaleBreastCovered && d.Confidence >= 0.32f && (frame == null || frame.GetSkinFraction(d.Box) >= 0.16f))));

                case GenderFilter.MaleOnly:
                    if (g == ClusterGender.Female) return false;
                    if (hasFemaleFace && !hasMaleFace && g != ClusterGender.Male) return false;
                    bool maleAnat = c.IntimateDetections.Any(d =>
                        d.Label is NudeLabel.MaleBreastExposed or NudeLabel.MaleGenitaliaExposed);
                    if (g == ClusterGender.Unknown && !hasMaleFace && !maleAnat)
                    {
                        bool hasFemaleSpecificCue = c.IntimateDetections.Any(d =>
                            d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleBreastExposed or
                            NudeLabel.FemaleGenitaliaCovered or NudeLabel.FemaleGenitaliaExposed);
                        if (hasFemaleSpecificCue || (sceneHasFemaleFace && !sceneHasMaleFace))
                        {
                            return false;
                        }
                    }
                    bool maleCue = c.IntimateDetections.Any(d =>
                        d.Label is NudeLabel.MaleBreastExposed or NudeLabel.BellyExposed or
                        NudeLabel.ArmpitsExposed or NudeLabel.ButtocksCovered or
                        NudeLabel.ButtocksExposed or NudeLabel.AnusCovered or
                        NudeLabel.AnusExposed or NudeLabel.MaleGenitaliaExposed ||
                        (g == ClusterGender.Male && d.Label == NudeLabel.FemaleBreastExposed));
                    return maleCue && (g == ClusterGender.Male || hasMaleFace || maleAnat || !hasFemaleFace);

                default:
                    return true;
            }
        }).ToList();

        var keptBodyFaces = keptBodyClusters.SelectMany(c => c.Faces).ToHashSet();
        List<BoundingBox> protectedFaces = !blurFaces
            ? correctedFaces.Select(f =>
            {
                bool inKeptBody = keptBodyFaces.Contains(f) ||
                    keptBodyClusters.Any(c => c.AllBoxes.Any(b => f.Box.Iou(b) > 0.04f));
                if (inKeptBody)
                {
                    float jawBottom = Math.Max(f.Box.Y2 - f.Box.Height * 0.14f, f.Box.Y1 + f.Box.Height * 0.72f);
                    return new BoundingBox(f.Box.X1, f.Box.Y1, f.Box.X2, jawBottom);
                }
                return f.Box;
            }).ToList()
            : genderFilter switch
            {
                GenderFilter.FemaleOnly => updatedMaleFaces.Select(f => f.Box).ToList(),
                GenderFilter.MaleOnly => updatedFemaleFaces.Select(f => f.Box).ToList(),
                _ => []
            };

        static bool IsUnreliableHeadlessSeamSliver(PersonCluster c) =>
            c.PrimaryPersonBox is { FromCroppedTile: true } pb &&
            c.Faces.Count == 0 &&
            (c.Height < c.Width * 0.55f || pb.OppositeConfidence >= 0.10f);

        var oppositeGenderClusters = (genderFilter switch
        {
            GenderFilter.FemaleOnly => clusters.Where(c => clusterGenderMap[c] == ClusterGender.Male),
            GenderFilter.MaleOnly => clusters.Where(c => clusterGenderMap[c] == ClusterGender.Female),
            _ => Enumerable.Empty<PersonCluster>()
        }).Where(c => !IsUnreliableHeadlessSeamSliver(c)).ToList();

        var filteredParts = keptBodyClusters
            .SelectMany(c => c.IntimateDetections)
            .Where(det => !IsUnderOppositeFace(det.Box, genderFilter, updatedFemaleFaces, updatedMaleFaces))
            .ToHashSet();

        // 6. Whole-body blur boxes
        var bodyBoxes = new List<BoundingBox>();
        if (filteredParts.Count > 0 || neckToAnkleExposedClusters.Count > 0 || maleBodyOnlyClusters.Count > 0)
        {
            var oppositeFacesForClamp = genderFilter switch
            {
                GenderFilter.FemaleOnly => updatedMaleFaces,
                GenderFilter.MaleOnly => updatedFemaleFaces,
                _ => new List<Detection>()
            };

            foreach (var c in keptBodyClusters)
            {
                var partsInCluster = c.IntimateDetections.Where(filteredParts.Contains).ToList();
                bool isDirectBodyTrigger = neckToAnkleExposedClusters.Contains(c) || maleBodyOnlyClusters.Contains(c);
                if (partsInCluster.Count == 0 && !isDirectBodyTrigger) continue;

                var pBox = c.PrimaryPersonBox?.Box;
                var face = c.Faces.Count > 0 ? c.Faces.MinBy(f => f.Box.Y1) : null;
                BoundingBox? fallbackOpt = pBox ?? face?.Box ?? (partsInCluster.Count > 0 ? partsInCluster[0].Box : (BoundingBox?)null);
                if (fallbackOpt is not { } fallbackBox) continue;

                float partMinX = partsInCluster.Count > 0 ? partsInCluster.Min(d => d.Box.X1) : fallbackBox.X1;
                float partMaxX = partsInCluster.Count > 0 ? partsInCluster.Max(d => d.Box.X2) : fallbackBox.X2;
                float partMinY = partsInCluster.Count > 0 ? partsInCluster.Min(d => d.Box.Y1) : fallbackBox.Y1;
                float partMaxY = partsInCluster.Count > 0 ? partsInCluster.Max(d => d.Box.Y2) : fallbackBox.Y2;
                var clusterBounds = new BoundingBox(
                    pBox is { } pb1 ? Math.Min(partMinX, pb1.X1) : partMinX,
                    pBox is { } pb2 ? Math.Min(partMinY, pb2.Y1) : partMinY,
                    pBox is { } pb3 ? Math.Max(partMaxX, pb3.X2) : partMaxX,
                    pBox is { } pb4 ? Math.Max(partMaxY, pb4.Y2) : partMaxY
                );

                bool isWideSplitScreenSubject = pBox is { } wp && frame != null && wp.Width >= frame.Width * 0.55f;

                float FindNextFaceBelowTopY(float colLeft, float colRight, float refBottomY)
                {
                    float limit = float.MaxValue;
                    foreach (var of in correctedFaces)
                    {
                        if (c.Faces.Contains(of)) continue;
                        if (of.Box.CenterX < colLeft || of.Box.CenterX > colRight) continue;
                        bool isOpposite = oppositeFacesForClamp.Contains(of);
                        bool isTinyPipInsetFace = !isWideSplitScreenSubject && face != null &&
                            of.Box.Width < face.Box.Width * 0.45f;
                        bool isTinyWeakInsetFace = isOpposite && face != null &&
                            of.Confidence < 0.38f && of.Box.Width < face.Box.Width * 0.45f;
                        if ((isOpposite && isTinyPipInsetFace) || isTinyWeakInsetFace) continue;
                        bool outsidePBox = pBox == null || of.Box.Y1 >= pBox.Value.Y2 - 20f;
                        bool isBelowThreshold = isOpposite
                            ? of.Box.Y1 > (face?.Box.Y2 ?? refBottomY) + (face?.Box.Height ?? 0f) * 0.4f
                            : isWideSplitScreenSubject && outsidePBox && of.Box.Y1 >= refBottomY - 20f;
                        if (isBelowThreshold)
                        {
                            limit = Math.Min(limit, Math.Max(of.Box.Y1 - 6f, refBottomY));
                        }
                    }
                    foreach (var oc in oppositeGenderClusters)
                    {
                        bool isTinyPipInsetCluster = !isWideSplitScreenSubject && face != null && (
                            (oc.Faces.Count > 0 && oc.Faces.All(f => f.Box.Width < face.Box.Width * 0.45f)) ||
                            (oc.Faces.Count == 0 && oc.Width < face.Box.Width * 1.40f && oc.Height < face.Box.Height * 1.65f));
                        var opb = oc.PrimaryPersonBox;
                        bool hasStrongClearPorda = opb != null && opb.Confidence >= 0.45f && opb.OppositeConfidence < 0.10f && !opb.FromCroppedTile;
                        bool isTinyWeakInsetCluster = face != null && !hasStrongClearPorda &&
                            (oc.Faces.Count == 0 || oc.Faces.All(f => f.Confidence < 0.38f && f.Box.Width < face.Box.Width * 0.45f)) &&
                            (opb == null || opb.Confidence < 0.45f || opb.OppositeConfidence >= 0.10f || opb.FromCroppedTile);
                        if (isTinyPipInsetCluster || isTinyWeakInsetCluster) continue;
                        if (oc.CenterX >= colLeft && oc.CenterX <= colRight &&
                            oc.MinY > (face?.Box.Y2 ?? refBottomY) + (face?.Box.Height ?? 0f) * 0.4f)
                        {
                            limit = Math.Min(limit, Math.Max(oc.MinY - 6f, refBottomY));
                        }
                    }
                    if (isWideSplitScreenSubject && pBox is { } spb)
                    {
                        foreach (var c2 in clusters)
                        {
                            if (c2 == c || c2.PrimaryPersonBox == null) continue;
                            if (c2.MinY >= spb.Y2 - 20f && c2.MaxX > colLeft && c2.MinX < colRight)
                            {
                                limit = Math.Min(limit, Math.Max(c2.MinY - 6f, refBottomY));
                            }
                        }
                    }
                    return limit;
                }

                BoundingBox rawBox;
                if (face != null)
                {
                    float faceW = face.Box.Width;
                    float faceH = face.Box.Height;
                    float personCenterX = pBox is { } pb
                        ? pb.CenterX
                        : (face.Box.CenterX + (partMinX + partMaxX) * 0.5f) * 0.5f;
                    bool hasFullPersonWidth = pBox is { } pw && (pw.Height > pw.Width * 1.15f || pw.Width >= faceW * 1.35f);
                    float halfW = hasFullPersonWidth
                        ? Math.Max(pBox!.Value.Width * 0.52f, Math.Max(Math.Min(faceW * 1.50f, pBox.Value.Width * 0.60f), (partMaxX - partMinX) * 0.56f))
                        : Math.Max(faceW * 1.50f, Math.Max((pBox?.Width ?? clusterBounds.Width) * 0.54f, (partMaxX - partMinX) * 0.62f));
                    float left = Math.Max(0f, Math.Min(Math.Max(0f, personCenterX - halfW), partMinX - 10f));
                    float right = Math.Max(personCenterX + halfW, partMaxX + 10f);

                    float topY = blurFaces
                        ? Math.Min(PadFaceBox(face.Box).Y1, pBox?.Y1 ?? face.Box.Y1)
                        : Math.Max(0f, Math.Max(face.Box.Y2 - faceH * 0.14f, face.Box.Y1 + faceH * 0.72f));

                    bool hasLower = partsInCluster.Any(d =>
                        d.Label is NudeLabel.FeetExposed or NudeLabel.FemaleGenitaliaCovered or
                        NudeLabel.FemaleGenitaliaExposed or NudeLabel.MaleGenitaliaExposed or
                        NudeLabel.ButtocksExposed or NudeLabel.ButtocksCovered or NudeLabel.BellyExposed ||
                        d.Box.Y2 > face.Box.Y2 + faceH * 2.6f);
                    float faceReachY = face.Box.Y2 + faceH * 7.2f;
                    bool hasTorsoPBox = pBox is { } tp && tp.Y2 > face.Box.Y2 + faceH * 0.5f;
                    float naturalBottomY = ((isWideSplitScreenSubject || (frame == null && hasFullPersonWidth)) && hasTorsoPBox && !hasLower)
                        ? Math.Max(partMaxY + 25f, pBox!.Value.Y2 + 12f)
                        : Math.Max(partMaxY + 25f, Math.Max(pBox?.Y2 ?? 0f, faceReachY));
                    float scanStartY = Math.Max(partMaxY, face.Box.Y2 + faceH * 1.1f);
                    float containerBottom = frame?.FindMediaContainerBottom(scanStartY, clusterBounds) ?? float.MaxValue;
                    float nextFaceTopY = FindNextFaceBelowTopY(left, right, pBox?.Y2 ?? (face.Box.Y2 + faceH * 0.5f));
                    float verticalCap = Math.Min(containerBottom, nextFaceTopY);
                    float finalLeft = left;
                    float finalRight = right;
                    float bottomY = Math.Max(Math.Min(partMaxY + 15f, verticalCap), Math.Min(naturalBottomY, verticalCap));
                    if (frame != null)
                    {
                        var prelimBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                        float legLimit = Math.Min(face.Box.Y2 + faceH * 7.4f, verticalCap);
                        var legExtent = frame.FindExposedLegExtent(prelimBox, legLimit);
                        if (legExtent is { } leg)
                        {
                            bottomY = Math.Max(bottomY, Math.Min(leg.Bottom + 14f, verticalCap));
                            if (hasLower)
                            {
                                finalLeft = Math.Min(finalLeft, Math.Max(0f, leg.Left - 8f));
                                finalRight = Math.Max(finalRight, leg.Right + 8f);
                            }
                        }
                    }
                    rawBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                }
                else if (pBox is { } pb)
                {
                    var topPart = partsInCluster.Count > 0 ? partsInCluster.MinBy(d => d.Box.Y1) : null;
                    float topPartH = Math.Max(topPart?.Box.Height ?? (pb.Height * 0.25f), 1f);
                    float padX = Math.Max(pb.Width * 0.06f, 12f);
                    float finalLeft = Math.Max(0f, Math.Min(pb.X1 - padX, partMinX - 12f));
                    float finalRight = Math.Max(pb.X2 + padX, partMaxX + 12f);
                    float topY = blurFaces
                        ? Math.Max(0f, pb.Y1 - pb.Height * 0.05f)
                        : topPart != null
                            ? Math.Max(0f, Math.Min(pb.Y1 + pb.Height * 0.15f, partMinY - Math.Max(topPartH * 0.75f, 18f)))
                            : Math.Max(0f, pb.Y1 + pb.Height * 0.15f);
                    bool hasLower = partsInCluster.Any(d =>
                        d.Label is NudeLabel.FeetExposed or NudeLabel.BellyExposed or
                        NudeLabel.FemaleGenitaliaCovered or NudeLabel.FemaleGenitaliaExposed or
                        NudeLabel.MaleGenitaliaExposed or NudeLabel.ButtocksExposed or NudeLabel.ButtocksCovered);
                    float naturalBottomY = Math.Max(pb.Y2 + 16f, partMaxY + 24f);
                    float containerBottom = frame?.FindMediaContainerBottom(partMaxY, clusterBounds) ?? float.MaxValue;
                    float nextFaceTopY = FindNextFaceBelowTopY(finalLeft, finalRight, pb.Y2);
                    float verticalCap = Math.Min(containerBottom, nextFaceTopY);
                    float bottomY = Math.Max(Math.Min(partMaxY + 15f, verticalCap), Math.Min(naturalBottomY, verticalCap));
                    if (frame != null)
                    {
                        var prelimBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                        float legLimit = Math.Min(naturalBottomY + Math.Max(clusterBounds.Height * 0.65f, 260f), verticalCap);
                        var legExtent = frame.FindExposedLegExtent(prelimBox, legLimit);
                        if (legExtent is { } leg)
                        {
                            bottomY = Math.Max(bottomY, Math.Min(leg.Bottom + 14f, verticalCap));
                            if (hasLower)
                            {
                                finalLeft = Math.Min(finalLeft, Math.Max(0f, leg.Left - 8f));
                                finalRight = Math.Max(finalRight, leg.Right + 8f);
                            }
                        }
                    }
                    rawBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                }
                else
                {
                    float partW = Math.Max(partMaxX - partMinX, 1f);
                    float partH = Math.Max(partMaxY - partMinY, 1f);
                    var topPart = partsInCluster.MinBy(d => d.Box.Y1)!;
                    float topPartH = Math.Max(topPart.Box.Height, 1f);
                    float padX = Math.Max(partW * 0.32f, 24f);
                    float finalLeft = Math.Max(0f, partMinX - padX);
                    float finalRight = partMaxX + padX;
                    bool hasBacksideOnly = partsInCluster.Any(d =>
                        d.Label is NudeLabel.ButtocksExposed or NudeLabel.ButtocksCovered or NudeLabel.AnusExposed);
                    bool hasUpperChest = partsInCluster.Any(d =>
                        d.Label is NudeLabel.FemaleBreastCovered or NudeLabel.FemaleBreastExposed or
                        NudeLabel.MaleBreastExposed or NudeLabel.ArmpitsExposed);
                    bool hasLower = partsInCluster.Any(d =>
                        d.Label is NudeLabel.FeetExposed or NudeLabel.BellyExposed or
                        NudeLabel.FemaleGenitaliaCovered or NudeLabel.FemaleGenitaliaExposed or
                        NudeLabel.MaleGenitaliaExposed or NudeLabel.ButtocksExposed or NudeLabel.ButtocksCovered);
                    float topY = hasBacksideOnly
                        ? Math.Max(0f, partMinY - topPartH * 2.2f)
                        : blurFaces && hasUpperChest
                            ? Math.Max(0f, partMinY - topPartH * 1.45f)
                            : hasUpperChest
                                ? Math.Max(0f, partMinY - topPartH * 0.95f)
                                : Math.Max(0f, partMinY - topPartH * 1.25f);
                    float naturalBottomY = partMaxY + partH * 0.65f;
                    float containerBottom = frame?.FindMediaContainerBottom(partMaxY, clusterBounds) ?? float.MaxValue;
                    float bottomY = Math.Max(partMaxY + 15f, Math.Min(naturalBottomY, containerBottom));
                    if (frame != null)
                    {
                        var prelimBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                        float legLimit = Math.Min(naturalBottomY + Math.Max(clusterBounds.Height * 0.65f, 260f), containerBottom);
                        var legExtent = frame.FindExposedLegExtent(prelimBox, legLimit);
                        if (legExtent is { } leg)
                        {
                            bottomY = Math.Max(bottomY, Math.Min(leg.Bottom + 14f, containerBottom));
                            if (hasLower)
                            {
                                finalLeft = Math.Min(finalLeft, Math.Max(0f, leg.Left - 8f));
                                finalRight = Math.Max(finalRight, leg.Right + 8f);
                            }
                        }
                    }
                    rawBox = new BoundingBox(finalLeft, topY, finalRight, bottomY);
                }

                var clamped = ClampAwayFromOppositeGender(
                    rawBox,
                    clusterBounds.CenterX,
                    partMinX,
                    partMaxX,
                    oppositeGenderClusters,
                    genderFilter == GenderFilter.FemaleOnly ? updatedMaleFaces : updatedFemaleFaces);

                if (clamped.Width > 8f && clamped.Height > 8f)
                {
                    bodyBoxes.Add(clamped);
                }
            }
        }

        var oppositeBounds = oppositeGenderClusters
            .Select(oc => new BoundingBox(oc.MinX, oc.MinY, oc.MaxX, oc.MaxY))
            .Concat(genderFilter switch
            {
                GenderFilter.FemaleOnly => updatedMaleFaces.Select(f => f.Box),
                GenderFilter.MaleOnly => updatedFemaleFaces.Select(f => f.Box),
                _ => []
            })
            .ToList();
        var allCandidateBlurBoxes = MergeAdjacentBoxes(bodyBoxes.Concat(faceBlurBoxes).ToList(), oppositeBounds);
        return new FilteredDetections(
            ToBlur: filteredParts.ToList(),
            Faces: correctedFaces,
            HasNsfwContent: allCandidateBlurBoxes.Count > 0,
            MergedBlurBoxes: allCandidateBlurBoxes,
            FaceBlurBoxes: faceBlurBoxes,
            ProtectedFaces: protectedFaces);
    }

    private static BoundingBox ClampAwayFromOppositeGender(
        BoundingBox box,
        float subjectCenterX,
        float protectedMinX,
        float protectedMaxX,
        List<PersonCluster> oppositeClusters,
        List<Detection> oppositeFaces)
    {
        if (oppositeClusters.Count == 0 && oppositeFaces.Count == 0) return box;
        float x1 = box.X1;
        float x2 = box.X2;
        var oppBarriers = new List<(float OppCx, float LeftHardStop, float RightHardStop)>();

        foreach (var oc in oppositeClusters)
        {
            float vertOverlap = Math.Min(oc.MaxY, box.Y2) - Math.Max(oc.MinY, box.Y1);
            float minSideBySideOverlap = Math.Min(box.Height, oc.Height) * 0.25f;
            if (vertOverlap >= minSideBySideOverlap && MathF.Abs(oc.CenterX - subjectCenterX) > 25f)
            {
                var oppFace = oc.Faces.Count > 0 ? oc.Faces.MinBy(f => f.Box.Y1)?.Box : (BoundingBox?)null;
                float leftHardStop = Math.Min(oppFace is { } of1 ? of1.X1 - 4f : float.MaxValue, oc.CenterX - Math.Max(oc.Width * 0.18f, 16f));
                float rightHardStop = Math.Max(oppFace is { } of2 ? of2.X2 + 4f : 0f, oc.CenterX + Math.Max(oc.Width * 0.18f, 16f));
                oppBarriers.Add((oc.CenterX, leftHardStop, rightHardStop));
            }
        }
        foreach (var of in oppositeFaces)
        {
            float oppBodyBottom = of.Box.Y2 + of.Box.Height * 5f;
            float vertOverlap = Math.Min(oppBodyBottom, box.Y2) - Math.Max(of.Box.Y1, box.Y1);
            float minSideBySideOverlap = Math.Min(box.Height, of.Box.Height * 2.5f) * 0.25f;
            if (vertOverlap >= minSideBySideOverlap && of.Box.Y1 < box.Y2 - 24f && MathF.Abs(of.Box.CenterX - subjectCenterX) > 25f)
            {
                oppBarriers.Add((of.Box.CenterX, of.Box.X1 - 4f, of.Box.X2 + 4f));
            }
        }

        foreach (var (oppCx, leftHardStop, rightHardStop) in oppBarriers)
        {
            float midpoint = (subjectCenterX + oppCx) * 0.5f;
            if (oppCx < subjectCenterX)
            {
                float clampLeft = Math.Min(midpoint + 2f, Math.Max(protectedMinX, rightHardStop));
                x1 = Math.Max(x1, clampLeft);
            }
            else if (oppCx > subjectCenterX)
            {
                float clampRight = Math.Max(midpoint - 2f, Math.Min(protectedMaxX, leftHardStop));
                x2 = Math.Min(x2, clampRight);
            }
        }
        return new BoundingBox(x1, box.Y1, Math.Max(x2, x1 + 8f), box.Y2);
    }

    private static bool IsUnderOppositeFace(
        BoundingBox box,
        GenderFilter genderFilter,
        List<Detection> femaleFaces,
        List<Detection> maleFaces)
    {
        if (genderFilter is GenderFilter.Both or GenderFilter.None) return false;
        var (oppFaces, sameFaces) = genderFilter == GenderFilter.FemaleOnly
            ? (maleFaces, femaleFaces)
            : (femaleFaces, maleFaces);

        return oppFaces.Any(opp =>
        {
            float bodyTop = opp.Box.Y1 - 10f;
            float bodyBottom = opp.Box.Y2 + opp.Box.Height * 5.0f;
            float colLeft = opp.Box.CenterX - opp.Box.Width * 1.2f;
            float colRight = opp.Box.CenterX + opp.Box.Width * 1.2f;
            bool closerSame = sameFaces.Any(same =>
                MathF.Sqrt(MathF.Pow(same.Box.CenterX - box.CenterX, 2f) + MathF.Pow(same.Box.Y2 - box.Y1, 2f)) <
                MathF.Sqrt(MathF.Pow(opp.Box.CenterX - box.CenterX, 2f) + MathF.Pow(opp.Box.Y2 - box.Y1, 2f)));
            return !closerSame &&
                box.CenterY >= bodyTop && box.CenterY <= bodyBottom &&
                box.CenterX >= colLeft && box.CenterX <= colRight;
        });
    }

    public static List<BoundingBox> MergeAdjacentBoxes(
        List<BoundingBox> boxes,
        IReadOnlyList<BoundingBox>? oppositeBounds = null)
    {
        if (boxes.Count <= 1) return boxes;
        var remaining = new List<BoundingBox>(boxes);
        var merged = new List<BoundingBox>();

        while (remaining.Count > 0)
        {
            var curr = remaining[0];
            remaining.RemoveAt(0);
            bool changed = true;
            while (changed)
            {
                changed = false;
                int i = 0;
                while (i < remaining.Count)
                {
                    var cand = remaining[i];
                    float ox = Math.Min(curr.X2, cand.X2) - Math.Max(curr.X1, cand.X1);
                    float oy = Math.Min(curr.Y2, cand.Y2) - Math.Max(curr.Y1, cand.Y1);
                    float iou = curr.Iou(cand);
                    bool shouldMerge = (ox > -12f && oy > -16f) &&
                        (iou > 0.08f || (ox > Math.Min(curr.Width, cand.Width) * 0.35f && oy > -16f));
                    if (shouldMerge)
                    {
                        var mergedBox = new BoundingBox(
                            Math.Min(curr.X1, cand.X1),
                            Math.Min(curr.Y1, cand.Y1),
                            Math.Max(curr.X2, cand.X2),
                            Math.Max(curr.Y2, cand.Y2)
                        );
                        bool crossesOpposite = oppositeBounds is { Count: > 0 } && oppositeBounds.Any(opp =>
                            opp.Y2 >= mergedBox.Y1 && opp.Y1 <= mergedBox.Y2 &&
                            ((opp.CenterX >= Math.Min(curr.CenterX, cand.CenterX) && opp.CenterX <= Math.Max(curr.CenterX, cand.CenterX)) ||
                             (opp.CenterX >= mergedBox.X1 && opp.CenterX <= mergedBox.X2 &&
                              !(opp.CenterX >= curr.X1 && opp.CenterX <= curr.X2) &&
                              !(opp.CenterX >= cand.X1 && opp.CenterX <= cand.X2))));
                        if (crossesOpposite)
                        {
                            i++;
                        }
                        else
                        {
                            curr = mergedBox;
                            remaining.RemoveAt(i);
                            changed = true;
                        }
                    }
                    else
                    {
                        i++;
                    }
                }
            }
            merged.Add(curr);
        }

        return merged;
    }
}
