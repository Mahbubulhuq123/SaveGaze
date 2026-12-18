package com.savegaze.service

import com.savegaze.guard.ContentGuardLists

enum class MediaAppContext {
    REELS_SHORT,
    MOVIE_SERIES_PLAYER,
    BROWSER_OR_GENERAL
}

enum class IntimateActionMode(val displayName: String, val description: String) {
    SMART_CONTEXT(
        "Adaptive skip",
        "Swipes reels, seeks forward in players, goes back in browsers"
    ),
    BACK_ONLY(
        "Pause and go back",
        "Covers screen, pauses playback, navigates back"
    )
}

enum class DrmAppPolicy(val displayName: String, val description: String) {
    WARN_ONLY(
        "Show notice",
        "Warns when a DRM app blocks screen scanning"
    ),
    AUTO_BLOCK(
        "Block DRM apps",
        "Blocks streaming apps that block screen scanning"
    ),
    OFF(
        "Off",
        "Allow DRM apps without notice"
    )
}

enum class ExitActionType {
    NEXT_REEL_SWIPE,
    SKIP_SCENE_FORWARD,
    PAUSE_AND_BACK
}

/**
 * Pure classification & action-selection engine for context-aware intimate scene response:
 * - Reels / Shorts apps -> swipe up to next reel
 * - Movie / Series players (Stremio, Nuvio, YouTube watch, VLC, browser fullscreen video) -> seek forward
 * - Browsers / social feeds / max retries -> pause media and navigate Back
 */
object IntimateExitRules {

    private val TIKTOK_PACKAGES = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go"
    )

    private val INSTAGRAM_PACKAGES = setOf(
        "com.instagram.android",
        "com.instagram.lite"
    )

    private val FACEBOOK_PACKAGES = setOf(
        "com.facebook.katana",
        "com.facebook.lite"
    )

    private val YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.vanced.android.youtube"
    )

    private val DEDICATED_VIDEO_PLAYERS = setOf(
        "com.stremio.one",
        "org.stremio.app",
        "com.nuvio.app",
        "com.lagradost.cloudstream3",
        "com.lagradost.cloudstream3.prerelease",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "com.plexapp.android",
        "org.xbmc.kodi",
        "com.brouken.player",
        "is.xyz.mpv",
        "com.instantbits.cast.webvideo",
        "com.mb.android",
        "org.jellyfin.mobile"
    )

    private fun isDedicatedStreamingPkg(pkg: String): Boolean {
        return pkg in DEDICATED_VIDEO_PLAYERS ||
            pkg.contains("stremio") ||
            pkg.contains("nuvio") ||
            pkg.contains("cloudstream") ||
            pkg.contains("mxtech.videoplayer") ||
            pkg.contains("aniyomi") ||
            pkg.contains("dantotsu")
    }

    private val SOCIAL_EXCLUDED_AUDIO_CAST = TIKTOK_PACKAGES + INSTAGRAM_PACKAGES + FACEBOOK_PACKAGES + setOf(
        "com.reddit.frontpage",
        "com.twitter.android",
        "com.snapchat.android",
        "org.telegram.messenger"
    )

    private val YT_LONG_PLAYER_HINTS = listOf(
        "watch_player", "watch_while", "player_view", "player_overlays",
        "player_control", "time_bar", "exo_progress", "fast_forward", "fullscreen_button"
    )

    private val REEL_VIEW_HINTS = listOf(
        "clips_viewer", "clips_pager", "reel_recycler", "reel_viewer", "reels_viewer",
        "fb_shorts", "fbshorts", "short_video", "shorts_player", "reels_fragment",
        "reel_player", "reels_playback", "reel_right_action_stack",
        "comment on reel", "like reel", "share reel", "save reel",
        "original audio", "use audio", "remix this reel"
    )

    fun isSocialFeedApp(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        return pkg in SOCIAL_EXCLUDED_AUDIO_CAST
    }

    private val PLAYER_VIEW_HINTS = listOf(
        "player_view", "watch_player", "exo_", "seekbar", "time_bar", "media_controller",
        "video_player", "play_pause", "fast_forward"
    )

    fun classifyContext(
        packageName: String,
        treeHints: Set<String>,
        hasSeekBarOrPlayerControls: Boolean,
        isLandscape: Boolean
    ): MediaAppContext {
        val pkg = packageName.lowercase()
        val loweredHints = treeHints.map { it.lowercase() }

        if (pkg in TIKTOK_PACKAGES) {
            return MediaAppContext.REELS_SHORT
        }

        if (pkg in YOUTUBE_PACKAGES) {
            if (loweredHints.any { h -> REEL_VIEW_HINTS.any { h.contains(it) } }) {
                return MediaAppContext.REELS_SHORT
            }
            if (hasSeekBarOrPlayerControls || isLandscape ||
                loweredHints.any { h -> PLAYER_VIEW_HINTS.any { h.contains(it) } }
            ) {
                return MediaAppContext.MOVIE_SERIES_PLAYER
            }
            return MediaAppContext.BROWSER_OR_GENERAL
        }

        if (pkg in INSTAGRAM_PACKAGES || pkg in FACEBOOK_PACKAGES) {
            val hasHomeComposer = loweredHints.any { it.contains("social_home_composer") }
            val hasRightActionStack = loweredHints.any { it.contains("reel_right_action_stack") }
            val looksLikeReel = hasRightActionStack ||
                (!hasHomeComposer && loweredHints.any { h -> REEL_VIEW_HINTS.any { h.contains(it) } })
            if (looksLikeReel) return MediaAppContext.REELS_SHORT
            if (!hasHomeComposer && isLandscape) return MediaAppContext.MOVIE_SERIES_PLAYER
            return MediaAppContext.BROWSER_OR_GENERAL
        }

        if (isDedicatedStreamingPkg(pkg)) {
            return MediaAppContext.MOVIE_SERIES_PLAYER
        }

        if (pkg in ContentGuardLists.BROWSER_PACKAGES) {
            val playingVideo = hasSeekBarOrPlayerControls || isLandscape ||
                loweredHints.any { h -> PLAYER_VIEW_HINTS.any { h.contains(it) } }
            return if (playingVideo) MediaAppContext.MOVIE_SERIES_PLAYER else MediaAppContext.BROWSER_OR_GENERAL
        }

        if (hasSeekBarOrPlayerControls || loweredHints.any { h -> PLAYER_VIEW_HINTS.any { h.contains(it) } }) {
            return MediaAppContext.MOVIE_SERIES_PLAYER
        }

        return MediaAppContext.BROWSER_OR_GENERAL
    }

    fun chooseAction(
        context: MediaAppContext,
        mode: IntimateActionMode,
        consecutiveSkipsOnSameVideo: Int
    ): ExitActionType {
        if (mode == IntimateActionMode.BACK_ONLY) {
            return ExitActionType.PAUSE_AND_BACK
        }
        return when (context) {
            MediaAppContext.REELS_SHORT -> {
                if (consecutiveSkipsOnSameVideo < 3) ExitActionType.NEXT_REEL_SWIPE
                else ExitActionType.PAUSE_AND_BACK
            }
            MediaAppContext.MOVIE_SERIES_PLAYER -> ExitActionType.SKIP_SCENE_FORWARD
            MediaAppContext.BROWSER_OR_GENERAL -> ExitActionType.PAUSE_AND_BACK
        }
    }

    private val INTIMATE_EXIT_APP_TOKENS = listOf(
        "browser", "chrome", "firefox", "opera", "brave", "duckduckgo", "vivaldi",
        "kiwi", "torbrowser", "webview", "whatsapp", "discord", "pinterest",
        "tumblr", "twitch", "gallery", "photo", "video", "player", "cinema",
        "movie", "stream", "media", "threads", "bluesky", "vkontakte", "wechat",
        "viber", "signal", "quora"
    )

    /**
     * Returns true when intimate auto-skip / auto-exit (`NEXT_REEL_SWIPE`, `SKIP_SCENE_FORWARD`,
     * or `PAUSE_AND_BACK`) is appropriate for the foreground app. Portrait, non-playing utility
     * and fitness apps still receive screen blurring without being force-closed by `GLOBAL_ACTION_BACK`.
     */
    fun shouldEvaluateIntimateExit(
        packageName: String,
        context: MediaAppContext,
        hasSeekBarOrPlayerControls: Boolean,
        isLandscape: Boolean,
        isMediaPlaying: Boolean
    ): Boolean {
        val pkg = packageName.lowercase()
        if (pkg.isBlank()) return false
        if (context == MediaAppContext.MOVIE_SERIES_PLAYER || context == MediaAppContext.REELS_SHORT) {
            return true
        }
        if (hasSeekBarOrPlayerControls || isLandscape || isMediaPlaying) {
            return true
        }
        if (pkg in ContentGuardLists.BROWSER_PACKAGES ||
            isSocialFeedApp(pkg) ||
            pkg in YOUTUBE_PACKAGES ||
            pkg in ContentGuardLists.DRM_PROTECTED_PACKAGES
        ) {
            return true
        }
        return INTIMATE_EXIT_APP_TOKENS.any { pkg.contains(it) }
    }

    /**
     * Progressive forward-skip step selector:
     * - 2-person fully nude intimate scene -> 30s immediately
     * - Intimate scene still active after two 10s skips -> 20s per skip
     * - First two skips of an intimate scene -> 10s per skip
     */
    fun chooseSkipSeconds(
        consecutiveSkipsBeforeAction: Int,
        isTwoPersonFullyNudeIntimate: Boolean
    ): Int {
        if (isTwoPersonFullyNudeIntimate) return 30
        return if (consecutiveSkipsBeforeAction >= 2) 20 else 10
    }

    /**
     * Returns true when Screen Cast Audio AI should automatically engage for long-form content:
     * - Stremio, Nuvio, VLC, MX Player, Kodi, Plex, MPV -> true immediately
     * - YouTube -> true ONLY on non-Shorts long video watch player (never Home/Search/Shorts)
     * - Browsers (Chrome, etc.) -> true ONLY when fullscreen/player controls or landscape media playback is active
     * - Social Media apps (Facebook, Instagram, TikTok, etc.) -> ALWAYS false
     */
    fun shouldAutoCastAudio(
        packageName: String,
        treeHints: Set<String>,
        hasSeekBarOrPlayerControls: Boolean,
        isLandscape: Boolean,
        isMediaPlaying: Boolean
    ): Boolean {
        val pkg = packageName.lowercase()
        if (pkg.isBlank() || pkg in SOCIAL_EXCLUDED_AUDIO_CAST) return false

        if (isDedicatedStreamingPkg(pkg)) {
            return true
        }

        val loweredHints = treeHints.map { it.lowercase() }

        if (pkg in YOUTUBE_PACKAGES) {
            val isShorts = loweredHints.any { h -> REEL_VIEW_HINTS.any { h.contains(it) } }
            if (isShorts) return false
            val hasWatchPlayer = loweredHints.any { h -> YT_LONG_PLAYER_HINTS.any { h.contains(it) } }
            return hasWatchPlayer || hasSeekBarOrPlayerControls || (isLandscape && isMediaPlaying)
        }

        if (pkg in ContentGuardLists.BROWSER_PACKAGES) {
            val hasPlayerNode = hasSeekBarOrPlayerControls ||
                loweredHints.any { h -> PLAYER_VIEW_HINTS.any { h.contains(it) } }
            return hasPlayerNode || (isLandscape && isMediaPlaying)
        }

        return false
    }
}
