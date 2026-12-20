namespace SaveGaze.Core;

/// <summary>
/// Abstraction over a captured BGRA32 screen frame for zero-GDI-lock pixel analysis & unit testing.
/// </summary>
public interface ISkinImageSampler
{
    int Width { get; }
    int Height { get; }
    (byte R, byte G, byte B) GetRgb(int x, int y);
}

public sealed class BgraFrameSampler : ISkinImageSampler
{
    private readonly byte[] _bgra;
    private readonly int _stride;

    public int Width { get; }
    public int Height { get; }

    public BgraFrameSampler(byte[] bgra, int width, int height, int stride)
    {
        _bgra = bgra;
        Width = width;
        Height = height;
        _stride = stride;
    }

    public (byte R, byte G, byte B) GetRgb(int x, int y)
    {
        int offset = y * _stride + x * 4;
        return (_bgra[offset + 2], _bgra[offset + 1], _bgra[offset]);
    }
}

public static class ExposureAndFacialHairRules
{
    public static bool HasLikelyMaleFacialHair(
        float faceConfidence,
        float mustacheHairRatio,
        float beardHairRatio) =>
        (faceConfidence < 0.65f && mustacheHairRatio >= 0.16f && beardHairRatio >= 0.12f) ||
        (faceConfidence < 0.75f && beardHairRatio >= 0.28f && mustacheHairRatio >= 0.10f);

    public static bool IsFemaleExposedNeckToAnkle(
        float neckRatio,
        float vneckRatio,
        float deepVneckRatio,
        float shoulderRatio,
        float legsRatio) =>
        (neckRatio >= 0.22f && ((vneckRatio >= 0.34f && deepVneckRatio >= 0.14f) || vneckRatio >= 0.50f)) ||
        shoulderRatio >= 0.34f ||
        legsRatio >= 0.18f;
}

public static class SkinAnalyzer
{
    public static bool HasHumanSkin(
        this ISkinImageSampler frame,
        BoundingBox box,
        float minFraction = 0.08f,
        bool hasNearFace = false)
    {
        if (frame.Width < 4 || frame.Height < 4) return false;
        int left = Math.Clamp((int)box.X1, 0, frame.Width - 1);
        int top = Math.Clamp((int)box.Y1, 0, frame.Height - 1);
        int right = Math.Clamp((int)box.X2, left + 1, frame.Width);
        int bottom = Math.Clamp((int)box.Y2, top + 1, frame.Height);

        int regionW = right - left;
        int regionH = bottom - top;
        if (regionW < 4 || regionH < 4) return false;

        int stepX = Math.Max(1, regionW / 14);
        int stepY = Math.Max(1, regionH / 14);

        int skinCount = 0;
        int onionCount = 0;
        int totalSampled = 0;

        for (int y = top; y < bottom; y += stepY)
        {
            for (int x = left; x < right; x += stepX)
            {
                var (r, g, b) = frame.GetRgb(x, y);
                if (IsRedOnionPixel(r, g, b)) onionCount++;
                if (IsSkinPixel(r, g, b))
                {
                    skinCount++;
                }
                totalSampled++;
            }
        }

        if (totalSampled == 0) return false;
        if ((float)onionCount / totalSampled > 0.20f && !hasNearFace) return false;

        float skinFraction = (float)skinCount / totalSampled;
        float requiredFraction = hasNearFace ? 0.04f : minFraction;
        return skinFraction >= requiredFraction;
    }

    public static float GetSkinFraction(this ISkinImageSampler frame, BoundingBox box)
    {
        if (frame.Width < 4 || frame.Height < 4) return 0f;
        int left = Math.Clamp((int)box.X1, 0, frame.Width - 1);
        int top = Math.Clamp((int)box.Y1, 0, frame.Height - 1);
        int right = Math.Clamp((int)box.X2, left + 1, frame.Width);
        int bottom = Math.Clamp((int)box.Y2, top + 1, frame.Height);

        int regionW = right - left;
        int regionH = bottom - top;
        if (regionW < 4 || regionH < 4) return 0f;

        int stepX = Math.Max(1, regionW / 14);
        int stepY = Math.Max(1, regionH / 14);

        int skinCount = 0;
        int totalSampled = 0;

        for (int y = top; y < bottom; y += stepY)
        {
            for (int x = left; x < right; x += stepX)
            {
                var (r, g, b) = frame.GetRgb(x, y);
                if (IsSkinPixel(r, g, b))
                {
                    skinCount++;
                }
                totalSampled++;
            }
        }

        return totalSampled == 0 ? 0f : (float)skinCount / totalSampled;
    }

    private static bool IsRedOnionPixel(byte r, byte g, byte b) =>
        r is >= 110 and <= 220 && g is >= 20 and <= 85 && b is >= 20 and <= 95 && (r - g) > 65;

    public static bool IsWarmOrDeepSkinPixel(byte r, byte g, byte b)
    {
        if (IsRedOnionPixel(r, g, b)) return false;
        int maxC = Math.Max(r, Math.Max(g, b));
        int minC = Math.Min(r, Math.Min(g, b));
        int chroma = maxC - minC;
        if (chroma < 8) return false;

        int cb = (int)(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f);
        int cr = (int)(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f);

        // 1. Standard warm + golden stage-lit skin (rejects burgundy/magenta fabrics where B far exceeds G)
        bool isWarmSkin = r > 32 && g > 20 && b > 14 &&
            chroma >= 14 &&
            r > g && r > b && (r - g) >= 6 && b <= g + 12 &&
            cb is >= 70 and <= 132 &&
            cr is >= 132 and <= 188 &&
            (cr <= 176 || (r > 90 && (r - g) >= 16 && (r - b) >= 28));

        // 1b. Soft pink / cool stage-lit skin (rejects gray, white, blue, and purple cloth)
        bool isSoftPinkSkin = r > 100 && g > 70 && b > 70 &&
            chroma >= 14 &&
            r >= g + 12 && r >= b + 6 && b <= g + 24 &&
            cb is >= 118 and <= 134 &&
            cr is >= 134 and <= 172;

        // 2. Deep melanin / low-light skin cluster (dim indoor lighting)
        bool isDeepSkin = r is >= 24 and <= 75 && g is >= 14 and <= 55 && b is >= 10 and <= 45 &&
            chroma >= 8 &&
            r > g && r > b && (r - g) >= 4 && (r - b) >= 8 && b <= g + 6 &&
            cb is >= 78 and <= 132 &&
            cr is >= 131 and <= 176;

        return isWarmSkin || isSoftPinkSkin || isDeepSkin;
    }

    public static bool IsHumanSkinPixel(byte r, byte g, byte b)
    {
        if (IsWarmOrDeepSkinPixel(r, g, b)) return true;
        if (IsRedOnionPixel(r, g, b)) return false;
        int maxC = Math.Max(r, Math.Max(g, b));
        int minC = Math.Min(r, Math.Min(g, b));
        int chroma = maxC - minC;
        // Reject neutral grays, white walls, silver furniture, and dark shadows
        if (chroma < 14) return false;

        int cb = (int)(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f);
        int cr = (int)(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f);

        // 3. Cool / neon / ambient lit human skin (rejects navy, indigo, blue, and lavender fabrics)
        return r > 40 && g > 28 && b > 24 &&
            cb is >= 84 and <= 138 &&
            cr is >= 128 and <= 168 &&
            r >= g * 0.90f &&
            b <= r + 14 &&
            b <= g + 18 &&
            !(g > r + 8 && g > b + 8);
    }

    private static bool IsSkinPixel(byte r, byte g, byte b) => IsHumanSkinPixel(r, g, b);

    public static bool HasLikelyMaleFacialHair(
        this ISkinImageSampler frame,
        BoundingBox faceBox,
        float faceConfidence)
    {
        if (faceConfidence >= 0.75f || faceBox.Width < 36f || faceBox.Height < 36f) return false;
        int bW = frame.Width;
        int bH = frame.Height;
        if (bW < 8 || bH < 8) return false;

        float x1 = faceBox.X1;
        float y1 = faceBox.Y1;
        float fw = faceBox.Width;
        float fh = faceBox.Height;

        int ckLeft = Math.Clamp((int)(x1 + fw * 0.22f), 0, bW - 1);
        int ckRight = Math.Clamp((int)(x1 + fw * 0.78f), ckLeft + 1, bW);
        int ckTop = Math.Clamp((int)(y1 + fh * 0.25f), 0, bH - 1);
        int ckBot = Math.Clamp((int)(y1 + fh * 0.52f), ckTop + 1, bH);
        if (ckRight - ckLeft < 4 || ckBot - ckTop < 4) return false;

        int ckStepX = Math.Max(1, (ckRight - ckLeft) / 16);
        int ckStepY = Math.Max(1, (ckBot - ckTop) / 10);
        var cheekLumas = new List<float>(160);
        var cheekCrs = new List<float>(160);
        for (int cy = ckTop; cy < ckBot; cy += ckStepY)
        {
            for (int cx = ckLeft; cx < ckRight; cx += ckStepX)
            {
                var (r, g, b) = frame.GetRgb(cx, cy);
                cheekLumas.Add(0.299f * r + 0.587f * g + 0.114f * b);
                cheekCrs.Add(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f);
            }
        }
        if (cheekLumas.Count < 8) return false;
        cheekLumas.Sort();
        cheekCrs.Sort();
        float refY = cheekLumas[(int)((cheekLumas.Count - 1) * 0.65f)];
        float refCr = cheekCrs[cheekCrs.Count / 2];
        if (refY < 35f) return false;

        float HairFrac(float lFrac, float rFrac, float tFrac, float bFrac)
        {
            int zl = Math.Clamp((int)(x1 + fw * lFrac), 0, bW - 1);
            int zr = Math.Clamp((int)(x1 + fw * rFrac), zl + 1, bW);
            int zt = Math.Clamp((int)(y1 + fh * tFrac), 0, bH - 1);
            int zb = Math.Clamp((int)(y1 + fh * bFrac), zt + 1, bH);
            if (zr - zl < 4 || zb - zt < 3) return 0f;
            int sx = Math.Max(1, (zr - zl) / 16);
            int sy = Math.Max(1, (zb - zt) / 10);
            int hair = 0;
            int total = 0;
            for (int yy = zt; yy < zb; yy += sy)
            {
                for (int xx = zl; xx < zr; xx += sx)
                {
                    var (r, g, b) = frame.GetRgb(xx, yy);
                    float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                    float cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f;
                    if (luma < refY * 0.72f && cr < refCr - 4.0f) hair++;
                    total++;
                }
            }
            return total > 0 ? (float)hair / total : 0f;
        }

        float stHair = HairFrac(0.26f, 0.74f, 0.55f, 0.76f);
        float bdHair = HairFrac(0.24f, 0.76f, 0.72f, 0.98f);
        return ExposureAndFacialHairRules.HasLikelyMaleFacialHair(faceConfidence, stHair, bdHair);
    }

    public static bool HasExposedFemaleNeckToAnkle(
        this ISkinImageSampler frame,
        BoundingBox faceBox,
        BoundingBox? personBox,
        IReadOnlyList<BoundingBox> otherFaces)
    {
        int bW = frame.Width;
        int bH = frame.Height;
        if (bW < 8 || bH < 8) return false;
        float fw = Math.Max(faceBox.Width, 1f);
        float fh = Math.Max(faceBox.Height, 1f);
        float fcx = faceBox.CenterX;
        float fy2 = faceBox.Y2;

        int fl = Math.Clamp((int)(faceBox.X1 + fw * 0.22f), 0, bW - 1);
        int fr = Math.Clamp((int)(faceBox.X2 - fw * 0.22f), fl + 1, bW);
        int ft = Math.Clamp((int)(faceBox.Y1 + fh * 0.22f), 0, bH - 1);
        int fb = Math.Clamp((int)(faceBox.Y2 - fh * 0.20f), ft + 1, bH);
        if (fr - fl < 4 || fb - ft < 4) return false;

        int fStepX = Math.Max(1, (fr - fl) / 14);
        int fStepY = Math.Max(1, (fb - ft) / 14);
        var refYs = new List<float>(196);
        var refCbs = new List<float>(196);
        var refCrs = new List<float>(196);
        for (int fy = ft; fy < fb; fy += fStepY)
        {
            for (int fx = fl; fx < fr; fx += fStepX)
            {
                var (r, g, b) = frame.GetRgb(fx, fy);
                if (IsWarmOrDeepSkinPixel(r, g, b))
                {
                    refYs.Add(0.299f * r + 0.587f * g + 0.114f * b);
                    refCbs.Add(-0.1687f * r - 0.3313f * g + 0.5000f * b + 128f);
                    refCrs.Add(0.5000f * r - 0.4187f * g - 0.0813f * b + 128f);
                }
            }
        }
        if (refYs.Count < 8) return false;
        refYs.Sort(); refCbs.Sort(); refCrs.Sort();
        float refY = refYs[refYs.Count / 2];
        float refCb = refCbs[refCbs.Count / 2];
        float refCr = refCrs[refCrs.Count / 2];

        float clampLeft = personBox?.X1 ?? 0f;
        float clampRight = personBox?.X2 ?? bW;
        float torsoBottom = personBox is { } pb && pb.Y2 > fy2 + fh * 0.25f
            ? pb.Y2
            : Math.Min(bH, fy2 + fh * 1.5f);

        float ZoneMatchFrac(float zx1, float zy1, float zx2, float zy2, float maxY)
        {
            int zl = Math.Clamp((int)Math.Max(zx1, clampLeft), 0, bW - 1);
            int zr = Math.Clamp((int)Math.Min(zx2, clampRight), 0, bW);
            int zt = Math.Clamp((int)zy1, 0, bH - 1);
            int zb = Math.Clamp((int)Math.Min(zy2, maxY), 0, bH);
            if (zr - zl < 6 || zb - zt < 6) return 0f;

            int sx = Math.Max(1, (zr - zl) / 16);
            int sy = Math.Max(1, (zb - zt) / 16);
            int matched = 0;
            int total = 0;
            for (int yy = zt; yy < zb; yy += sy)
            {
                for (int xx = zl; xx < zr; xx += sx)
                {
                    bool insideOtherFace = false;
                    for (int i = 0; i < otherFaces.Count; i++)
                    {
                        var of = otherFaces[i];
                        if (xx >= of.X1 - 6f && xx <= of.X2 + 6f && yy >= of.Y1 - 6f && yy <= of.Y2 + 6f)
                        {
                            insideOtherFace = true;
                            break;
                        }
                    }
                    if (!insideOtherFace)
                    {
                        var (r, g, b) = frame.GetRgb(xx, yy);
                        if (IsWarmOrDeepSkinPixel(r, g, b))
                        {
                            float yLuma = 0.299f * r + 0.587f * g + 0.114f * b;
                            float cb = -0.1687f * r - 0.3313f * g + 0.5000f * b + 128f;
                            float cr = 0.5000f * r - 0.4187f * g - 0.0813f * b + 128f;
                            if (MathF.Abs(cb - refCb) + MathF.Abs(cr - refCr) <= 22f &&
                                MathF.Abs(yLuma - refY) <= 62f)
                            {
                                matched++;
                            }
                        }
                    }
                    total++;
                }
            }
            return total >= 4 ? (float)matched / total : 0f;
        }

        float neck = ZoneMatchFrac(fcx - fw * 0.25f, fy2 + fh * 0.10f, fcx + fw * 0.25f, fy2 + fh * 0.38f, torsoBottom);
        float vneck = ZoneMatchFrac(fcx - fw * 0.22f, fy2 + fh * 0.38f, fcx + fw * 0.22f, fy2 + fh * 1.05f, torsoBottom);
        float deepv = ZoneMatchFrac(fcx - fw * 0.20f, fy2 + fh * 0.58f, fcx + fw * 0.20f, fy2 + fh * 1.10f, torsoBottom);
        float shldrBase = fh >= 42f
            ? Math.Max(
                ZoneMatchFrac(fcx - fw * 1.25f, fy2 + fh * 0.32f, fcx - fw * 0.58f, fy2 + fh * 1.25f, torsoBottom),
                ZoneMatchFrac(fcx + fw * 0.58f, fy2 + fh * 0.32f, fcx + fw * 1.25f, fy2 + fh * 1.25f, torsoBottom))
            : 0f;
        float shldrExt = fh >= 120f
            ? Math.Max(
                ZoneMatchFrac(fcx - fw * 1.15f, fy2 + fh * 0.45f, fcx - fw * 0.35f, fy2 + fh * 1.60f, Math.Max(torsoBottom, Math.Min(bH, fy2 + fh * 1.65f))),
                ZoneMatchFrac(fcx + fw * 0.35f, fy2 + fh * 0.45f, fcx + fw * 1.15f, fy2 + fh * 1.60f, Math.Max(torsoBottom, Math.Min(bH, fy2 + fh * 1.65f))))
            : 0f;
        float shldr = Math.Max(shldrBase, shldrExt);
        float legs = personBox is { } lp && (lp.Y2 - fy2) >= fh * 2.5f
            ? ZoneMatchFrac(lp.X1 + lp.Width * 0.12f, fy2 + fh * 2.8f, lp.X2 - lp.Width * 0.12f, lp.Y2, lp.Y2)
            : 0f;

        return ExposureAndFacialHairRules.IsFemaleExposedNeckToAnkle(neck, vneck, deepv, shldr, legs);
    }

    public static bool IsPortraitLetterboxed(this ISkinImageSampler frame)
    {
        int bW = frame.Width;
        int bH = frame.Height;
        if (bW < 64 || bH <= 600 || (float)bH / bW <= 1.35f) return false;

        float DarkFrac(float y0Frac, float y1Frac)
        {
            int y0 = Math.Clamp((int)(bH * y0Frac), 0, bH - 1);
            int y1 = Math.Clamp((int)(bH * y1Frac), y0, bH - 1);
            int x0 = Math.Clamp((int)(bW * 0.12f), 0, bW - 1);
            int x1 = Math.Clamp((int)(bW * 0.88f), x0, bW - 1);
            int dark = 0;
            int total = 0;
            for (int ri = 0; ri < 6; ri++)
            {
                int y = y0 + ((y1 - y0) * ri) / 5;
                for (int ci = 0; ci < 8; ci++)
                {
                    int x = x0 + ((x1 - x0) * ci) / 7;
                    var (r, g, b) = frame.GetRgb(x, y);
                    if (Math.Max(r, Math.Max(g, b)) <= 42) dark++;
                    total++;
                }
            }
            return total > 0 ? (float)dark / total : 0f;
        }

        return DarkFrac(0.06f, 0.22f) >= 0.80f && DarkFrac(0.72f, 0.88f) >= 0.80f;
    }

    public static float? ComputeMeanVisualLuma(this ISkinImageSampler frame)
    {
        if (frame.Width < 8 || frame.Height < 8) return null;
        Span<float> lumas = stackalloc float[256];
        int idx = 0;
        float sum = 0f;
        for (int r = 0; r < 16; r++)
        {
            int y = Math.Clamp(r * frame.Height / 16, 0, frame.Height - 1);
            for (int c = 0; c < 16; c++)
            {
                int x = Math.Clamp(c * frame.Width / 16, 0, frame.Width - 1);
                var (red, green, blue) = frame.GetRgb(x, y);
                float luma = 0.299f * red + 0.587f * green + 0.114f * blue;
                lumas[idx++] = luma;
                sum += luma;
            }
        }
        return MobileClipIntimateRules.HasVisualContent(lumas) ? sum / lumas.Length : null;
    }

    public static bool IsRegionMostlyDark(this ISkinImageSampler frame, int left, int top, int width, int height)
    {
        if (frame.Width < 8 || frame.Height < 8 || width < 8 || height < 8) return false;
        int x0 = Math.Clamp(left, 0, frame.Width - 1);
        int y0 = Math.Clamp(top, 0, frame.Height - 1);
        int rw = Math.Min(width, frame.Width - x0);
        int rh = Math.Min(height, frame.Height - y0);
        if (rw < 8 || rh < 8) return false;

        Span<float> lumas = stackalloc float[64];
        int idx = 0;
        for (int r = 1; r <= 8; r++)
        {
            int y = Math.Clamp(y0 + rh * r / 9, 0, frame.Height - 1);
            for (int c = 1; c <= 8; c++)
            {
                int x = Math.Clamp(x0 + rw * c / 9, 0, frame.Width - 1);
                var (red, green, blue) = frame.GetRgb(x, y);
                lumas[idx++] = 0.299f * red + 0.587f * green + 0.114f * blue;
            }
        }
        return !MobileClipIntimateRules.HasVisualContent(lumas);
    }

    public static float FindMediaContainerBottom(
        this ISkinImageSampler frame,
        float minBottomY,
        BoundingBox anchorBox)
    {
        int bWidth = frame.Width;
        int bHeight = frame.Height;
        int checkYStart = Math.Clamp((int)(minBottomY + 12f), 0, Math.Max(0, bHeight - 1));
        if (checkYStart >= bHeight - 8) return bHeight;

        float halfSpan = Math.Max(Math.Max(anchorBox.Width * 0.8f, bWidth * 0.30f), 40f);
        int sampleLeft = Math.Clamp((int)(anchorBox.CenterX - halfSpan), 0, Math.Max(0, bWidth - 1));
        int sampleRight = Math.Clamp((int)(anchorBox.CenterX + halfSpan), 0, Math.Max(0, bWidth - 1));
        if (sampleRight <= sampleLeft) return bHeight;
        int step = Math.Max(1, (sampleRight - sampleLeft) / 10);

        int consecutiveUiRows = 0;
        int firstBandY = -1;

        for (int y = checkYStart; y < bHeight - 4; y += 3)
        {
            int uiBgCount = 0;
            int lightUiCount = 0;
            int actionBtnCount = 0;
            int total = 0;
            int minR = 255, maxR = 0;
            int minG = 255, maxG = 0;
            int minB = 255, maxB = 0;

            for (int x = sampleLeft; x <= sampleRight; x += step)
            {
                var (r, g, b) = frame.GetRgb(x, y);
                if (r < minR) minR = r; if (r > maxR) maxR = r;
                if (g < minG) minG = g; if (g > maxG) maxG = g;
                if (b < minB) minB = b; if (b > maxB) maxB = b;

                bool isPureBlackBar = r <= 12 && g <= 12 && b <= 12;
                bool isDarkUi = r is >= 20 and <= 52 && g is >= 20 and <= 52 && b is >= 20 and <= 56 &&
                    Math.Abs(r - g) <= 5 && Math.Abs(g - b) <= 5;
                bool isLightUi = r >= 242 && g >= 242 && b >= 242;
                bool isActionBtn = b > 190 && b > r + 38 && b > g + 20;

                if (isPureBlackBar || isDarkUi || isLightUi) uiBgCount++;
                if (isLightUi) lightUiCount++;
                if (isActionBtn) actionBtnCount++;
                total++;
            }

            bool isUniformRow = (maxR - minR <= 8) && (maxG - minG <= 8) && (maxB - minB <= 8);
            bool matchesBoundary = total > 0 &&
                ((isUniformRow && (float)uiBgCount / total >= 0.80f) || (float)actionBtnCount / total >= 0.80f);
            // Floating white headline/caption banner inside a photo does not span to screen edges in dark-mode feeds
            if (matchesBoundary && lightUiCount > uiBgCount / 2 && bWidth > 20)
            {
                var (lr, lg, lb) = frame.GetRgb(6, y);
                var (rr, rg, rb) = frame.GetRgb(bWidth - 7, y);
                bool leftIsLight = lr >= 235 && lg >= 235 && lb >= 235;
                bool rightIsLight = rr >= 235 && rg >= 235 && rb >= 235;
                if (!leftIsLight || !rightIsLight) matchesBoundary = false;
            }
            if (matchesBoundary)
            {
                if (consecutiveUiRows == 0) firstBandY = y;
                consecutiveUiRows++;
                if (consecutiveUiRows >= 3)
                {
                    // Look ahead up to 280px inside subject column: if bare skin resumes below a mid-photo banner, keep scanning
                    int colL = Math.Clamp((int)anchorBox.X1, 0, bWidth - 1);
                    int colR = Math.Clamp((int)anchorBox.X2, colL + 1, bWidth);
                    int lookEnd = Math.Min(bHeight - 4, firstBandY + 280);
                    int colStepX = Math.Max(1, (colR - colL) / 14);
                    bool skinResumesBelowBanner = false;
                    for (int ly = firstBandY + 12; ly < lookEnd - 12; ly += 24)
                    {
                        int stripEnd = Math.Min(ly + 24, lookEnd);
                        int sk = 0;
                        int tot = 0;
                        for (int py = ly; py < stripEnd; py += 4)
                        {
                            for (int px = colL; px < colR; px += colStepX)
                            {
                                var (sr, sg, sb) = frame.GetRgb(px, py);
                                if (IsWarmOrDeepSkinPixel(sr, sg, sb)) sk++;
                                tot++;
                            }
                        }
                        if (tot >= 8 && (float)sk / tot >= 0.18f)
                        {
                            skinResumesBelowBanner = true;
                            break;
                        }
                    }
                    if (skinResumesBelowBanner)
                    {
                        consecutiveUiRows = 0;
                        firstBandY = -1;
                    }
                    else
                    {
                        return firstBandY;
                    }
                }
            }
            else
            {
                consecutiveUiRows = 0;
                firstBandY = -1;
            }
        }
        return bHeight;
    }

    public static LegExtent? FindExposedLegExtent(
        this ISkinImageSampler frame,
        BoundingBox torsoBox,
        float maxBottomY)
    {
        int bWidth = frame.Width;
        int bHeight = frame.Height;
        if (bWidth < 8 || bHeight < 16) return null;

        int startY = Math.Clamp((int)torsoBox.Y2, 0, bHeight - 1);
        int endY = Math.Clamp((int)maxBottomY, startY, bHeight);
        if (endY - startY < 16) return null;

        int scanLeft = Math.Clamp((int)(torsoBox.X1 - torsoBox.Width * 0.30f), 0, bWidth - 1);
        int scanRight = Math.Clamp((int)(torsoBox.X2 + torsoBox.Width * 0.35f), scanLeft + 1, bWidth);
        int scanW = scanRight - scanLeft;
        if (scanW < 8) return null;

        const int bandH = 24;
        int stepX = Math.Max(1, scanW / 24);
        const int stepY = 4;

        int minSkinX = int.MaxValue;
        int maxSkinX = int.MinValue;
        int maxSkinY = -1;
        bool foundAny = false;
        int consecutiveMisses = 0;

        for (int y = startY; y < endY; y += bandH)
        {
            int bandEnd = Math.Min(y + bandH, endY);
            int skinCount = 0;
            int warmSkinCount = 0;
            int total = 0;
            int bandMinX = int.MaxValue;
            int bandMaxX = int.MinValue;
            int warmMinX = int.MaxValue;
            int warmMaxX = int.MinValue;

            for (int py = y; py < bandEnd; py += stepY)
            {
                for (int px = scanLeft; px < scanRight; px += stepX)
                {
                    var (r, g, b) = frame.GetRgb(px, py);
                    if (IsHumanSkinPixel(r, g, b))
                    {
                        skinCount++;
                        if (px < bandMinX) bandMinX = px;
                        if (px > bandMaxX) bandMaxX = px;
                        if (IsWarmOrDeepSkinPixel(r, g, b))
                        {
                            warmSkinCount++;
                            if (px < warmMinX) warmMinX = px;
                            if (px > warmMaxX) warmMaxX = px;
                        }
                    }
                    total++;
                }
            }

            float frac = total > 0 ? (float)skinCount / total : 0f;
            float warmFrac = total > 0 ? (float)warmSkinCount / total : 0f;
            bool bridgedResume = consecutiveMisses >= 3
                ? warmSkinCount >= 4 && warmFrac >= 0.08f
                : skinCount >= 3 && frac >= 0.05f;
            if (bridgedResume)
            {
                foundAny = true;
                int hitMinX = consecutiveMisses >= 3 ? warmMinX : bandMinX;
                int hitMaxX = consecutiveMisses >= 3 ? warmMaxX : bandMaxX;
                consecutiveMisses = 0;
                if (hitMinX < minSkinX) minSkinX = hitMinX;
                if (hitMaxX > maxSkinX) maxSkinX = hitMaxX;
                maxSkinY = bandEnd;
            }
            else
            {
                consecutiveMisses++;
                if (consecutiveMisses >= 10) break;
            }
        }

        if (!foundAny || maxSkinY <= startY) return null;
        return new LegExtent(
            Left: Math.Max(0f, minSkinX),
            Right: Math.Min(bWidth, maxSkinX),
            Bottom: Math.Min(bHeight, maxSkinY));
    }

    public static bool IsLikelySyntheticOrAnimation(
        this ISkinImageSampler frame,
        BoundingBox box,
        bool hasConfidentRealFace = false)
    {
        int bWidth = frame.Width;
        int bHeight = frame.Height;
        if (bWidth < 32 || bHeight < 32) return false;

        int ix1 = Math.Clamp((int)box.X1, 0, bWidth - 2);
        int iy1 = Math.Clamp((int)box.Y1, 0, bHeight - 2);
        int ix2 = Math.Clamp((int)box.X2, ix1 + 2, bWidth);
        int iy2 = Math.Clamp((int)box.Y2, iy1 + 2, bHeight);
        int iw = ix2 - ix1;
        int ih = iy2 - iy1;
        if (iw < 12 || ih < 12) return false;

        int stepX = Math.Max(1, iw / 16);
        int stepY = Math.Max(1, ih / 16);
        int flatPairs = 0;
        int totalPairs = 0;
        var quantizedColors = new HashSet<int>(64);

        for (int y = iy1; y < iy2 - 1; y += stepY)
        {
            for (int x = ix1; x < ix2 - 1; x += stepX)
            {
                var (r, g, b) = frame.GetRgb(x, y);
                if (Math.Max(r, Math.Max(g, b)) > 5)
                {
                    quantizedColors.Add(((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4));
                    var (rr, gr, br) = frame.GetRgb(x + 1, y);
                    if (Math.Max(rr, Math.Max(gr, br)) > 5)
                    {
                        int diffH = Math.Abs(r - rr) + Math.Abs(g - gr) + Math.Abs(b - br);
                        if (diffH <= 2) flatPairs++;
                        totalPairs++;
                    }
                    var (rb, gb, bb) = frame.GetRgb(x, y + 1);
                    if (Math.Max(rb, Math.Max(gb, bb)) > 5)
                    {
                        int diffV = Math.Abs(r - rb) + Math.Abs(g - gb) + Math.Abs(b - bb);
                        if (diffV <= 2) flatPairs++;
                        totalPairs++;
                    }
                }
            }
        }

        float insideFlatRatio = totalPairs > 0 ? (float)flatPairs / totalPairs : 0f;
        int uniqueColors = quantizedColors.Count;

        int padX = Math.Max((int)(iw * 0.35f), 16);
        int padY = Math.Max((int)(ih * 0.25f), 16);
        int ox1 = Math.Clamp(ix1 - padX, 0, bWidth - 2);
        int oy1 = Math.Clamp(iy1 - padY, 0, bHeight - 2);
        int ox2 = Math.Clamp(ix2 + padX, ox1 + 2, bWidth);
        int oy2 = Math.Clamp(iy2 + padY, oy1 + 2, bHeight);

        (byte R, byte G, byte B)[] corners =
        [
            frame.GetRgb(ox1, oy1),
            frame.GetRgb(ox2 - 1, oy1),
            frame.GetRgb(ox1, oy2 - 1),
            frame.GetRgb(ox2 - 1, oy2 - 1)
        ];
        var refPixel = corners[0];
        foreach (var c in corners)
        {
            if (Math.Max(c.R, Math.Max(c.G, c.B)) > 5)
            {
                refPixel = c;
                break;
            }
        }

        int oStepX = Math.Max(1, (ox2 - ox1) / 22);
        int oStepY = Math.Max(1, (oy2 - oy1) / 22);
        int zeroDiffCount = 0;
        int zeroDiffTotal = 0;
        int domBgCount = 0;
        int domBgTotal = 0;

        for (int oy = oy1; oy < oy2; oy += oStepY)
        {
            for (int ox = ox1; ox < ox2 - 1; ox += oStepX)
            {
                var (r, g, b) = frame.GetRgb(ox, oy);
                if (Math.Max(r, Math.Max(g, b)) > 5)
                {
                    domBgTotal++;
                    if (Math.Abs(r - refPixel.R) <= 10 && Math.Abs(g - refPixel.G) <= 10 && Math.Abs(b - refPixel.B) <= 10)
                    {
                        domBgCount++;
                    }
                    var (r2, g2, b2) = frame.GetRgb(ox + 1, oy);
                    if (Math.Max(r2, Math.Max(g2, b2)) > 5)
                    {
                        zeroDiffTotal++;
                        if (r == r2 && g == g2 && b == b2)
                        {
                            zeroDiffCount++;
                        }
                    }
                }
            }
        }

        float outerZeroDiffRatio = zeroDiffTotal > 0 ? (float)zeroDiffCount / zeroDiffTotal : 0f;
        float outerDominantBgRatio = domBgTotal > 0 ? (float)domBgCount / domBgTotal : 0f;

        // Sample left and right outer side strips strictly at subject height [iy1..iy2)
        int sideStepY = Math.Max(1, ih / 22);

        (float ZeroRatio, float Top2Ratio, int UniqueColors)? EvaluateSideStrips(
            int leftStart, int leftEnd, int rightStart, int rightEnd, bool requireBothSides = false)
        {
            var bins = new Dictionary<int, int>(32);
            int leftSamples = 0;
            int rightSamples = 0;
            int zCount = 0;
            int zTotal = 0;

            static bool IsDarkUiChrome(byte r, byte g, byte b)
            {
                int maxC = Math.Max(r, Math.Max(g, b));
                int minC = Math.Min(r, Math.Min(g, b));
                return maxC <= 54 && (maxC - minC) <= 8;
            }

            void SampleStrip(int stripStart, int stripEnd, bool isLeft)
            {
                int stripW = stripEnd - stripStart;
                if (stripW < 8) return;
                int stripStepX = Math.Max(1, stripW / 14);
                for (int sy = iy1; sy < iy2; sy += sideStepY)
                {
                    for (int sx = stripStart; sx < stripEnd - 1; sx += stripStepX)
                    {
                        var (r, g, b) = frame.GetRgb(sx, sy);
                        if (!IsDarkUiChrome(r, g, b))
                        {
                            if (isLeft) leftSamples++; else rightSamples++;
                            int q = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4);
                            bins[q] = bins.TryGetValue(q, out int prev) ? prev + 1 : 1;
                            var (r2, g2, b2) = frame.GetRgb(sx + 1, sy);
                            if (!IsDarkUiChrome(r2, g2, b2))
                            {
                                zTotal++;
                                if (r == r2 && g == g2 && b == b2) zCount++;
                            }
                        }
                    }
                }
            }

            SampleStrip(leftStart, leftEnd, isLeft: true);
            SampleStrip(rightStart, rightEnd, isLeft: false);
            int samples = leftSamples + rightSamples;
            if (samples < 24 || zTotal < 16) return null;
            if (requireBothSides && (leftSamples < 12 || rightSamples < 12)) return null;
            float zRatio = (float)zCount / zTotal;
            int top2Sum = bins.Values.OrderByDescending(v => v).Take(2).Sum();
            float top2Ratio = (float)top2Sum / samples;
            return (zRatio, top2Ratio, bins.Count);
        }

        (float ZeroRatio, float Top2Ratio, int UniqueColors)? farSideMetrics = null;
        if (iw < (int)(bWidth * 0.45f))
        {
            int armSkip = Math.Max((int)(iw * 0.50f), 60);
            int farReach = Math.Max((int)(iw * 1.80f), 220);
            farSideMetrics = EvaluateSideStrips(
                leftStart: Math.Max(0, ix1 - farReach),
                leftEnd: Math.Max(0, ix1 - armSkip),
                rightStart: Math.Min(bWidth, ix2 + armSkip),
                rightEnd: Math.Min(bWidth, ix2 + farReach),
                requireBothSides: true);
        }
        var sideMetrics = farSideMetrics ?? EvaluateSideStrips(ox1, ix1, ix2, ox2);

        return SyntheticImageRules.IsLikelySynthetic(
            insideFlatRatio,
            uniqueColors,
            outerZeroDiffRatio,
            outerDominantBgRatio,
            sideMetrics?.ZeroRatio ?? 0f,
            sideMetrics?.Top2Ratio ?? 0f,
            sideMetrics?.UniqueColors ?? int.MaxValue,
            hasConfidentRealFace);
    }
}

public static class SyntheticImageRules
{
    public static bool IsLikelySynthetic(
        float insideFlatRatio,
        int insideUniqueColors,
        float outerZeroDiffRatio,
        float outerDominantBgRatio,
        float sideZeroDiffRatio = 0f,
        float sideTop2BinRatio = 0f,
        int sideUniqueColors = int.MaxValue,
        bool hasConfidentRealFace = false)
    {
        if (insideFlatRatio >= 0.74f && insideUniqueColors <= 42) return true;
        if (!hasConfidentRealFace)
        {
            if (outerZeroDiffRatio >= 0.62f && outerDominantBgRatio >= 0.55f) return true;
            if (sideZeroDiffRatio >= 0.80f && sideTop2BinRatio >= 0.76f && sideUniqueColors <= 18) return true;
        }
        return false;
    }
}
