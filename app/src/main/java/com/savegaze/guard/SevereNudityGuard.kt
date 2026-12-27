package com.savegaze.guard

import android.util.Log
import com.savegaze.service.CommunitySkipRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class NuditySeverity {
    NONE,
    MILD,
    MODERATE,
    SEVERE,
    EXTREME;

    val isBlocked: Boolean
        get() = this == SEVERE || this == EXTREME
}

data class SevereTitleEntry(
    val key: String,
    val title: String,
    val imdbId: String? = null,
    val severity: String = "severe"
)

data class TiffaraTitleCandidate(
    val id: String,
    val primaryTitle: String,
    val originalTitle: String? = null,
    val startYear: Int? = null,
    val voteCount: Int = 0
)

sealed class SevereCheckState {
    object Idle : SevereCheckState()
    data class Loading(val title: String) : SevereCheckState()
    data class Blocked(val entry: SevereTitleEntry) : SevereCheckState()
    data class Allowed(val key: String, val cachedAtMs: Long) : SevereCheckState()
}

/**
 * Pure JVM-testable rules for resolving and blocking movies/series whose nudity rating is
 * Severe or Extreme (matching Nuvio's exact `api.tiffara.com` Parents Guide vote logic)
 * across Nuvio, all streaming/video apps, and all browsers.
 */
object SevereNudityRules {

    private val IMDB_ID_REGEX = Regex("""\b(tt\d{7,9})\b""", RegexOption.IGNORE_CASE)
    private val SEARCH_PARAM_REGEX = Regex("""(?:[?&])(?:q|query|search_query|s|k)=([^&#]+)""", RegexOption.IGNORE_CASE)
    private val SLUG_PATH_REGEX = Regex("""/(?:watch|movie|movies|series|tv|show|shows|film|title)/([a-z0-9][a-z0-9\-_+]{2,80})""", RegexOption.IGNORE_CASE)
    private val NOISE_WORDS_REGEX = Regex(
        """\b(watch|stream|streaming|online|free|hd|fhd|uhd|4k|1080p|720p|480p|full|movie|movies|series|tv|show|shows|season\s*\d+|episode\s*\d+|s\d{1,2}e\d{1,3}|download|trailer|cast|review|reviews|imdb|tmdb|parents?\s*guide|parental\s*guide|nudity|scenes?|english|hindi|dual\s*audio|sub|subs|subbed|dub|dubbed|nuvio|stremio|netflix|hbo|prime|hotstar|yts|torrent)\b""",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_INTENT_REGEX = Regex(
        """\b(watch|stream|streaming|movie|movies|series|episode|season|s\d{1,2}e\d{1,3}|imdb|tmdb|rottentomatoes|nuvio|stremio|cloudstream|netflix|primevideo|hbomax|max\.com|hotstar|disneyplus|hulu|appletv|fmovies|soap2day|hdtoday|cine|film|trailer|full\s+movie|1080p|720p|4k|parents?\s*guide|nudity)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NUVIO_SEVERE_NUDITY_FORWARD = Regex(
        """(?:sex\s*(?:&|and)?\s*nudity|sexual\s+content|nudity)[\s:•\-–—|]{0,28}(?:severe|extreme)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NUVIO_SEVERE_NUDITY_REVERSE = Regex(
        """\b(?:severe|extreme)[\s:•\-–—|]{0,24}(?:sex\s*(?:&|and)?\s*nudity|sexual\s+content|nudity)\b""",
        RegexOption.IGNORE_CASE
    )

    private val UI_CHROME_STOPWORDS = setOf(
        "play", "resume", "pause", "episodes", "episode", "season", "seasons", "addons", "addon",
        "library", "home", "search", "settings", "discover", "catalog", "cast", "similar",
        "more like this", "details", "overview", "trailers", "trailer", "parents guide",
        "parental guide", "content advisory", "nudity", "sex & nudity", "sexual content",
        "violence", "profanity", "alcohol", "frightening", "severe", "extreme", "moderate",
        "mild", "none", "back", "close", "share", "watchlist", "favorites", "download",
        "downloads", "streams", "sources", "subtitles", "audio", "quality", "auto", "nuvio",
        "stremio", "cloudstream", "youtube", "home", "shorts", "subscriptions", "continue watching",
        "trending", "popular", "top rated", "movies", "series", "tv shows", "new releases", "skip",
        "next episode", "loading", "buffering", "hd", "4k", "hdr", "dolby", "atmos"
    )

    private val STREAMING_APP_HINTS = listOf(
        "nuvio", "stremio", "cloudstream", "videolan.vlc", "mxtech.videoplayer",
        "plexapp", "xbmc.kodi", "jellyfin", "brouken.player", "is.xyz.mpv",
        "netflix", "amazon.avod", "disneyplus", "hotstar", "hulu", "wbd.stream",
        "hbo", "appletv", "hoichoi", "chorki", "bongo", "sonyliv", "crunchyroll",
        "aniyomi", "dantotsu", "youtube"
    )

    private val SEARCH_OR_MEDIA_HOST_HINTS = listOf(
        "imdb.", "themoviedb.", "rottentomatoes.", "letterboxd.", "justwatch.",
        "stremio", "nuvio", "google.", "bing.", "duckduckgo.", "youtube.", "youtu.be"
    )

    private val SOCIAL_FEED_OR_CHAT_PACKAGES = setOf(
        "com.facebook.katana", "com.facebook.lite", "com.facebook.orca",
        "com.instagram.android", "com.instagram.barcelona",
        "com.whatsapp", "com.whatsapp.w4b",
        "com.reddit.frontpage", "com.twitter.android", "com.x.android",
        "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "org.telegram.messenger", "org.telegram.plus",
        "com.snapchat.android", "com.discord", "com.linkedin.android", "com.viber.voip"
    )

    private val AMBIGUOUS_EVERYDAY_TITLES = setOf(
        "the boys", "normal people", "poor things", "365 days",
        "american pie", "the dreamers", "the housemaid", "dark desire",
        "sex life", "true blood", "black sails", "basic instinct", "magic mike"
    )

    /**
     * Built-in list of IMDb Parents Guide verified Severe/Extreme nudity movies and series
     * so blocking works in 0ms (offline too) alongside live api.tiffara.com checks and user entries.
     */
    val DEFAULT_SEVERE_NUDITY_TITLES: List<SevereTitleEntry> = listOf(
        SevereTitleEntry("game of thrones", "Game of Thrones", "tt0944947", "severe"),
        SevereTitleEntry("house of the dragon", "House of the Dragon", "tt11198330", "severe"),
        SevereTitleEntry("euphoria", "Euphoria", "tt8772296", "severe"),
        SevereTitleEntry("spartacus", "Spartacus", "tt1442449", "severe"),
        SevereTitleEntry("shameless", "Shameless", "tt1586680", "severe"),
        SevereTitleEntry("fifty shades of grey", "Fifty Shades of Grey", "tt2322441", "severe"),
        SevereTitleEntry("fifty shades darker", "Fifty Shades Darker", "tt4465564", "severe"),
        SevereTitleEntry("fifty shades freed", "Fifty Shades Freed", "tt4477536", "severe"),
        SevereTitleEntry("365 days", "365 Days", "tt10886166", "severe"),
        SevereTitleEntry("the wolf of wall street", "The Wolf of Wall Street", "tt0993846", "severe"),
        SevereTitleEntry("californication", "Californication", "tt0904208", "severe"),
        SevereTitleEntry("banshee", "Banshee", "tt2017109", "severe"),
        SevereTitleEntry("true blood", "True Blood", "tt0844441", "severe"),
        SevereTitleEntry("westworld", "Westworld", "tt0475784", "severe"),
        SevereTitleEntry("altered carbon", "Altered Carbon", "tt2261227", "severe"),
        SevereTitleEntry("sense8", "Sense8", "tt2431438", "severe"),
        SevereTitleEntry("sex life", "Sex/Life", "tt10839422", "severe"),
        SevereTitleEntry("sex education", "Sex Education", "tt7767422", "severe"),
        SevereTitleEntry("bridgerton", "Bridgerton", "tt8740790", "severe"),
        SevereTitleEntry("outlander", "Outlander", "tt3006802", "severe"),
        SevereTitleEntry("the witcher", "The Witcher", "tt5180504", "severe"),
        SevereTitleEntry("the boys", "The Boys", "tt1190634", "severe"),
        SevereTitleEntry("the tudors", "The Tudors", "tt0758790", "severe"),
        SevereTitleEntry("black sails", "Black Sails", "tt2375692", "severe"),
        SevereTitleEntry("narcos", "Narcos", "tt2707408", "severe"),
        SevereTitleEntry("the idol", "The Idol", "tt14954666", "severe"),
        SevereTitleEntry("normal people", "Normal People", "tt9059760", "severe"),
        SevereTitleEntry("babylon", "Babylon", "tt10640346", "severe"),
        SevereTitleEntry("poor things", "Poor Things", "tt14230458", "severe"),
        SevereTitleEntry("saltburn", "Saltburn", "tt17351924", "severe"),
        SevereTitleEntry("nymphomaniac", "Nymphomaniac", "tt1937390", "severe"),
        SevereTitleEntry("blue is the warmest colour", "Blue Is the Warmest Colour", "tt2278871", "severe"),
        SevereTitleEntry("eyes wide shut", "Eyes Wide Shut", "tt0120663", "severe"),
        SevereTitleEntry("basic instinct", "Basic Instinct", "tt0103772", "severe"),
        SevereTitleEntry("showgirls", "Showgirls", "tt0114436", "severe"),
        SevereTitleEntry("anora", "Anora", "tt28607951", "severe"),
        SevereTitleEntry("the dreamers", "The Dreamers", "tt0309987", "severe"),
        SevereTitleEntry("boogie nights", "Boogie Nights", "tt0118749", "severe"),
        SevereTitleEntry("the handmaiden", "The Handmaiden", "tt4016934", "severe"),
        SevereTitleEntry("the housemaid", "The Housemaid", "tt27543632", "severe"),
        SevereTitleEntry("hotel desire", "Hotel Desire", "tt2087807", "severe"),
        SevereTitleEntry("american pie", "American Pie", "tt0163651", "severe"),
        SevereTitleEntry("magic mike", "Magic Mike", "tt1915581", "severe"),
        SevereTitleEntry("dark desire", "Dark Desire", "tt11107074", "severe"),
        SevereTitleEntry("obsession", "Obsession", "tt15700704", "severe"),
        SevereTitleEntry("lady chatterleys lover", "Lady Chatterley's Lover", "tt14369780", "severe"),
        SevereTitleEntry("blonde", "Blonde", "tt1655389", "severe"),
        SevereTitleEntry("mirzapur", "Mirzapur", "tt6473300", "severe"),
        SevereTitleEntry("sacred games", "Sacred Games", "tt6077448", "severe"),
        SevereTitleEntry("gandi baat", "Gandi Baat", "tt8459296", "severe"),
        SevereTitleEntry("mastram", "Mastram", "tt12145966", "severe"),
        SevereTitleEntry("lust stories", "Lust Stories", "tt8439854", "severe")
    )

    fun buildActiveSevereTitles(customOrDiscovered: List<SevereTitleEntry>): List<SevereTitleEntry> {
        val merged = LinkedHashMap<String, SevereTitleEntry>(DEFAULT_SEVERE_NUDITY_TITLES.size + customOrDiscovered.size)
        for (entry in DEFAULT_SEVERE_NUDITY_TITLES) {
            merged[entry.key] = entry
        }
        for (entry in customOrDiscovered) {
            val k = entry.key.ifBlank { normalizeTitleKey(entry.title) }
            if (k.isNotBlank()) merged[k] = entry.copy(key = k)
        }
        return merged.values.toList()
    }

    fun isStreamingOrVideoApp(pkg: String): Boolean {
        val lower = pkg.lowercase(Locale.US)
        return STREAMING_APP_HINTS.any { lower.contains(it) } ||
            lower in ContentGuardLists.DRM_PROTECTED_PACKAGES
    }

    fun isSocialFeedOrChatApp(pkg: String): Boolean {
        val lower = pkg.lowercase(Locale.US)
        return lower in SOCIAL_FEED_OR_CHAT_PACKAGES
    }

    fun shouldScanVisibleScreenText(
        pkg: String,
        urls: List<String>,
        searchTexts: List<String>,
        activePlaybackTitle: String?
    ): Boolean {
        if (isStreamingOrVideoApp(pkg)) return true
        if (isSocialFeedOrChatApp(pkg)) return false
        val lower = pkg.lowercase(Locale.US)
        if (lower in ContentGuardLists.BROWSER_PACKAGES) {
            return !activePlaybackTitle.isNullOrBlank() ||
                urls.any { u ->
                    val dec = ContentGuardRules.safeUrlDecode(u).lowercase(Locale.US)
                    hasMediaIntent(dec) || SEARCH_OR_MEDIA_HOST_HINTS.any { dec.contains(it) }
                } ||
                searchTexts.any { hasMediaIntent(it) }
        }
        return !activePlaybackTitle.isNullOrBlank() || searchTexts.any { hasMediaIntent(it) }
    }

    fun hasMediaIntent(text: String): Boolean =
        text.isNotBlank() && (IMDB_ID_REGEX.containsMatchIn(text) || MEDIA_INTENT_REGEX.containsMatchIn(text))

    fun extractImdbId(text: String): String? =
        IMDB_ID_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)

    fun detectSevereNudityInNuvioUi(screenText: String): Boolean {
        if (screenText.isBlank()) return false
        return NUVIO_SEVERE_NUDITY_FORWARD.containsMatchIn(screenText) ||
            NUVIO_SEVERE_NUDITY_REVERSE.containsMatchIn(screenText)
    }

    fun normalizeTitleKey(rawTitle: String): String {
        val norm = CommunitySkipRules.normalizeTitle(rawTitle)
        val base = norm.baseTitle.ifBlank { rawTitle }
        return base.lowercase(Locale.US).replace(Regex("""[^a-z0-9]+"""), " ").trim()
    }

    /**
     * Parses `api.tiffara.com/titles/{imdbId}/parentsGuide` JSON using Nuvio's exact
     * dominant-vote algorithm for the `SEXUAL_CONTENT` category.
     */
    fun parseParentsGuideNuditySeverity(jsonStr: String): NuditySeverity {
        if (jsonStr.isBlank()) return NuditySeverity.NONE
        val body = CommunitySkipRules.extractJsonArrayBody(jsonStr, "parentsGuide") ?: return NuditySeverity.NONE
        val categories = CommunitySkipRules.splitTopLevelJsonObjects(body)
        val sexualObj = categories.firstOrNull { obj ->
            val cat = extractJsonString(obj, "category")?.uppercase(Locale.US) ?: ""
            cat == "SEXUAL_CONTENT" || cat == "NUDITY" || cat == "SEX_NUDITY"
        } ?: return NuditySeverity.NONE

        val breakdownsBody = CommunitySkipRules.extractJsonArrayBody(sexualObj, "severityBreakdowns")
            ?: return NuditySeverity.NONE
        val breakdowns = CommunitySkipRules.splitTopLevelJsonObjects(breakdownsBody)

        var noneVotes = 0
        var bestLevel: String? = null
        var bestVotes = -1

        for (bObj in breakdowns) {
            val level = extractJsonString(bObj, "severityLevel")?.lowercase(Locale.US) ?: continue
            val votes = extractJsonLong(bObj, "voteCount")?.toInt() ?: 0
            if (level == "none") {
                noneVotes = votes
            } else if (votes > bestVotes) {
                bestVotes = votes
                bestLevel = level
            }
        }

        if (bestLevel == null || bestVotes <= noneVotes) return NuditySeverity.NONE
        return when (bestLevel) {
            "extreme" -> NuditySeverity.EXTREME
            "severe" -> NuditySeverity.SEVERE
            "moderate" -> NuditySeverity.MODERATE
            "mild" -> NuditySeverity.MILD
            else -> NuditySeverity.NONE
        }
    }

    /**
     * Parses `api.tiffara.com/search/titles?query=...` JSON response.
     */
    fun parseTiffaraSearchCandidates(jsonStr: String): List<TiffaraTitleCandidate> {
        if (jsonStr.isBlank()) return emptyList()
        val body = CommunitySkipRules.extractJsonArrayBody(jsonStr, "titles") ?: return emptyList()
        return CommunitySkipRules.splitTopLevelJsonObjects(body).mapNotNull { obj ->
            val id = extractJsonString(obj, "id") ?: return@mapNotNull null
            val primary = extractJsonString(obj, "primaryTitle") ?: return@mapNotNull null
            if (!id.startsWith("tt") || primary.isBlank()) return@mapNotNull null
            val original = extractJsonString(obj, "originalTitle")
            val startYear = extractJsonLong(obj, "startYear")?.toInt()
            val ratingObj = extractJsonObjectBody(obj, "rating")
            val voteCount = ratingObj?.let { extractJsonLong(it, "voteCount")?.toInt() } ?: 0
            TiffaraTitleCandidate(
                id = id,
                primaryTitle = primary,
                originalTitle = original,
                startYear = startYear,
                voteCount = voteCount
            )
        }
    }

    fun matchBestTiffaraCandidate(
        queryTitle: String,
        queryYear: Int?,
        candidates: List<TiffaraTitleCandidate>
    ): TiffaraTitleCandidate? {
        if (queryTitle.isBlank() || candidates.isEmpty()) return null
        val target = normalizeTitleKey(queryTitle)
        if (target.length < 2) return null

        val exactMatches = candidates.filter { cand ->
            val p = normalizeTitleKey(cand.primaryTitle)
            val o = cand.originalTitle?.let(::normalizeTitleKey) ?: ""
            p == target || (o.isNotBlank() && o == target)
        }
        if (exactMatches.isEmpty()) return null

        return exactMatches.maxByOrNull { cand ->
            val yearBonus = if (queryYear != null && cand.startYear == queryYear) 10_000_000L else 0L
            yearBonus + cand.voteCount.toLong()
        }
    }

    /**
     * Extracts clean movie/series title candidates for live Parents Guide checking.
     * On browsers, strictly requires media intent so ordinary web browsing is never queried.
     */
    fun extractMediaTitleCandidates(
        pkg: String,
        urls: List<String>,
        searchTexts: List<String>,
        visibleLines: List<String>,
        mediaSessionTitle: String? = null
    ): List<String> {
        val out = LinkedHashSet<String>()

        fun addCleaned(raw: String?) {
            if (raw.isNullOrBlank()) return
            val cleaned = cleanQueryToTitle(raw)
            if (isPlausibleMediaTitle(cleaned)) {
                out.add(cleaned)
            }
        }

        // Priority 1: Active playback title from MediaSession / media notification
        if (!mediaSessionTitle.isNullOrBlank()) {
            val norm = CommunitySkipRules.normalizeTitle(mediaSessionTitle)
            addCleaned(norm.baseTitle.ifBlank { mediaSessionTitle })
        }

        val isStreaming = isStreamingOrVideoApp(pkg)
        val isBrowser = pkg.lowercase(Locale.US) in ContentGuardLists.BROWSER_PACKAGES

        if (isStreaming) {
            for (q in searchTexts) addCleaned(q)
            for (line in visibleLines) {
                val trimmed = line.trim()
                if (trimmed.length in 3..72 && isPlausibleMediaTitle(cleanQueryToTitle(trimmed))) {
                    addCleaned(trimmed)
                    if (out.size >= 4) break
                }
            }
        } else if (isBrowser) {
            val pageMediaIntent = urls.any { hasMediaIntent(it) } ||
                searchTexts.any { hasMediaIntent(it) } ||
                visibleLines.take(12).any { hasMediaIntent(it) }

            for (u in urls) {
                val decoded = ContentGuardRules.safeUrlDecode(u)
                val lowerUrl = decoded.lowercase(Locale.US)
                val isSearchOrMediaHost = SEARCH_OR_MEDIA_HOST_HINTS.any { lowerUrl.contains(it) }
                val paramMatch = SEARCH_PARAM_REGEX.find(decoded)
                if (paramMatch != null) {
                    val q = paramMatch.groupValues[1].replace('+', ' ')
                    val cleanedQ = cleanQueryToTitle(q)
                    val wordCount = cleanedQ.split(' ').count { it.isNotBlank() }
                    if (hasMediaIntent(q) || pageMediaIntent || (isSearchOrMediaHost && wordCount in 2..5)) {
                        addCleaned(q)
                    }
                }
                val slugMatch = SLUG_PATH_REGEX.find(decoded)
                if (slugMatch != null) {
                    val slug = slugMatch.groupValues[1]
                        .replace('-', ' ')
                        .replace('_', ' ')
                        .replace('+', ' ')
                    addCleaned(slug)
                }
            }

            if (pageMediaIntent) {
                for (q in searchTexts) {
                    if (hasMediaIntent(q) || pageMediaIntent) {
                        addCleaned(q)
                    }
                }
                for (line in visibleLines.take(8)) {
                    // Common media page titles: "Game of Thrones (TV Series 2011–2019) - IMDb", "Watch Euphoria Online"
                    val t = line.trim()
                    if (t.contains(" - IMDb", ignoreCase = true) ||
                        t.contains(" | Netflix", ignoreCase = true) ||
                        t.startsWith("Watch ", ignoreCase = true)
                    ) {
                        val stripped = t.substringBefore(" - IMDb")
                            .substringBefore(" | Netflix")
                            .substringBefore(" (TV Series")
                            .substringBefore(" (TV Mini")
                        addCleaned(stripped)
                    }
                }
            }
        } else {
            // Other general apps (e.g. Telegram/Reddit/search): only when media intent is explicit
            for (q in searchTexts) {
                if (hasMediaIntent(q)) addCleaned(q)
            }
        }

        return out.take(3).toList()
    }

    private fun cleanQueryToTitle(raw: String): String {
        val norm = CommunitySkipRules.normalizeTitle(raw)
        val base = norm.baseTitle.ifBlank { raw }
        val stripped = NOISE_WORDS_REGEX.replace(base, " ")
            .replace(Regex("""[^\p{L}\p{N}\s:'&\-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stripped
    }

    private fun isPlausibleMediaTitle(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.length !in 3..64) return false
        val lower = clean.lowercase(Locale.US)
        if (lower in UI_CHROME_STOPWORDS) return false
        if (clean.all { it.isDigit() || it == ':' || it == '/' || it == '-' || it == '.' || it == ' ' }) return false
        if (lower.startsWith("http://") || lower.startsWith("https://")) return false
        val words = lower.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 8) return false
        if (words.size == 1 && words[0].length < 4) return false
        return true
    }

    /**
     * Checks whether [text] matches any cached Severe/Extreme movie or series entry.
     * - IMDb ID (`tt\d+`) matches anywhere.
     * - Multi-word titles (>= 2 words, len >= 6) match with strict whole-phrase boundaries in ANY app/browser.
     * - Single-word titles (len >= 5) match only when [isMediaContext] is true to prevent false blocks on normal articles.
     */
    fun matchesBlockedSevereTitle(
        text: String,
        blockedEntries: List<SevereTitleEntry>,
        isMediaContext: Boolean
    ): SevereTitleEntry? {
        if (text.isBlank() || blockedEntries.isEmpty()) return null
        val clipped = if (text.length > 30_000) text.substring(0, 30_000) else text
        val decoded = ContentGuardRules.safeUrlDecode(clipped)
        val lower = decoded.lowercase(Locale.US)
        val normalizedHaystack = lower.replace(Regex("""[^a-z0-9]+"""), " ").trim()

        for (entry in blockedEntries) {
            val imdb = entry.imdbId?.trim()?.lowercase(Locale.US)
            if (!imdb.isNullOrBlank() && lower.contains(imdb)) {
                return entry
            }
            val normKey = entry.key.ifBlank { normalizeTitleKey(entry.title) }
            if (normKey.length < 4) continue
            val wordCount = normKey.split(' ').count { it.isNotBlank() }
            val isEverydayPhrase = normKey in AMBIGUOUS_EVERYDAY_TITLES
            val allowMatch = if (wordCount >= 2 && !isEverydayPhrase) {
                normKey.length >= 6
            } else {
                isMediaContext && normKey.length >= 5
            }
            if (!allowMatch) continue

            val escaped = Regex.escape(normKey)
            val pattern = Regex("""(?<![a-z0-9])$escaped(?![a-z0-9])""")
            if (pattern.containsMatchIn(normalizedHaystack)) {
                return entry
            }
        }
        return null
    }

    fun serializeSevereTitles(entries: List<SevereTitleEntry>): String {
        val sb = StringBuilder("[")
        entries.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append(',')
            sb.append("{\"key\":\"").append(escapeJson(entry.key)).append('"')
            sb.append(",\"title\":\"").append(escapeJson(entry.title)).append('"')
            if (!entry.imdbId.isNullOrBlank()) {
                sb.append(",\"imdbId\":\"").append(escapeJson(entry.imdbId)).append('"')
            }
            sb.append(",\"severity\":\"").append(escapeJson(entry.severity)).append("\"}")
        }
        sb.append(']')
        return sb.toString()
    }

    fun deserializeSevereTitles(rawJson: String?): List<SevereTitleEntry> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
        val inner = trimmed.substring(1, trimmed.length - 1)
        return CommunitySkipRules.splitTopLevelJsonObjects(inner).mapNotNull { obj ->
            val key = extractJsonString(obj, "key") ?: return@mapNotNull null
            val title = extractJsonString(obj, "title") ?: key
            val imdbId = extractJsonString(obj, "imdbId")
            val severity = extractJsonString(obj, "severity") ?: "severe"
            if (key.isBlank()) null else SevereTitleEntry(key = key, title = title, imdbId = imdbId, severity = severity)
        }
    }

    // ── Pure-Kotlin JSON helpers (zero org.json dependency) ──

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")

    private fun findKeyColonIndex(json: String, key: String): Int {
        val pattern = Regex(""""${Regex.escape(key)}"\s*:""")
        return pattern.find(json)?.range?.last?.plus(1) ?: -1
    }

    private fun extractJsonObjectBody(json: String, key: String): String? {
        var idx = findKeyColonIndex(json, key)
        if (idx < 0) return null
        while (idx < json.length && json[idx].isWhitespace()) idx++
        if (idx >= json.length || json[idx] != '{') return null
        var depth = 0
        var inStr = false
        var esc = false
        val start = idx
        for (i in idx until json.length) {
            val c = json[i]
            if (esc) { esc = false; continue }
            if (c == '\\' && inStr) { esc = true; continue }
            if (c == '"') { inStr = !inStr; continue }
            if (!inStr) {
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) return json.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private fun extractJsonString(json: String, key: String): String? {
        var idx = findKeyColonIndex(json, key)
        if (idx < 0) return null
        while (idx < json.length && json[idx].isWhitespace()) idx++
        if (idx >= json.length || json[idx] != '"') return null
        idx++
        val sb = StringBuilder()
        var esc = false
        while (idx < json.length) {
            val c = json[idx++]
            if (esc) {
                sb.append(when (c) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; else -> c })
                esc = false
            } else if (c == '\\') {
                esc = true
            } else if (c == '"') {
                return sb.toString()
            } else {
                sb.append(c)
            }
        }
        return null
    }

    private fun extractJsonLong(json: String, key: String): Long? {
        var idx = findKeyColonIndex(json, key)
        if (idx < 0) return null
        while (idx < json.length && json[idx].isWhitespace()) idx++
        val start = idx
        while (idx < json.length && (json[idx].isDigit() || (idx == start && json[idx] == '-'))) idx++
        return if (idx > start) json.substring(start, idx).toLongOrNull() else null
    }
}

/**
 * Asynchronous Parents Guide lookup repository backed by Nuvio's upstream API (`https://api.tiffara.com`)
 * with Cinemeta fallback and persistent caching of Severe/Extreme nudity titles.
 */
class SevereNudityRepository(
    private val onSevereDiscovered: (SevereTitleEntry) -> Unit
) {
    companion object {
        private const val TAG = "SevereNudityRepo"
        private const val TIFFARA_BASE = "https://api.tiffara.com"
        private const val CINEMETA_MOVIE_SEARCH = "https://v3-cinemeta.strem.io/catalog/movie/top/search="
        private const val CINEMETA_SERIES_SEARCH = "https://v3-cinemeta.strem.io/catalog/series/top/search="
        private const val ALLOWED_TTL_MS = 2 * 60 * 60_000L
        private const val TIMEOUT_MS = 4_500
    }

    private val cache = ConcurrentHashMap<String, SevereCheckState>()

    fun seedPersistedEntries(entries: List<SevereTitleEntry>) {
        for (entry in entries) {
            cache[entry.key] = SevereCheckState.Blocked(entry)
            if (!entry.imdbId.isNullOrBlank()) {
                cache[entry.imdbId.lowercase(Locale.US)] = SevereCheckState.Blocked(entry)
            }
        }
    }

    fun removeCachedEntry(key: String, imdbId: String? = null) {
        cache.remove(key)
        if (!imdbId.isNullOrBlank()) {
            cache.remove(imdbId.lowercase(Locale.US))
        }
    }

    fun checkNonBlocking(
        rawTitleOrImdbId: String,
        scope: CoroutineScope,
        onBlockedAsync: (SevereTitleEntry) -> Unit
    ): SevereCheckState {
        val trimmed = rawTitleOrImdbId.trim()
        if (trimmed.length < 3) return SevereCheckState.Idle

        val directImdb = SevereNudityRules.extractImdbId(trimmed)
        val normTitle = CommunitySkipRules.normalizeTitle(trimmed)
        val cacheKey = directImdb ?: SevereNudityRules.normalizeTitleKey(normTitle.baseTitle.ifBlank { trimmed })
        if (cacheKey.length < 3) return SevereCheckState.Idle

        val now = System.currentTimeMillis()
        when (val existing = cache[cacheKey]) {
            is SevereCheckState.Blocked -> return existing
            is SevereCheckState.Loading -> return existing
            is SevereCheckState.Allowed -> {
                if (now - existing.cachedAtMs < ALLOWED_TTL_MS) return existing
            }
            else -> Unit
        }

        val displayTitle = normTitle.baseTitle.ifBlank { trimmed }
        cache[cacheKey] = SevereCheckState.Loading(displayTitle)
        scope.launch(Dispatchers.IO) {
            resolveAndCache(
                cacheKey = cacheKey,
                displayTitle = displayTitle,
                queryYear = normTitle.year,
                directImdb = directImdb,
                onBlockedAsync = onBlockedAsync
            )
        }
        return SevereCheckState.Loading(displayTitle)
    }

    private fun resolveAndCache(
        cacheKey: String,
        displayTitle: String,
        queryYear: Int?,
        directImdb: String?,
        onBlockedAsync: (SevereTitleEntry) -> Unit
    ) {
        try {
            var resolvedTitle = displayTitle
            var imdbId = directImdb

            if (imdbId == null) {
                val encoded = URLEncoder.encode(displayTitle, "UTF-8").replace("+", "%20")
                val tiffaraSearch = httpGet("$TIFFARA_BASE/search/titles?query=$encoded")
                val bestCand = tiffaraSearch?.let {
                    SevereNudityRules.matchBestTiffaraCandidate(
                        queryTitle = displayTitle,
                        queryYear = queryYear,
                        candidates = SevereNudityRules.parseTiffaraSearchCandidates(it)
                    )
                }
                if (bestCand != null) {
                    imdbId = bestCand.id
                    resolvedTitle = bestCand.primaryTitle
                } else {
                    // Fallback to Cinemeta movie + series catalogs
                    val movieJson = httpGet("${CINEMETA_MOVIE_SEARCH}$encoded.json")
                    imdbId = movieJson?.let {
                        CommunitySkipRules.matchCatalogCandidate(
                            displayTitle,
                            queryYear,
                            CommunitySkipRules.parseCatalogJson(it)
                        )
                    }
                    if (imdbId == null) {
                        val seriesJson = httpGet("${CINEMETA_SERIES_SEARCH}$encoded.json")
                        imdbId = seriesJson?.let {
                            CommunitySkipRules.matchCatalogCandidate(
                                displayTitle,
                                queryYear,
                                CommunitySkipRules.parseCatalogJson(it)
                            )
                        }
                    }
                }
            }

            if (imdbId == null) {
                cache[cacheKey] = SevereCheckState.Allowed(cacheKey, System.currentTimeMillis())
                return
            }

            val guideJson = httpGet("$TIFFARA_BASE/titles/$imdbId/parentsGuide")
            val severity = guideJson?.let { SevereNudityRules.parseParentsGuideNuditySeverity(it) } ?: NuditySeverity.NONE

            if (severity.isBlocked) {
                val entryKey = SevereNudityRules.normalizeTitleKey(resolvedTitle).ifBlank { cacheKey }
                val entry = SevereTitleEntry(
                    key = entryKey,
                    title = resolvedTitle,
                    imdbId = imdbId,
                    severity = severity.name.lowercase(Locale.US)
                )
                val blocked = SevereCheckState.Blocked(entry)
                cache[cacheKey] = blocked
                cache[entryKey] = blocked
                cache[imdbId.lowercase(Locale.US)] = blocked
                Log.i(TAG, "Severe/Extreme nudity confirmed: '${entry.title}' ($imdbId, ${entry.severity})")
                onSevereDiscovered(entry)
                onBlockedAsync(entry)
            } else {
                val allowed = SevereCheckState.Allowed(cacheKey, System.currentTimeMillis())
                cache[cacheKey] = allowed
                cache[imdbId.lowercase(Locale.US)] = allowed
            }
        } catch (e: Exception) {
            Log.w(TAG, "Severe nudity check failed for '$displayTitle'", e)
            cache[cacheKey] = SevereCheckState.Allowed(cacheKey, System.currentTimeMillis() - ALLOWED_TTL_MS + 60_000L)
        }
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SaveGaze-ParentsGuard/1.0")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
