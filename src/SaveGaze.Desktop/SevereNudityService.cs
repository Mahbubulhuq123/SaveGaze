using System.Collections.Concurrent;
using System.Net.Http.Headers;
using SaveGaze.Core;

namespace SaveGaze.Desktop;

/// <summary>
/// Asynchronous Parents Guide lookup service backed by `https://api.tiffara.com`
/// with Stremio Cinemeta fallback and in-memory + persistent caching of Severe/Extreme nudity titles.
/// </summary>
public sealed class SevereNudityService
{
    private const string TiffaraBase = "https://api.tiffara.com";
    private const string CinemetaMovieSearch = "https://v3-cinemeta.strem.io/catalog/movie/top/search=";
    private const string CinemetaSeriesSearch = "https://v3-cinemeta.strem.io/catalog/series/top/search=";
    private const long AllowedTtlMs = 2L * 60 * 60_000;

    private static readonly HttpClient Http = CreateClient();

    private readonly ConcurrentDictionary<string, SevereCheckState> _cache = new(StringComparer.OrdinalIgnoreCase);
    private readonly Action<SevereTitleEntry> _onSevereDiscovered;

    public SevereNudityService(Action<SevereTitleEntry> onSevereDiscovered)
    {
        _onSevereDiscovered = onSevereDiscovered;
        SeedPersistedEntries(SevereNudityRules.DefaultSevereNudityTitles);
    }

    private static HttpClient CreateClient()
    {
        var c = new HttpClient { Timeout = TimeSpan.FromMilliseconds(4500) };
        c.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
        c.DefaultRequestHeaders.UserAgent.ParseAdd("SaveGaze-ParentsGuard/1.0");
        return c;
    }

    public void SeedPersistedEntries(IEnumerable<SevereTitleEntry> entries)
    {
        foreach (var entry in entries)
        {
            if (!string.IsNullOrWhiteSpace(entry.Key))
            {
                _cache[entry.Key] = new SevereCheckState.Blocked(entry);
            }
            if (!string.IsNullOrWhiteSpace(entry.ImdbId))
            {
                _cache[entry.ImdbId.Trim().ToLowerInvariant()] = new SevereCheckState.Blocked(entry);
            }
        }
    }

    public void RemoveCachedEntry(string key, string? imdbId = null)
    {
        if (!string.IsNullOrWhiteSpace(key)) _cache.TryRemove(key, out _);
        if (!string.IsNullOrWhiteSpace(imdbId)) _cache.TryRemove(imdbId.Trim().ToLowerInvariant(), out _);
    }

    public SevereCheckState CheckNonBlocking(string rawTitleOrImdbId, Action<SevereTitleEntry> onBlockedAsync)
    {
        string trimmed = (rawTitleOrImdbId ?? "").Trim();
        if (trimmed.Length < 3) return new SevereCheckState.Idle();

        string? directImdb = SevereNudityRules.ExtractImdbId(trimmed);
        var norm = CommunitySkipRules.NormalizeTitle(trimmed);
        string baseTitle = string.IsNullOrWhiteSpace(norm.BaseTitle) ? trimmed : norm.BaseTitle;
        string cacheKey = directImdb ?? SevereNudityRules.NormalizeTitleKey(baseTitle);
        if (cacheKey.Length < 3) return new SevereCheckState.Idle();

        long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (_cache.TryGetValue(cacheKey, out var existing))
        {
            switch (existing)
            {
                case SevereCheckState.Blocked:
                case SevereCheckState.Loading:
                    return existing;
                case SevereCheckState.Allowed allowed when now - allowed.CachedAtMs < AllowedTtlMs:
                    return existing;
            }
        }

        var loading = new SevereCheckState.Loading(baseTitle);
        _cache[cacheKey] = loading;

        _ = Task.Run(() => ResolveAndCacheAsync(cacheKey, baseTitle, norm.Year, directImdb, onBlockedAsync));
        return loading;
    }

    private async Task ResolveAndCacheAsync(
        string cacheKey,
        string displayTitle,
        int? queryYear,
        string? directImdb,
        Action<SevereTitleEntry> onBlockedAsync)
    {
        try
        {
            string resolvedTitle = displayTitle;
            string? imdbId = directImdb;

            if (string.IsNullOrWhiteSpace(imdbId))
            {
                string encoded = Uri.EscapeDataString(displayTitle);
                string? tiffaraSearch = await HttpGetAsync($"{TiffaraBase}/search/titles?query={encoded}");
                var bestCand = tiffaraSearch != null
                    ? SevereNudityRules.MatchBestTiffaraCandidate(
                        displayTitle, queryYear, SevereNudityRules.ParseTiffaraSearchCandidates(tiffaraSearch))
                    : null;

                if (bestCand != null)
                {
                    imdbId = bestCand.Id;
                    resolvedTitle = bestCand.PrimaryTitle;
                }
                else
                {
                    string? movieJson = await HttpGetAsync($"{CinemetaMovieSearch}{encoded}.json");
                    imdbId = movieJson != null
                        ? CommunitySkipRules.MatchCatalogCandidate(displayTitle, queryYear, CommunitySkipRules.ParseCatalogJson(movieJson))
                        : null;
                    if (imdbId == null)
                    {
                        string? seriesJson = await HttpGetAsync($"{CinemetaSeriesSearch}{encoded}.json");
                        imdbId = seriesJson != null
                            ? CommunitySkipRules.MatchCatalogCandidate(displayTitle, queryYear, CommunitySkipRules.ParseCatalogJson(seriesJson))
                            : null;
                    }
                }
            }

            if (string.IsNullOrWhiteSpace(imdbId))
            {
                _cache[cacheKey] = new SevereCheckState.Allowed(cacheKey, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                return;
            }

            string? guideJson = await HttpGetAsync($"{TiffaraBase}/titles/{imdbId}/parentsGuide");
            var severity = guideJson != null
                ? SevereNudityRules.ParseParentsGuideNuditySeverity(guideJson)
                : NuditySeverity.None;

            if (severity.IsBlocked())
            {
                string entryKey = SevereNudityRules.NormalizeTitleKey(resolvedTitle);
                if (string.IsNullOrWhiteSpace(entryKey)) entryKey = cacheKey;
                var entry = new SevereTitleEntry(
                    Key: entryKey,
                    Title: resolvedTitle,
                    ImdbId: imdbId,
                    Severity: severity.ToString().ToLowerInvariant());
                var blocked = new SevereCheckState.Blocked(entry);
                _cache[cacheKey] = blocked;
                _cache[entryKey] = blocked;
                _cache[imdbId.ToLowerInvariant()] = blocked;
                DiagLog.Write($"Severe/Extreme nudity confirmed: '{entry.Title}' ({imdbId}, {entry.Severity})");
                _onSevereDiscovered(entry);
                onBlockedAsync(entry);
            }
            else
            {
                long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                var allowed = new SevereCheckState.Allowed(cacheKey, now);
                _cache[cacheKey] = allowed;
                _cache[imdbId.ToLowerInvariant()] = allowed;
            }
        }
        catch (Exception ex)
        {
            DiagLog.Write($"Severe nudity check failed for '{displayTitle}': {ex.Message}");
            _cache[cacheKey] = new SevereCheckState.Allowed(
                cacheKey,
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - AllowedTtlMs + 60_000L);
        }
    }

    private static async Task<string?> HttpGetAsync(string url)
    {
        try
        {
            using var resp = await Http.GetAsync(url);
            if (!resp.IsSuccessStatusCode) return null;
            return await resp.Content.ReadAsStringAsync();
        }
        catch
        {
            return null;
        }
    }
}
