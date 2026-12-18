using System.Text.Json;
using System.Text.RegularExpressions;

namespace SaveGaze.Core;

public enum NuditySeverity
{
    None,
    Mild,
    Moderate,
    Severe,
    Extreme
}

public static class NuditySeverityExtensions
{
    public static bool IsBlocked(this NuditySeverity severity) =>
        severity is NuditySeverity.Severe or NuditySeverity.Extreme;
}

public sealed record SevereTitleEntry(
    string Key,
    string Title,
    string? ImdbId = null,
    string Severity = "severe"
);

public sealed record TiffaraTitleCandidate(
    string Id,
    string PrimaryTitle,
    string? OriginalTitle = null,
    int? StartYear = null,
    int VoteCount = 0
);

public abstract record SevereCheckState
{
    public sealed record Idle : SevereCheckState;
    public sealed record Loading(string Title) : SevereCheckState;
    public sealed record Blocked(SevereTitleEntry Entry) : SevereCheckState;
    public sealed record Allowed(string Key, long CachedAtMs) : SevereCheckState;
}

/// <summary>
/// Pure rules for resolving and blocking movies/series whose IMDb Parents Guide nudity
/// rating is Severe or Extreme (matching api.tiffara.com dominant-vote logic) across
/// desktop video players, streaming apps, and browsers.
/// </summary>
public static partial class SevereNudityRules
{
    [GeneratedRegex(@"\b(tt\d{7,9})\b", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex ImdbIdRegex();

    [GeneratedRegex(@"(?:[?&])(?:q|query|search_query|s|k)=([^&#]+)", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex SearchParamRegex();

    [GeneratedRegex(@"/(?:watch|movie|movies|series|tv|show|shows|film|title)/([a-z0-9][a-z0-9\-_+]{2,80})", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex SlugPathRegex();

    [GeneratedRegex(
        @"\b(watch|stream|streaming|online|free|hd|fhd|uhd|4k|1080p|720p|480p|full|movie|movies|series|tv|show|shows|season\s*\d+|episode\s*\d+|s\d{1,2}e\d{1,3}|download|trailer|cast|review|reviews|imdb|tmdb|parents?\s*guide|parental\s*guide|nudity|scenes?|english|hindi|dual\s*audio|sub|subs|subbed|dub|dubbed|nuvio|stremio|netflix|hbo|prime|hotstar|yts|torrent|vlc|media|player|brave|chrome|edge|firefox)\b",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex NoiseWordsRegex();

    [GeneratedRegex(
        @"\b(watch|stream|streaming|movie|movies|series|episode|season|s\d{1,2}e\d{1,3}|imdb|tmdb|rottentomatoes|nuvio|stremio|cloudstream|netflix|primevideo|hbomax|max\.com|hotstar|disneyplus|hulu|appletv|fmovies|soap2day|hdtoday|mlsbd|moviebox|netmirror|cine|film|trailer|full\s+movie|1080p|720p|4k|parents?\s*guide|nudity)\b",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex MediaIntentRegex();

    [GeneratedRegex(@"(?:sex\s*(?:&|and)?\s*nudity|sexual\s+content|nudity)[\s:•\-–—|]{0,28}(?:severe|extreme)\b", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex SevereForwardRegex();

    [GeneratedRegex(@"\b(?:severe|extreme)[\s:•\-–—|]{0,24}(?:sex\s*(?:&|and)?\s*nudity|sexual\s+content|nudity)\b", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex SevereReverseRegex();

    [GeneratedRegex(@"[^a-z0-9]+", RegexOptions.CultureInvariant)]
    private static partial Regex NonAlphaNumRegex();

    [GeneratedRegex(@"[^\p{L}\p{N}\s:'&\-]", RegexOptions.CultureInvariant)]
    private static partial Regex NonTitleCharRegex();

    [GeneratedRegex(@"\s+", RegexOptions.CultureInvariant)]
    private static partial Regex MultiSpaceRegex();

    private static readonly HashSet<string> UiChromeStopwords = new(StringComparer.OrdinalIgnoreCase)
    {
        "play", "resume", "pause", "episodes", "episode", "season", "seasons", "addons", "addon",
        "library", "home", "search", "settings", "discover", "catalog", "cast", "similar",
        "more like this", "details", "overview", "trailers", "trailer", "parents guide",
        "parental guide", "content advisory", "nudity", "sex & nudity", "sexual content",
        "violence", "profanity", "alcohol", "frightening", "severe", "extreme", "moderate",
        "mild", "none", "back", "close", "share", "watchlist", "favorites", "download",
        "downloads", "streams", "sources", "subtitles", "audio", "quality", "auto", "nuvio",
        "stremio", "cloudstream", "youtube", "shorts", "subscriptions", "continue watching",
        "trending", "popular", "top rated", "movies", "series", "tv shows", "new releases", "skip",
        "next episode", "loading", "buffering", "hd", "4k", "hdr", "dolby", "atmos", "new tab"
    };

    private static readonly string[] StreamingProcessHints =
    [
        "nuvio", "stremio", "vlc", "mpv", "kodi", "plex", "jellyfin", "potplayer",
        "mpc-hc", "mpc-be", "wmplayer", "video.ui", "netflix", "primevideo",
        "disneyplus", "hotstar", "hulu", "crunchyroll"
    ];

    private static readonly string[] SearchOrMediaHostHints =
    [
        "imdb.", "themoviedb.", "rottentomatoes.", "letterboxd.", "justwatch.",
        "stremio", "nuvio", "google.", "bing.", "duckduckgo.", "youtube.", "youtu.be",
        "mlsbd", "moviebox", "netmirror"
    ];

    /// <summary>
    /// Built-in list of 52 IMDb Parents Guide verified Severe/Extreme nudity movies and series
    /// so blocking works in 0ms (offline too) alongside live api.tiffara.com checks and user entries.
    /// </summary>
    public static readonly IReadOnlyList<SevereTitleEntry> DefaultSevereNudityTitles =
    [
        new("game of thrones", "Game of Thrones", "tt0944947", "severe"),
        new("house of the dragon", "House of the Dragon", "tt11198330", "severe"),
        new("euphoria", "Euphoria", "tt8772296", "severe"),
        new("spartacus", "Spartacus", "tt1442449", "severe"),
        new("shameless", "Shameless", "tt1586680", "severe"),
        new("fifty shades of grey", "Fifty Shades of Grey", "tt2322441", "severe"),
        new("fifty shades darker", "Fifty Shades Darker", "tt4465564", "severe"),
        new("fifty shades freed", "Fifty Shades Freed", "tt4477536", "severe"),
        new("365 days", "365 Days", "tt10886166", "severe"),
        new("the wolf of wall street", "The Wolf of Wall Street", "tt0993846", "severe"),
        new("californication", "Californication", "tt0904208", "severe"),
        new("banshee", "Banshee", "tt2017109", "severe"),
        new("true blood", "True Blood", "tt0844441", "severe"),
        new("westworld", "Westworld", "tt0475784", "severe"),
        new("altered carbon", "Altered Carbon", "tt2261227", "severe"),
        new("sense8", "Sense8", "tt2431438", "severe"),
        new("sex life", "Sex/Life", "tt10839422", "severe"),
        new("sex education", "Sex Education", "tt7767422", "severe"),
        new("bridgerton", "Bridgerton", "tt8740790", "severe"),
        new("outlander", "Outlander", "tt3006802", "severe"),
        new("the witcher", "The Witcher", "tt5180504", "severe"),
        new("the boys", "The Boys", "tt1190634", "severe"),
        new("the tudors", "The Tudors", "tt0758790", "severe"),
        new("black sails", "Black Sails", "tt2375692", "severe"),
        new("narcos", "Narcos", "tt2707408", "severe"),
        new("the idol", "The Idol", "tt14954666", "severe"),
        new("normal people", "Normal People", "tt9059760", "severe"),
        new("babylon", "Babylon", "tt10640346", "severe"),
        new("poor things", "Poor Things", "tt14230458", "severe"),
        new("saltburn", "Saltburn", "tt17351924", "severe"),
        new("nymphomaniac", "Nymphomaniac", "tt1937390", "severe"),
        new("blue is the warmest colour", "Blue Is the Warmest Colour", "tt2278871", "severe"),
        new("eyes wide shut", "Eyes Wide Shut", "tt0120663", "severe"),
        new("basic instinct", "Basic Instinct", "tt0103772", "severe"),
        new("showgirls", "Showgirls", "tt0114436", "severe"),
        new("anora", "Anora", "tt28607951", "severe"),
        new("the dreamers", "The Dreamers", "tt0309987", "severe"),
        new("boogie nights", "Boogie Nights", "tt0118749", "severe"),
        new("the handmaiden", "The Handmaiden", "tt4016934", "severe"),
        new("the housemaid", "The Housemaid", "tt27543632", "severe"),
        new("hotel desire", "Hotel Desire", "tt2087807", "severe"),
        new("american pie", "American Pie", "tt0163651", "severe"),
        new("magic mike", "Magic Mike", "tt1915581", "severe"),
        new("dark desire", "Dark Desire", "tt11107074", "severe"),
        new("obsession", "Obsession", "tt15700704", "severe"),
        new("lady chatterleys lover", "Lady Chatterley's Lover", "tt14369780", "severe"),
        new("blonde", "Blonde", "tt1655389", "severe"),
        new("mirzapur", "Mirzapur", "tt6473300", "severe"),
        new("sacred games", "Sacred Games", "tt6077448", "severe"),
        new("gandi baat", "Gandi Baat", "tt8459296", "severe"),
        new("mastram", "Mastram", "tt12145966", "severe"),
        new("lust stories", "Lust Stories", "tt8439854", "severe")
    ];

    public static List<SevereTitleEntry> BuildActiveSevereTitles(IEnumerable<SevereTitleEntry>? customOrDiscovered)
    {
        var merged = new Dictionary<string, SevereTitleEntry>(StringComparer.OrdinalIgnoreCase);
        foreach (var entry in DefaultSevereNudityTitles)
        {
            merged[entry.Key] = entry;
        }
        if (customOrDiscovered != null)
        {
            foreach (var entry in customOrDiscovered)
            {
                string k = string.IsNullOrWhiteSpace(entry.Key) ? NormalizeTitleKey(entry.Title) : entry.Key.Trim().ToLowerInvariant();
                if (!string.IsNullOrWhiteSpace(k))
                {
                    merged[k] = entry with { Key = k };
                }
            }
        }
        return merged.Values.ToList();
    }

    public static bool IsStreamingOrVideoProcess(string procName)
    {
        if (string.IsNullOrWhiteSpace(procName)) return false;
        string lower = procName.Trim().ToLowerInvariant();
        return StreamingProcessHints.Any(h => lower.Contains(h, StringComparison.Ordinal)) ||
               ContentGuardLists.DesktopDrmProcessHints.Any(h => lower.Contains(h, StringComparison.Ordinal));
    }

    public static bool HasMediaIntent(string text) =>
        !string.IsNullOrWhiteSpace(text) && (ImdbIdRegex().IsMatch(text) || MediaIntentRegex().IsMatch(text));

    public static string? ExtractImdbId(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        var m = ImdbIdRegex().Match(text);
        return m.Success ? m.Groups[1].Value.ToLowerInvariant() : null;
    }

    public static bool DetectSevereNudityInUiText(string screenText)
    {
        if (string.IsNullOrWhiteSpace(screenText)) return false;
        return SevereForwardRegex().IsMatch(screenText) || SevereReverseRegex().IsMatch(screenText);
    }

    public static string NormalizeTitleKey(string rawTitle)
    {
        var norm = CommunitySkipRules.NormalizeTitle(rawTitle);
        string baseTitle = string.IsNullOrWhiteSpace(norm.BaseTitle) ? (rawTitle ?? "") : norm.BaseTitle;
        return NonAlphaNumRegex().Replace(baseTitle.ToLowerInvariant(), " ").Trim();
    }

    /// <summary>
    /// Parses `api.tiffara.com/titles/{imdbId}/parentsGuide` JSON using the exact
    /// dominant-vote algorithm for the `SEXUAL_CONTENT` / `NUDITY` / `SEX_NUDITY` category.
    /// </summary>
    public static NuditySeverity ParseParentsGuideNuditySeverity(string jsonStr)
    {
        if (string.IsNullOrWhiteSpace(jsonStr)) return NuditySeverity.None;
        try
        {
            using var doc = JsonDocument.Parse(jsonStr);
            if (!doc.RootElement.TryGetProperty("parentsGuide", out var pgArr) || pgArr.ValueKind != JsonValueKind.Array)
            {
                return NuditySeverity.None;
            }

            JsonElement? sexualObj = null;
            foreach (var item in pgArr.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object) continue;
                string cat = item.TryGetProperty("category", out var cEl) && cEl.ValueKind == JsonValueKind.String
                    ? (cEl.GetString() ?? "").Trim().ToUpperInvariant()
                    : "";
                if (cat is "SEXUAL_CONTENT" or "NUDITY" or "SEX_NUDITY")
                {
                    sexualObj = item;
                    break;
                }
            }
            if (sexualObj is null) return NuditySeverity.None;

            if (!sexualObj.Value.TryGetProperty("severityBreakdowns", out var breakdowns) ||
                breakdowns.ValueKind != JsonValueKind.Array)
            {
                return NuditySeverity.None;
            }

            int noneVotes = 0;
            string? bestLevel = null;
            int bestVotes = -1;

            foreach (var b in breakdowns.EnumerateArray())
            {
                if (b.ValueKind != JsonValueKind.Object) continue;
                if (!b.TryGetProperty("severityLevel", out var lvlEl) || lvlEl.ValueKind != JsonValueKind.String) continue;
                string level = (lvlEl.GetString() ?? "").Trim().ToLowerInvariant();
                int votes = b.TryGetProperty("voteCount", out var vEl) && vEl.ValueKind == JsonValueKind.Number && vEl.TryGetInt32(out int vi)
                    ? vi : 0;

                if (level == "none")
                {
                    noneVotes = votes;
                }
                else if (votes > bestVotes)
                {
                    bestVotes = votes;
                    bestLevel = level;
                }
            }

            if (bestLevel == null || bestVotes <= noneVotes) return NuditySeverity.None;
            return bestLevel switch
            {
                "extreme" => NuditySeverity.Extreme,
                "severe" => NuditySeverity.Severe,
                "moderate" => NuditySeverity.Moderate,
                "mild" => NuditySeverity.Mild,
                _ => NuditySeverity.None
            };
        }
        catch
        {
            return NuditySeverity.None;
        }
    }

    /// <summary>
    /// Parses `api.tiffara.com/search/titles?query=...` JSON response.
    /// </summary>
    public static List<TiffaraTitleCandidate> ParseTiffaraSearchCandidates(string jsonStr)
    {
        var result = new List<TiffaraTitleCandidate>();
        if (string.IsNullOrWhiteSpace(jsonStr)) return result;
        try
        {
            using var doc = JsonDocument.Parse(jsonStr);
            if (!doc.RootElement.TryGetProperty("titles", out var titlesArr) || titlesArr.ValueKind != JsonValueKind.Array)
            {
                return result;
            }

            foreach (var obj in titlesArr.EnumerateArray())
            {
                if (obj.ValueKind != JsonValueKind.Object) continue;
                string? id = obj.TryGetProperty("id", out var idEl) && idEl.ValueKind == JsonValueKind.String ? idEl.GetString() : null;
                string? primary = obj.TryGetProperty("primaryTitle", out var ptEl) && ptEl.ValueKind == JsonValueKind.String ? ptEl.GetString() : null;
                if (string.IsNullOrWhiteSpace(id) || !id.StartsWith("tt", StringComparison.OrdinalIgnoreCase) || string.IsNullOrWhiteSpace(primary))
                    continue;

                string? original = obj.TryGetProperty("originalTitle", out var otEl) && otEl.ValueKind == JsonValueKind.String ? otEl.GetString() : null;
                int? startYear = obj.TryGetProperty("startYear", out var yrEl) && yrEl.ValueKind == JsonValueKind.Number && yrEl.TryGetInt32(out int y) ? y : null;
                int voteCount = 0;
                if (obj.TryGetProperty("rating", out var rObj) && rObj.ValueKind == JsonValueKind.Object &&
                    rObj.TryGetProperty("voteCount", out var vcEl) && vcEl.ValueKind == JsonValueKind.Number && vcEl.TryGetInt32(out int vc))
                {
                    voteCount = vc;
                }

                result.Add(new TiffaraTitleCandidate(id, primary, original, startYear, voteCount));
            }
        }
        catch { }
        return result;
    }

    public static TiffaraTitleCandidate? MatchBestTiffaraCandidate(
        string queryTitle,
        int? queryYear,
        IReadOnlyList<TiffaraTitleCandidate> candidates)
    {
        if (string.IsNullOrWhiteSpace(queryTitle) || candidates.Count == 0) return null;
        string target = NormalizeTitleKey(queryTitle);
        if (target.Length < 2) return null;

        var exactMatches = candidates.Where(cand =>
        {
            string p = NormalizeTitleKey(cand.PrimaryTitle);
            string o = string.IsNullOrWhiteSpace(cand.OriginalTitle) ? "" : NormalizeTitleKey(cand.OriginalTitle);
            return p == target || (!string.IsNullOrEmpty(o) && o == target);
        }).ToList();

        if (exactMatches.Count == 0) return null;

        return exactMatches.MaxBy(cand =>
        {
            long yearBonus = queryYear.HasValue && cand.StartYear == queryYear.Value ? 10_000_000L : 0L;
            return yearBonus + cand.VoteCount;
        });
    }

    public static List<string> ExtractMediaTitleCandidates(
        string procName,
        IReadOnlyList<string> urls,
        IReadOnlyList<string> searchTexts,
        IReadOnlyList<string> visibleLines,
        string? mediaSessionTitle = null)
    {
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var ordered = new List<string>();

        void AddCleaned(string? raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return;
            string cleaned = CleanQueryToTitle(raw);
            if (IsPlausibleMediaTitle(cleaned) && seen.Add(cleaned))
            {
                ordered.Add(cleaned);
            }
        }

        if (!string.IsNullOrWhiteSpace(mediaSessionTitle))
        {
            var norm = CommunitySkipRules.NormalizeTitle(mediaSessionTitle);
            AddCleaned(string.IsNullOrWhiteSpace(norm.BaseTitle) ? mediaSessionTitle : norm.BaseTitle);
        }

        bool isStreaming = IsStreamingOrVideoProcess(procName);
        bool isBrowser = ContentGuardLists.DesktopBrowserProcesses.Contains(procName ?? "");

        if (isStreaming)
        {
            foreach (string q in searchTexts) AddCleaned(q);
            foreach (string line in visibleLines)
            {
                string trimmed = (line ?? "").Trim();
                if (trimmed.Length is >= 3 and <= 96)
                {
                    AddCleaned(trimmed);
                    if (ordered.Count >= 4) break;
                }
            }
        }
        else if (isBrowser)
        {
            bool pageMediaIntent = urls.Any(HasMediaIntent) ||
                searchTexts.Any(HasMediaIntent) ||
                visibleLines.Take(12).Any(HasMediaIntent);

            foreach (string u in urls)
            {
                if (string.IsNullOrWhiteSpace(u)) continue;
                string decoded = ContentGuardRules.SafeUrlDecode(u);
                string lowerUrl = decoded.ToLowerInvariant();
                bool isSearchOrMediaHost = SearchOrMediaHostHints.Any(h => lowerUrl.Contains(h, StringComparison.Ordinal));

                var paramMatch = SearchParamRegex().Match(decoded);
                if (paramMatch.Success)
                {
                    string q = paramMatch.Groups[1].Value.Replace('+', ' ');
                    string cleanedQ = CleanQueryToTitle(q);
                    int wordCount = cleanedQ.Split(' ', StringSplitOptions.RemoveEmptyEntries).Length;
                    if (HasMediaIntent(q) || pageMediaIntent || (isSearchOrMediaHost && wordCount is >= 2 and <= 5))
                    {
                        AddCleaned(q);
                    }
                }

                var slugMatch = SlugPathRegex().Match(decoded);
                if (slugMatch.Success)
                {
                    string slug = slugMatch.Groups[1].Value.Replace('-', ' ').Replace('_', ' ').Replace('+', ' ');
                    AddCleaned(slug);
                }
            }

            if (pageMediaIntent)
            {
                foreach (string q in searchTexts) AddCleaned(q);
                foreach (string line in visibleLines.Take(8))
                {
                    string t = (line ?? "").Trim();
                    if (t.Contains(" - IMDb", StringComparison.OrdinalIgnoreCase) ||
                        t.Contains(" | Netflix", StringComparison.OrdinalIgnoreCase) ||
                        t.StartsWith("Watch ", StringComparison.OrdinalIgnoreCase))
                    {
                        string stripped = StripSuffix(t, " - IMDb");
                        stripped = StripSuffix(stripped, " | Netflix");
                        stripped = StripSuffix(stripped, " (TV Series");
                        stripped = StripSuffix(stripped, " (TV Mini");
                        AddCleaned(stripped);
                    }
                }
            }
        }
        else
        {
            foreach (string q in searchTexts)
            {
                if (HasMediaIntent(q)) AddCleaned(q);
            }
        }

        return ordered.Take(3).ToList();
    }

    private static string StripSuffix(string input, string marker)
    {
        int idx = input.IndexOf(marker, StringComparison.OrdinalIgnoreCase);
        return idx >= 0 ? input[..idx] : input;
    }

    private static string CleanQueryToTitle(string raw)
    {
        var norm = CommunitySkipRules.NormalizeTitle(raw);
        string baseTitle = string.IsNullOrWhiteSpace(norm.BaseTitle) ? raw : norm.BaseTitle;
        string stripped = NoiseWordsRegex().Replace(baseTitle, " ");
        stripped = NonTitleCharRegex().Replace(stripped, " ");
        return MultiSpaceRegex().Replace(stripped, " ").Trim();
    }

    private static bool IsPlausibleMediaTitle(string candidate)
    {
        string clean = candidate.Trim();
        if (clean.Length is < 3 or > 64) return false;
        string lower = clean.ToLowerInvariant();
        if (UiChromeStopwords.Contains(lower)) return false;
        if (clean.All(c => char.IsDigit(c) || c is ':' or '/' or '-' or '.' or ' ')) return false;
        if (lower.StartsWith("http://", StringComparison.Ordinal) || lower.StartsWith("https://", StringComparison.Ordinal)) return false;
        string[] words = lower.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (words.Length == 0 || words.Length > 8) return false;
        if (words.Length == 1 && words[0].Length < 4) return false;
        return true;
    }

    /// <summary>
    /// Checks whether <paramref name="text"/> matches any Severe/Extreme movie or series entry.
    /// - IMDb ID (`tt\d+`) matches anywhere.
    /// - Multi-word titles (&gt;= 2 words, len &gt;= 6) match with strict boundaries in any app/browser.
    /// - Single-word titles (len &gt;= 5) match only when <paramref name="isMediaContext"/> is true.
    /// </summary>
    public static SevereTitleEntry? MatchesBlockedSevereTitle(
        string text,
        IReadOnlyList<SevereTitleEntry> blockedEntries,
        bool isMediaContext)
    {
        if (string.IsNullOrWhiteSpace(text) || blockedEntries.Count == 0) return null;
        string clipped = text.Length > 30_000 ? text[..30_000] : text;
        string decoded = ContentGuardRules.SafeUrlDecode(clipped);
        string lower = decoded.ToLowerInvariant();
        string normalizedHaystack = NonAlphaNumRegex().Replace(lower, " ").Trim();

        foreach (var entry in blockedEntries)
        {
            if (!string.IsNullOrWhiteSpace(entry.ImdbId) &&
                lower.Contains(entry.ImdbId.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                return entry;
            }

            string normKey = string.IsNullOrWhiteSpace(entry.Key) ? NormalizeTitleKey(entry.Title) : entry.Key.Trim().ToLowerInvariant();
            if (normKey.Length < 4) continue;
            int wordCount = normKey.Split(' ', StringSplitOptions.RemoveEmptyEntries).Length;
            bool allowMatch = wordCount >= 2
                ? normKey.Length >= 6
                : isMediaContext && normKey.Length >= 5;
            if (!allowMatch) continue;

            string escaped = Regex.Escape(normKey);
            if (Regex.IsMatch(normalizedHaystack, $@"(?<![a-z0-9]){escaped}(?![a-z0-9])", RegexOptions.CultureInvariant))
            {
                return entry;
            }
        }
        return null;
    }
}
