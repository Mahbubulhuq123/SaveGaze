package com.savegaze.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ContentGuardRulesTest {

    @Test
    fun domainMatchingNormalizesAndMatchesSubdomainsSafely() {
        val active = ContentGuardRules.buildActiveDomains(setOf("https://www.CustomSite.org/path"))
        assertEquals("pornhub.com", ContentGuardRules.isDomainBlocked("m.pornhub.com", active))
        assertEquals("customsite.org", ContentGuardRules.isDomainBlocked("sub.customsite.org", active))
        assertNull(ContentGuardRules.isDomainBlocked("notpornhub.com", active))
        assertNull(ContentGuardRules.isDomainBlocked("google.com", active))
    }

    @Test
    fun keywordMatchingEnforcesStrictWholeWordBoundaries() {
        assertFalse(ContentGuardRules.matchesWholeWordKeyword("data analyst report", "anal"))
        assertTrue(ContentGuardRules.matchesWholeWordKeyword("watch free porn online", "porn"))

        val domains = ContentGuardRules.buildActiveDomains(emptySet())
        val urlHit = ContentGuardRules.checkUrl(
            rawUrl = "https://www.google.com/search?q=free%20hentai%20art",
            blockedDomains = domains,
            customKeywords = emptySet()
        )
        assertTrue(urlHit.blocked)

        val safeScreen = ContentGuardRules.checkVisibleScreenText(
            screenText = "Statistical analysis of urban development in Copenhagen",
            customKeywords = emptySet(),
            blockedDomains = domains
        )
        assertFalse(safeScreen.blocked)

        val customScreen = ContentGuardRules.checkVisibleScreenText(
            screenText = "Streaming Ullu originals now",
            customKeywords = setOf("ullu"),
            blockedDomains = domains
        )
        assertTrue(customScreen.blocked)

        val fbSearchHit = ContentGuardRules.checkSearchOrInputText(
            rawInput = "porn",
            blockedDomains = domains,
            customKeywords = emptySet()
        )
        assertTrue(fbSearchHit.blocked)
    }

    @Test
    fun crossBlockTrackerTriggersFiveMinuteLockoutAtFiveAttemptsInTenMinutes() {
        val base = 1_700_000_000_000L
        var timestamps = emptyList<Long>()
        // Expired event 15 minutes earlier should not count
        timestamps = ContentGuardRules.recordCrossBlockEvent(timestamps, base - 15 * 60_000L).timestamps

        for (i in 0 until 4) {
            val res = ContentGuardRules.recordCrossBlockEvent(timestamps, base + i * 10_000L)
            assertFalse(res.triggeredLockout)
            timestamps = res.timestamps
        }

        val fifth = ContentGuardRules.recordCrossBlockEvent(timestamps, base + 60_000L)
        assertTrue(fifth.triggeredLockout)
        assertEquals(base + 60_000L + ContentGuardRules.LOCKOUT_DURATION_MS, fifth.lockoutUntilMs)
    }

    @Test
    fun masterPasswordAndTamperScreenDetectionWorkAccurately() {
        val hash = ContentGuardRules.hashPassword("Secret123")
        assertTrue(ContentGuardRules.verifyPassword("Secret123", hash))
        assertFalse(ContentGuardRules.verifyPassword("wrong", hash))

        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "App info SaveGaze Uninstall Force stop"
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Display Brightness Adaptive brightness"
            )
        )
        // Must allow in-app APK update installer prompts (even with "not be removed" wording) & Install Unknown Apps & ADB prompts
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.google.android.packageinstaller",
                "SaveGaze Do you want to update this app? Your existing data will not be removed."
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.samsung.android.packageinstaller",
                "SaveGaze Installing update..."
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Install unknown apps SaveGaze Allow from this source"
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.miui.securitycenter",
                "Install via USB SaveGaze Install"
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Activate device admin app? SaveGaze Keeps SaveGaze content protection active"
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Device admin app SaveGaze Activate Cancel Keeps SaveGaze content protection active on this device."
            )
        )
        assertTrue("com.android.vpndialogs" in ContentGuardLists.SKIP_TEXT_GUARD_PACKAGES)
        // Must still block uninstall / deactivate / accessibility tampering
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.google.android.packageinstaller",
                "SaveGaze Do you want to uninstall this app?"
            )
        )
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.samsung.android.packageinstaller",
                "SaveGaze Remove this app?"
            )
        )
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Device admin apps SaveGaze Deactivate"
            )
        )
        // Once Device Admin is already active, block all SaveGaze admin screens unconditionally
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Device admin app SaveGaze Activate Cancel",
                deviceAdminActive = true
            )
        )
        // Block Samsung One UI Accessibility settings for SaveGaze
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.samsung.accessibility",
                "Installed apps SaveGaze On"
            )
        )
        // Allow granting Usage data access (needed for Banking Mode lock)
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.android.settings",
                "Usage data access SaveGaze Allow usage tracking"
            )
        )
        // Block launcher uninstall popups while allowing normal home screen
        assertTrue(
            ContentGuardRules.isTamperSettingsScreen(
                "com.sec.android.app.launcher",
                "SaveGaze Uninstall App info Select"
            )
        )
        assertFalse(
            ContentGuardRules.isTamperSettingsScreen(
                "com.sec.android.app.launcher",
                "Home screen SaveGaze Chrome YouTube"
            )
        )
    }

    @Test
    fun dnsPacketCodecParsesDomainAndBuildsValidNxDomainReply() {
        // Minimal DNS query for "pornhub.com" (QDCOUNT=1)
        val qname = byteArrayOf(
            7, 'p'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'n'.code.toByte(),
            'h'.code.toByte(), 'u'.code.toByte(), 'b'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0, 0, 1, 0, 1 // null + QTYPE A + QCLASS IN
        )
        val dnsQuery = ByteArray(12 + qname.size)
        dnsQuery[0] = 0x12
        dnsQuery[1] = 0x34
        dnsQuery[2] = 0x01 // RD=1
        dnsQuery[5] = 0x01 // QDCOUNT=1
        System.arraycopy(qname, 0, dnsQuery, 12, qname.size)

        val dummyReq = DnsPacketCodec.ParsedDnsPacket(
            ipHeaderLen = 20,
            srcIp = byteArrayOf(10, 10, 10, 2),
            dstIp = byteArrayOf(10, 10, 10, 1),
            srcPort = 51234,
            dstPort = 53,
            dnsPayload = dnsQuery,
            queryDomain = DnsPacketCodec.extractQueryDomain(dnsQuery)
        )
        assertEquals("pornhub.com", dummyReq.queryDomain)

        val nx = DnsPacketCodec.buildNxDomainResponse(dnsQuery)
        assertEquals(0x12.toByte(), nx[0])
        assertEquals(0x34.toByte(), nx[1])
        assertEquals(3, nx[3].toInt() and 0x0F) // RCODE = 3 (NXDOMAIN)

        val ipv4Reply = DnsPacketCodec.wrapUdpResponseIpv4(dummyReq, nx)
        val parsedBack = ByteBuffer.wrap(ipv4Reply)
        assertEquals(ipv4Reply.size, parsedBack.getShort(2).toInt() and 0xFFFF)
        assertEquals(0, DnsPacketCodec.computeIpv4Checksum(ipv4Reply, 0, 20))
        assertNotNull(ipv4Reply)
    }

    @Test
    fun genderChangeRequiresChallengeOnlyWhenProtectedAndAlreadySelected() {
        // Tamper lock off -> free to change anywhere
        assertFalse(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = false,
                current = com.savegaze.ml.GenderFilter.FEMALE_ONLY,
                target = com.savegaze.ml.GenderFilter.NONE
            )
        )
        // Tamper lock on, fresh NONE -> selecting an initial gender is allowed
        assertFalse(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.NONE,
                target = com.savegaze.ml.GenderFilter.FEMALE_ONLY
            )
        )
        // Tamper lock on, already selected -> switching gender or clearing to NONE requires challenge
        assertTrue(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.FEMALE_ONLY,
                target = com.savegaze.ml.GenderFilter.MALE_ONLY
            )
        )
        assertTrue(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.FEMALE_ONLY,
                target = com.savegaze.ml.GenderFilter.NONE
            )
        )
        // Same selection -> no-op
        assertFalse(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.FEMALE_ONLY,
                target = com.savegaze.ml.GenderFilter.FEMALE_ONLY
            )
        )
    }

    @Test
    fun guardWindowSkipsOwnAppEvenWhenBackgroundEventHasStalePackage() {
        // Trailing launcher or browser event arriving while SaveGaze MainActivity is active must be skipped
        assertTrue(
            ContentGuardRules.shouldSkipGuardWindow(
                eventPkg = "com.sec.android.app.launcher",
                activeWindowPkg = "com.savegaze",
                ownPkg = "com.savegaze"
            )
        )
        assertTrue(
            ContentGuardRules.shouldSkipGuardWindow(
                eventPkg = "com.android.chrome",
                activeWindowPkg = "com.savegaze",
                ownPkg = "com.savegaze"
            )
        )
        assertTrue(
            ContentGuardRules.shouldSkipGuardWindow(
                eventPkg = "com.savegaze",
                activeWindowPkg = "com.savegaze",
                ownPkg = "com.savegaze"
            )
        )
        // Real launcher uninstall screen still evaluates normally
        assertFalse(
            ContentGuardRules.shouldSkipGuardWindow(
                eventPkg = "com.sec.android.app.launcher",
                activeWindowPkg = "com.sec.android.app.launcher",
                ownPkg = "com.savegaze"
            )
        )
        assertEquals(
            "com.sec.android.app.launcher",
            ContentGuardRules.resolveEffectiveWindowPackage("com.android.settings", "com.sec.android.app.launcher")
        )
        assertEquals(
            "com.android.settings",
            ContentGuardRules.resolveEffectiveWindowPackage("com.android.settings", null)
        )
    }

    @Test
    fun trustedFinanceAppsPauseVpnWhileBrowsersAndSocialAppsNeverDo() {
        val financeApps = listOf(
            "com.bKash.customerapp",
            "com.konasl.nagad",
            "com.dbbl.mbs.apps.main",
            "com.dbbl.nexus.pay",
            "com.thecitybank.citytouch",
            "com.ucb.upay"
        )
        for (pkg in financeApps) {
            assertTrue("Expected $pkg to be recognized as trusted finance app", ContentGuardRules.isTrustedFinanceApp(pkg))
            assertTrue("Expected $pkg to keep finance VPN pause active", ContentGuardRules.shouldKeepFinanceVpnPause(pkg))
        }

        // Transient payment overlays keep the pause active without themselves triggering pause
        val transientOverlays = listOf(
            "com.android.systemui",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.biometrics.app.setting",
            "com.google.android.permissioncontroller",
            "com.google.android.gms"
        )
        for (pkg in transientOverlays) {
            assertFalse("Transient overlay $pkg must not trigger finance pause on its own", ContentGuardRules.isTrustedFinanceApp(pkg))
            assertTrue("Transient overlay $pkg must keep an active finance pause alive", ContentGuardRules.shouldKeepFinanceVpnPause(pkg))
        }

        // Browsers, social apps, and launchers must never be treated as finance apps
        val nonFinanceApps = listOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.facebook.katana",
            "com.instagram.android",
            "com.sec.android.app.launcher",
            "com.savegaze"
        )
        for (pkg in nonFinanceApps) {
            assertFalse("$pkg must NOT be trusted finance app", ContentGuardRules.isTrustedFinanceApp(pkg))
            assertFalse("$pkg must NOT keep finance VPN pause alive", ContentGuardRules.shouldKeepFinanceVpnPause(pkg))
        }
    }

    @Test
    fun blurSettingsProtectionFollowsGenderAndThresholdRules() {
        // Sensitivity is never locked by uninstall protection
        assertFalse(ContentGuardRules.requiresChallengeForSensitivityChange())

        // Blur protection is active ONLY when BOTH tamperEnabled AND genderFilter != NONE
        assertFalse(ContentGuardRules.isBlurProtectionActive(false, com.savegaze.ml.GenderFilter.NONE))
        assertFalse(ContentGuardRules.isBlurProtectionActive(false, com.savegaze.ml.GenderFilter.FEMALE_ONLY))
        assertFalse(ContentGuardRules.isBlurProtectionActive(true, com.savegaze.ml.GenderFilter.NONE))
        assertTrue(ContentGuardRules.isBlurProtectionActive(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY))
        assertTrue(ContentGuardRules.isBlurProtectionActive(true, com.savegaze.ml.GenderFilter.MALE_ONLY))
        assertTrue(ContentGuardRules.isBlurProtectionActive(true, com.savegaze.ml.GenderFilter.BOTH))

        // Blur radius: < 5 px requires unlock only when protection is active; >= 5 px is always free
        assertTrue(ContentGuardRules.requiresChallengeForBlurRadiusChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 4))
        assertTrue(ContentGuardRules.requiresChallengeForBlurRadiusChange(true, com.savegaze.ml.GenderFilter.BOTH, 0))
        assertFalse(ContentGuardRules.requiresChallengeForBlurRadiusChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 5))
        assertFalse(ContentGuardRules.requiresChallengeForBlurRadiusChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 25))
        assertFalse(ContentGuardRules.requiresChallengeForBlurRadiusChange(true, com.savegaze.ml.GenderFilter.NONE, 0))
        assertFalse(ContentGuardRules.requiresChallengeForBlurRadiusChange(false, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 0))

        // Opacity: < 50% requires unlock only when protection is active; >= 50% is always free
        assertTrue(ContentGuardRules.requiresChallengeForOpacityChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 49))
        assertTrue(ContentGuardRules.requiresChallengeForOpacityChange(true, com.savegaze.ml.GenderFilter.MALE_ONLY, 0))
        assertFalse(ContentGuardRules.requiresChallengeForOpacityChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 50))
        assertFalse(ContentGuardRules.requiresChallengeForOpacityChange(true, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 100))
        assertFalse(ContentGuardRules.requiresChallengeForOpacityChange(true, com.savegaze.ml.GenderFilter.NONE, 25))
        assertFalse(ContentGuardRules.requiresChallengeForOpacityChange(false, com.savegaze.ml.GenderFilter.FEMALE_ONLY, 25))

        // Gender change order: NONE -> FEMALE is free even with tamper ON; subsequent change requires challenge
        assertFalse(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.NONE,
                target = com.savegaze.ml.GenderFilter.FEMALE_ONLY
            )
        )
        assertTrue(
            ContentGuardRules.requiresChallengeForGenderChange(
                tamperEnabled = true,
                current = com.savegaze.ml.GenderFilter.FEMALE_ONLY,
                target = com.savegaze.ml.GenderFilter.NONE
            )
        )
    }

    @Test
    fun launcherFinanceIconClickMatchesBankingAppsAndIgnoresOthers() {
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Rocket"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Rocket, 1 notification"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "NexusPay"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.google.android.apps.nexuslauncher", "bKash"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "রকেট"))

        assertFalse(ContentGuardRules.isLauncherFinanceIconClick("com.android.chrome", "Rocket"))
        assertFalse(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Facebook"))
        assertFalse(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Rocket League Sideswipe Game"))
    }

    @Test
    fun financeAppPostVpnPauseRelaunchRulesWorkCorrectly() {
        assertTrue(ContentGuardRules.isStrictVpnStartupFinanceApp("com.dbbl.mbs.apps.main"))
        assertTrue(ContentGuardRules.isStrictVpnStartupFinanceApp("com.dbbl.nexus.pay"))
        assertFalse(ContentGuardRules.isStrictVpnStartupFinanceApp("com.bKash.customerapp"))
        assertFalse(ContentGuardRules.isStrictVpnStartupFinanceApp("com.android.chrome"))

        val rocketVpnMsg =
            "For your security, this app cannot continue because a VPN connection is active. Tap OK to close the app."
        val rocketPinMsg = "Md. Mahbubul Huq Talukder 01310731288 LOGIN Forgot Rocket PIN? Store Locator"
        assertTrue(ContentGuardRules.isFinanceVpnWarningText(rocketVpnMsg))
        assertFalse(ContentGuardRules.isFinanceVpnWarningText(rocketPinMsg))
        assertTrue(ContentGuardRules.isFinanceLoginReadyText(rocketPinMsg))
        assertFalse(ContentGuardRules.isFinanceLoginReadyText("$rocketPinMsg $rocketVpnMsg"))

        val now = 100_000L
        assertTrue(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.dbbl.mbs.apps.main",
                vpnJustPaused = true,
                windowClassName = "com.dbbl.mbs.apps.main.view.activity.startup.AppStartupActivity",
                visibleText = null,
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
        assertTrue(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.dbbl.nexus.pay",
                vpnJustPaused = true,
                windowClassName = "com.dbbl.nexus.pay.ui.splash.SplashActivity",
                visibleText = null,
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
        assertFalse(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.dbbl.mbs.apps.main",
                vpnJustPaused = true,
                windowClassName = "com.dbbl.mbs.apps.main.view.activity.startup.AppStartupActivity",
                visibleText = rocketVpnMsg,
                lastRelaunchAtMs = now - 5_000L,
                nowMs = now
            )
        )
        assertFalse(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.bKash.customerapp",
                vpnJustPaused = true,
                windowClassName = "com.bKash.customerapp.HomeActivity",
                visibleText = "Send Money Cash Out",
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
        assertFalse(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.dbbl.mbs.apps.main",
                vpnJustPaused = true,
                windowClassName = "com.dbbl.mbs.apps.main.view.activity.SendMoneyActivity",
                visibleText = "Enter Amount",
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
        assertTrue(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.bKash.customerapp",
                vpnJustPaused = false,
                windowClassName = "android.app.AlertDialog",
                visibleText = rocketVpnMsg,
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
        assertFalse(
            ContentGuardRules.shouldRelaunchFinanceAppAfterVpnPause(
                pkg = "com.android.chrome",
                vpnJustPaused = true,
                windowClassName = "android.app.AlertDialog",
                visibleText = rocketVpnMsg,
                lastRelaunchAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun trustedFinanceAppsSkipGuardWindowAndMatchGalaxyFinderClicks() {
        val own = "com.savegaze"
        assertTrue(ContentGuardRules.shouldSkipGuardWindow("com.dbbl.mbs.apps.main", "com.dbbl.mbs.apps.main", own))
        assertTrue(ContentGuardRules.shouldSkipGuardWindow("com.samsung.android.honeyboard", "com.dbbl.mbs.apps.main", own))
        assertTrue(ContentGuardRules.shouldSkipGuardWindow("com.dbbl.nexus.pay", "com.dbbl.nexus.pay", own))
        assertTrue(ContentGuardRules.shouldSkipGuardWindow("com.bKash.customerapp", "com.bKash.customerapp", own))
        assertFalse(ContentGuardRules.shouldSkipGuardWindow("com.facebook.katana", "com.facebook.katana", own))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.samsung.android.app.galaxyfinder", "Rocket"))
    }

    @Test
    fun bankingPauseStartsWithoutChallengeAndBlocksNonBankingApps() {
        assertFalse(ContentGuardRules.requiresChallengeForBankingPause(tamperEnabled = true))
        assertFalse(ContentGuardRules.requiresChallengeForBankingPause(tamperEnabled = false))
        assertTrue(ContentGuardRules.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = false))
        assertFalse(ContentGuardRules.requiresChallengeToBypassBankingLock(tamperEnabled = true, canAutoResume = true))
        assertFalse(ContentGuardRules.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = false))
        assertFalse(ContentGuardRules.requiresChallengeToBypassBankingLock(tamperEnabled = false, canAutoResume = true))
    }

    @Test
    fun addAccessibilityServicePreservesOtherServicesAndDeduplicates() {
        val saveGazeFull = "com.savegaze/com.savegaze.service.SaveGazeAccessibilityService"
        val saveGazeShort = "com.savegaze/.service.SaveGazeAccessibilityService"
        val others = "com.focusguard.app/com.focusguard.app.service.FocusAccessibilityService:" +
            "com.teqtic.lockmeout/com.teqtic.lockmeout.services.DetectionAccessibilityService"

        assertEquals(saveGazeFull, ContentGuardRules.addAccessibilityService(null, saveGazeFull))
        assertEquals(saveGazeFull, ContentGuardRules.addAccessibilityService("", saveGazeFull))
        assertEquals(
            "$others:$saveGazeFull",
            ContentGuardRules.addAccessibilityService(others, saveGazeFull)
        )
        assertEquals(
            "$others:$saveGazeFull",
            ContentGuardRules.addAccessibilityService("$others:$saveGazeFull", saveGazeFull)
        )
        assertEquals(
            "$others:$saveGazeShort",
            ContentGuardRules.addAccessibilityService("$others:$saveGazeShort", saveGazeFull)
        )
    }

    @Test
    fun safeModePromptBlocksRebootDialogsAndIgnoresNormalSystemUi() {
        assertTrue(
            ContentGuardRules.isSafeModePrompt(
                "com.android.systemui",
                "Reboot to safe mode. Do you want to reboot into safe mode? This will disable all third-party applications."
            )
        )
        assertTrue(
            ContentGuardRules.isSafeModePrompt(
                "android",
                "Safe mode Tap again to restart your phone in Safe mode"
            )
        )
        assertTrue(
            ContentGuardRules.isSafeModePrompt(
                "com.android.systemui",
                "সেফ মোড রিস্টার্ট"
            )
        )
        assertFalse(
            ContentGuardRules.isSafeModePrompt(
                "com.android.systemui",
                "Notification: How to use safe mode in games"
            )
        )
        assertFalse(
            ContentGuardRules.isSafeModePrompt(
                "com.android.systemui",
                "Power off Restart Emergency call"
            )
        )
        assertFalse(
            ContentGuardRules.isSafeModePrompt(
                "com.android.chrome",
                "Reboot to safe mode"
            )
        )
    }

    @Test
    fun deviceOwnerPoliciesMatchTamperAndAdbSettings() {
        assertEquals(
            ContentGuardRules.DeviceOwnerPolicySpec(
                blockUninstall = false,
                disallowSafeBoot = false,
                disallowDebuggingFeatures = false
            ),
            ContentGuardRules.deviceOwnerPoliciesForState(tamperEnabled = false, blockAdbDebugging = false)
        )
        assertEquals(
            ContentGuardRules.DeviceOwnerPolicySpec(
                blockUninstall = false,
                disallowSafeBoot = false,
                disallowDebuggingFeatures = false
            ),
            ContentGuardRules.deviceOwnerPoliciesForState(tamperEnabled = false, blockAdbDebugging = true)
        )
        assertEquals(
            ContentGuardRules.DeviceOwnerPolicySpec(
                blockUninstall = true,
                disallowSafeBoot = true,
                disallowDebuggingFeatures = false
            ),
            ContentGuardRules.deviceOwnerPoliciesForState(tamperEnabled = true, blockAdbDebugging = false)
        )
        assertEquals(
            ContentGuardRules.DeviceOwnerPolicySpec(
                blockUninstall = true,
                disallowSafeBoot = true,
                disallowDebuggingFeatures = true
            ),
            ContentGuardRules.deviceOwnerPoliciesForState(tamperEnabled = true, blockAdbDebugging = true)
        )
    }

    @Test
    fun bankingPauseAllowsOnlyBankingAndEssentialSystemApps() {
        val own = "com.savegaze"
        val allowed = listOf(
            "com.dbbl.nexus.pay",
            "com.dbbl.mbs.apps.main",
            "com.bKash.customerapp",
            "com.konasl.nagad",
            "com.thecitybank.citytouch",
            "com.savegaze",
            "com.sec.android.app.launcher",
            "com.samsung.android.app.galaxyfinder",
            "com.android.settings",
            "com.samsung.accessibility",
            "com.samsung.android.honeyboard",
            "dev.jason.com.google.android.inputmethod.latin",
            "com.samsung.android.messaging",
            "com.android.systemui"
        )
        allowed.forEach { pkg ->
            assertTrue("Expected allowed in banking mode: $pkg", ContentGuardRules.isAllowedDuringBankingPause(pkg, own))
        }
        val blocked = listOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.google.android.googlequicksearchbox",
            "com.facebook.katana",
            "com.instagram.android",
            "com.google.android.youtube",
            "app.morphe.android.youtube",
            "org.telegram.messenger",
            "com.nuvio.app",
            "com.sec.android.gallery3d",
            "com.google.android.apps.photos"
        )
        blocked.forEach { pkg ->
            assertFalse("Expected blocked in banking mode: $pkg", ContentGuardRules.isAllowedDuringBankingPause(pkg, own))
        }
    }

    @Test
    fun bankingForegroundKeepsBlockedAppAcrossTransientOverlaysAndExemptsZankRemote() {
        val own = "com.savegaze"
        val afterTransientOverFb = ContentGuardRules.resolveBankingForegroundPackage(
            currentForegroundPkg = "com.facebook.katana",
            events = listOf(
                ContentGuardRules.BankingUsageEvent("com.android.systemui", isResumed = true, timestampMs = 1_000L),
                ContentGuardRules.BankingUsageEvent("com.samsung.android.honeyboard", isResumed = true, timestampMs = 1_100L),
                ContentGuardRules.BankingUsageEvent("com.google.android.gms", isResumed = true, timestampMs = 1_200L)
            ),
            ownPkg = own
        )
        assertEquals("com.facebook.katana", afterTransientOverFb)

        val afterSwitchToBank = ContentGuardRules.resolveBankingForegroundPackage(
            currentForegroundPkg = afterTransientOverFb,
            events = listOf(
                ContentGuardRules.BankingUsageEvent("com.dbbl.nexus.pay", isResumed = true, timestampMs = 1_500L)
            ),
            ownPkg = own
        )
        assertEquals("com.dbbl.nexus.pay", afterSwitchToBank)

        val afterSwitchToLauncher = ContentGuardRules.resolveBankingForegroundPackage(
            currentForegroundPkg = "com.android.chrome",
            events = listOf(
                ContentGuardRules.BankingUsageEvent("com.sec.android.app.launcher", isResumed = true, timestampMs = 1_800L)
            ),
            ownPkg = own
        )
        assertEquals("com.sec.android.app.launcher", afterSwitchToLauncher)

        assertTrue(ContentGuardRules.isLocalNetworkVpnExemptPackage("zank.remote"))
        assertTrue(ContentGuardRules.isLocalNetworkVpnExemptPackage("zank.remote.plugin"))
        assertTrue(ContentGuardRules.isLocalNetworkVpnExemptPackage("zank.remote.plugin.test"))
        assertTrue(ContentGuardRules.isLocalNetworkVpnExemptPackage("com.yablio.sendfilestotv"))
        assertFalse(ContentGuardRules.isLocalNetworkVpnExemptPackage("com.android.chrome"))
        assertFalse(ContentGuardRules.isLocalNetworkVpnExemptPackage("com.facebook.katana"))

        assertFalse(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Tap"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Tap Wallet"))
        assertTrue(ContentGuardRules.isVpnTemporaryPausePackage("zank.remote"))
        assertTrue(ContentGuardRules.isVpnTemporaryPausePackage("com.dbbl.nexus.pay"))
        assertFalse(ContentGuardRules.isVpnTemporaryPausePackage("com.android.chrome"))
        assertTrue(ContentGuardRules.shouldKeepFinanceVpnPause("zank.remote"))
        assertTrue(ContentGuardRules.shouldKeepFinanceVpnPause("zank.remote.plugin"))
        assertFalse(ContentGuardRules.shouldKeepFinanceVpnPause("com.facebook.katana"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Zank Remote"))
        assertTrue(ContentGuardRules.isLauncherFinanceIconClick("com.sec.android.app.launcher", "Send Files to TV"))
    }
}
