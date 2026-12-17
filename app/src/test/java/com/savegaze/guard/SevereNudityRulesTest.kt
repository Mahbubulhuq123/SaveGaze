package com.savegaze.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SevereNudityRulesTest {

    @Test
    fun parsesTiffaraParentsGuideJsonMatchingNuvioVoteLogic() {
        val gotJson = """
            {"parentsGuide":[
              {"category":"SEXUAL_CONTENT","severityBreakdowns":[
                {"severityLevel":"none","voteCount":687},
                {"severityLevel":"mild","voteCount":268},
                {"severityLevel":"moderate","voteCount":503},
                {"severityLevel":"severe","voteCount":10634}
              ]}
            ]}
        """.trimIndent()
        val gotSeverity = SevereNudityRules.parseParentsGuideNuditySeverity(gotJson)
        assertEquals(NuditySeverity.SEVERE, gotSeverity)
        assertTrue(gotSeverity.isBlocked)

        val oppenheimerJson = """
            {"parentsGuide":[
              {"category":"SEXUAL_CONTENT","severityBreakdowns":[
                {"severityLevel":"none","voteCount":317},
                {"severityLevel":"mild","voteCount":678},
                {"severityLevel":"moderate","voteCount":2547},
                {"severityLevel":"severe","voteCount":2378}
              ]}
            ]}
        """.trimIndent()
        val oppSeverity = SevereNudityRules.parseParentsGuideNuditySeverity(oppenheimerJson)
        assertEquals(NuditySeverity.MODERATE, oppSeverity)
        assertFalse(oppSeverity.isBlocked)

        val shawshankJson = """
            {"parentsGuide":[
              {"category":"SEXUAL_CONTENT","severityBreakdowns":[
                {"severityLevel":"none","voteCount":207},
                {"severityLevel":"mild","voteCount":722},
                {"severityLevel":"moderate","voteCount":616},
                {"severityLevel":"severe","voteCount":148}
              ]}
            ]}
        """.trimIndent()
        assertEquals(NuditySeverity.MILD, SevereNudityRules.parseParentsGuideNuditySeverity(shawshankJson))

        val extremeJson = """
            {"parentsGuide":[
              {"category":"SEXUAL_CONTENT","severityBreakdowns":[
                {"severityLevel":"none","voteCount":5},
                {"severityLevel":"extreme","voteCount":400}
              ]}
            ]}
        """.trimIndent()
        val extSeverity = SevereNudityRules.parseParentsGuideNuditySeverity(extremeJson)
        assertEquals(NuditySeverity.EXTREME, extSeverity)
        assertTrue(extSeverity.isBlocked)
    }

    @Test
    fun detectsNuvioUiSevereNudityAndExtractsMediaTitlesAcrossAppsAndBrowsers() {
        assertTrue(SevereNudityRules.detectSevereNudityInNuvioUi("Parents Guide • Sex & Nudity: Severe"))
        assertTrue(SevereNudityRules.detectSevereNudityInNuvioUi("Extreme Nudity Warning"))
        assertFalse(SevereNudityRules.detectSevereNudityInNuvioUi("Sex & Nudity: Moderate • Violence: Severe"))

        val chromeTitles = SevereNudityRules.extractMediaTitleCandidates(
            pkg = "com.android.chrome",
            urls = listOf("https://www.google.com/search?q=watch+game+of+thrones+s01e01+online+free"),
            searchTexts = emptyList(),
            visibleLines = emptyList()
        )
        assertTrue("Expected Game of Thrones in $chromeTitles", chromeTitles.any { it.equals("game of thrones", ignoreCase = true) })

        val nonMediaChrome = SevereNudityRules.extractMediaTitleCandidates(
            pkg = "com.android.chrome",
            urls = listOf("https://developer.android.com/docs/kotlin/coroutines"),
            searchTexts = listOf("kotlin coroutine flow"),
            visibleLines = listOf("Kotlin Coroutines on Android")
        )
        assertTrue("Non-media browsing must not emit title queries", nonMediaChrome.isEmpty())

        val nuvioTitles = SevereNudityRules.extractMediaTitleCandidates(
            pkg = "com.nuvio.app",
            urls = emptyList(),
            searchTexts = emptyList(),
            visibleLines = listOf("Play", "Episodes", "Game of Thrones", "Parents Guide", "Severe")
        )
        assertTrue("Expected Game of Thrones from Nuvio UI, got $nuvioTitles", nuvioTitles.any { it.equals("Game of Thrones", ignoreCase = true) })
    }

    @Test
    fun matchesCachedSevereTitlesSafelyWithoutFalseBlockingNormalArticles() {
        val blocked = listOf(
            SevereTitleEntry(key = "game of thrones", title = "Game of Thrones", imdbId = "tt0944947", severity = "severe"),
            SevereTitleEntry(key = "euphoria", title = "Euphoria", imdbId = "tt8772296", severity = "severe")
        )

        // Multi-word severe title blocks in any app or browser
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "Watch Game of Thrones Season 1",
                blockedEntries = blocked,
                isMediaContext = false
            )
        )
        // IMDb ID blocks anywhere
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "https://www.imdb.com/title/tt8772296/",
                blockedEntries = blocked,
                isMediaContext = false
            )
        )
        // Single-word severe title blocks in media context (streaming app / search / movie page)
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "Euphoria S01E01",
                blockedEntries = blocked,
                isMediaContext = true
            )
        )
        // Single-word severe title does NOT false-block unrelated dictionary/medical article
        assertNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "Runners often describe feeling euphoria after a marathon.",
                blockedEntries = blocked,
                isMediaContext = false
            )
        )

        val roundTrip = SevereNudityRules.deserializeSevereTitles(SevereNudityRules.serializeSevereTitles(blocked))
        assertEquals(2, roundTrip.size)
        assertEquals("tt0944947", roundTrip[0].imdbId)
        assertEquals("Euphoria", roundTrip[1].title)
    }

    @Test
    fun matchesBestTiffaraSearchCandidateByExactTitleAndVotes() {
        val json = """
            {"titles":[
              {"id":"tt9999999","primaryTitle":"Game of Thrones","startYear":2020,"rating":{"voteCount":120}},
              {"id":"tt0944947","primaryTitle":"Game of Thrones","startYear":2011,"rating":{"voteCount":2692758}},
              {"id":"tt11198330","primaryTitle":"House of the Dragon","startYear":2022,"rating":{"voteCount":500000}}
            ]}
        """.trimIndent()
        val parsed = SevereNudityRules.parseTiffaraSearchCandidates(json)
        assertEquals(3, parsed.size)
        val best = SevereNudityRules.matchBestTiffaraCandidate("Game of Thrones", null, parsed)
        assertEquals("tt0944947", best?.id)
    }

    @Test
    fun builtInSevereTitlesMatchZeroMsAndBrowserSearchQueriesExtractCleanly() {
        val active = SevereNudityRules.buildActiveSevereTitles(
            listOf(SevereTitleEntry("custom movie", "Custom Movie", "tt1234567", "severe"))
        )
        assertTrue(active.size > SevereNudityRules.DEFAULT_SEVERE_NUDITY_TITLES.size)
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "Fifty Shades of Grey",
                blockedEntries = active,
                isMediaContext = false
            )
        )
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "https://www.imdb.com/title/tt0944947/",
                blockedEntries = active,
                isMediaContext = false
            )
        )
        assertNotNull(
            SevereNudityRules.matchesBlockedSevereTitle(
                text = "Custom Movie",
                blockedEntries = active,
                isMediaContext = false
            )
        )

        val plainGoogleSearch = SevereNudityRules.extractMediaTitleCandidates(
            pkg = "com.android.chrome",
            urls = listOf("https://www.google.com/search?q=Poor+Things"),
            searchTexts = emptyList(),
            visibleLines = emptyList()
        )
        assertTrue("Expected Poor Things in $plainGoogleSearch", plainGoogleSearch.any { it.equals("Poor Things", ignoreCase = true) })
    }
}
