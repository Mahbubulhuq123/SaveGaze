package com.savegaze.guard

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure Kotlin decision & matching engine for ContentGuard features:
 * - Domain blocking (exact + subdomain match, `www.` normalized)
 * - Whole-word keyword matching (strict word boundaries matching desktop extension)
 * - Cross-block tracking (5 blocks in 10 minutes -> 5-minute lockout)
 * - Salted SHA-256 master password hashing & Android Settings tamper detection
 */
object ContentGuardRules {

    const val CROSS_BLOCK_LIMIT = 5
    const val CROSS_BLOCK_WINDOW_MS = 10 * 60 * 1000L
    const val LOCKOUT_DURATION_MS = 5 * 60 * 1000L
    const val CHALLENGE_SECONDS = 40
    private const val PASSWORD_SALT = "contentguard_salt_2024:"

    data class BlockDecision(
        val blocked: Boolean,
        val reason: String = "",
        val matchedItem: String = ""
    )

    data class CrossBlockUpdate(
        val timestamps: List<Long>,
        val lockoutUntilMs: Long,
        val triggeredLockout: Boolean
    )

    fun normalizeHost(rawHostOrUrl: String): String {
        var s = rawHostOrUrl.trim().lowercase()
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringBefore(':')
        return s.removePrefix("www.").trimEnd('.')
    }

    fun buildActiveDomains(
        customWebsites: Set<String>,
        blockSocialDistractions: Boolean = false
    ): Set<String> {
        val out = HashSet<String>(ContentGuardLists.DEFAULT_ADULT_DOMAINS.size + customWebsites.size + 16)
        out.addAll(ContentGuardLists.DEFAULT_ADULT_DOMAINS)
        out.addAll(ContentGuardLists.GAMBLING_DOMAINS)
        if (blockSocialDistractions) {
            out.addAll(ContentGuardLists.OPTIONAL_SOCIAL_DOMAINS)
        }
        for (site in customWebsites) {
            val clean = normalizeHost(site)
            if (clean.isNotEmpty()) out.add(clean)
        }
        return out
    }

    fun isDomainBlocked(hostOrUrl: String, blockedDomains: Set<String>): String? {
        val host = normalizeHost(hostOrUrl)
        if (host.isEmpty() || !host.contains('.')) return null
        for (domain in blockedDomains) {
            val cleanDomain = normalizeHost(domain)
            if (cleanDomain.isEmpty()) continue
            if (host == cleanDomain || host.endsWith(".$cleanDomain")) {
                return cleanDomain
            }
        }
        return null
    }

    fun safeUrlDecode(raw: String): String {
        return try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }

    fun matchesWholeWordKeyword(text: String, keyword: String): Boolean {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty()) return false
        val escaped = Regex.escape(kw)
        val pattern = Regex("(?<![a-zA-Z0-9])$escaped(?![a-zA-Z0-9])", RegexOption.IGNORE_CASE)
        return pattern.containsMatchIn(text)
    }

    /**
     * Checks a URL string or typed search bar query for blocked domains or any single blocked keyword (default or custom).
     */
    fun checkSearchOrInputText(
        rawInput: String,
        blockedDomains: Set<String>,
        customKeywords: Set<String>,
        keywordBlockerEnabled: Boolean = true
    ): BlockDecision = checkUrl(rawInput, blockedDomains, customKeywords, keywordBlockerEnabled)

    fun checkUrl(
        rawUrl: String,
        blockedDomains: Set<String>,
        customKeywords: Set<String>,
        keywordBlockerEnabled: Boolean = true
    ): BlockDecision {
        if (rawUrl.isBlank()) return BlockDecision(false)
        val decoded = safeUrlDecode(rawUrl).lowercase()

        val matchedDomain = isDomainBlocked(decoded, blockedDomains)
        if (matchedDomain != null) {
            return BlockDecision(true, "Blocked Website", matchedDomain)
        }

        if (keywordBlockerEnabled) {
            for (kw in customKeywords) {
                if (matchesWholeWordKeyword(decoded, kw)) {
                    return BlockDecision(true, "Custom Blocked Keyword", kw)
                }
            }
            for (kw in ContentGuardLists.DEFAULT_KEYWORDS) {
                if (matchesWholeWordKeyword(decoded, kw)) {
                    return BlockDecision(true, "Blocked Adult Keyword in URL", kw)
                }
            }
        }

        return BlockDecision(false)
    }

    /**
     * Checks visible screen/page text using desktop ContentGuard rules:
     * - Custom keyword -> instant block (1 hit)
     * - Default adult keywords -> blocks when >= [threshold] distinct keywords match (default 3)
     */
    fun checkVisibleScreenText(
        screenText: String,
        customKeywords: Set<String>,
        blockedDomains: Set<String>,
        threshold: Int = 3
    ): BlockDecision {
        if (screenText.isBlank()) return BlockDecision(false)
        val clipped = if (screenText.length > 50_000) screenText.substring(0, 50_000) else screenText

        for (kw in customKeywords) {
            if (matchesWholeWordKeyword(clipped, kw)) {
                return BlockDecision(true, "Custom Keyword Detected", kw)
            }
        }

        // Check explicit domain names appearing in address/title text
        for (domain in blockedDomains) {
            if (domain.length >= 5 && matchesWholeWordKeyword(clipped, domain)) {
                return BlockDecision(true, "Blocked Domain on Screen", domain)
            }
        }

        var hitCount = 0
        var lastHit = ""
        for (kw in ContentGuardLists.DEFAULT_KEYWORDS) {
            if (matchesWholeWordKeyword(clipped, kw)) {
                hitCount++
                lastHit = kw
                if (hitCount >= threshold) {
                    return BlockDecision(true, "Adult Keywords on Screen ($hitCount matches)", lastHit)
                }
            }
        }
        return BlockDecision(false)
    }

    fun recordCrossBlockEvent(
        existingTimestamps: List<Long>,
        nowMs: Long,
        lockoutEnabled: Boolean = true
    ): CrossBlockUpdate {
        val windowStart = nowMs - CROSS_BLOCK_WINDOW_MS
        val recent = existingTimestamps.filter { it >= windowStart }.toMutableList()
        recent.add(nowMs)
        return if (lockoutEnabled && recent.size >= CROSS_BLOCK_LIMIT) {
            CrossBlockUpdate(
                timestamps = emptyList(),
                lockoutUntilMs = nowMs + LOCKOUT_DURATION_MS,
                triggeredLockout = true
            )
        } else {
            CrossBlockUpdate(
                timestamps = recent,
                lockoutUntilMs = 0L,
                triggeredLockout = false
            )
        }
    }

    fun hashPassword(password: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((PASSWORD_SALT + password).toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verifyPassword(inputPassword: String, storedHash: String?): Boolean {
        if (storedHash.isNullOrBlank()) return true
        return hashPassword(inputPassword) == storedHash
    }

    /**
     * Detects when the user opens Android Settings, Accessibility, PackageInstaller, or Launcher screens
     * that can disable or uninstall SaveGaze protection.
     */
    fun isTamperSettingsScreen(
        packageName: String,
        visibleText: String,
        deviceAdminActive: Boolean = false
    ): Boolean {
        val isLauncher = packageName.contains("launcher", ignoreCase = true) || packageName == "com.miui.home"
        if (packageName !in ContentGuardLists.SETTINGS_PACKAGES && !isLauncher) return false
        val lower = visibleText.lowercase()
        if (!lower.contains("savegaze")) return false

        // Launcher long-press / home-screen uninstall confirmation dialogs
        if (isLauncher) {
            return lower.contains("uninstall") ||
                lower.contains("remove this app") ||
                lower.contains("delete this app")
        }

        // Samsung Accessibility settings: any screen referencing SaveGaze can disable the service
        if (packageName == "com.samsung.accessibility") {
            return true
        }

        // PackageInstaller: allow APK install / update / ADB install prompts (even if wording contains "not be removed"),
        // while strictly blocking uninstall dialogs.
        if (packageName.contains("packageinstaller")) {
            return lower.contains("uninstall") ||
                lower.contains("remove this app") ||
                lower.contains("remove app") ||
                lower.contains("delete this app")
        }

        // Allow activating Device Admin ONLY while Device Admin is not yet active (once active, block all admin screens)
        val isActivatingAdmin = !deviceAdminActive &&
            lower.contains("activate") &&
            !lower.contains("deactivate") &&
            (lower.contains("admin") || lower.contains("device policy")) &&
            !lower.contains("force stop") &&
            !lower.contains("uninstall")
        if (isActivatingAdmin) return false

        val hardDangerSignals = listOf(
            "uninstall", "force stop", "deactivate", "device admin",
            "accessibility", "vpn", "disconnect", "clear data", "clear storage"
        )
        // Allow Settings -> "Install unknown apps" ("Allow from this source") needed for in-app updates
        val isUnknownSourcesScreen = lower.contains("unknown apps") ||
            lower.contains("allow from this source") ||
            lower.contains("install unknown")
        if (isUnknownSourcesScreen && hardDangerSignals.none { lower.contains(it) }) {
            return false
        }

        // Allow OEM install/update prompts (e.g., USB/ADB install dialogs) when no tamper actions are present
        val isInstallOrUpdatePrompt = (lower.contains("update") || lower.contains("install")) &&
            hardDangerSignals.none { lower.contains(it) } &&
            !lower.contains("remove this app")
        if (isInstallOrUpdatePrompt) return false

        return hardDangerSignals.any { lower.contains(it) } ||
            lower.contains("turn off") ||
            lower.contains("remove")
    }

    fun requiresChallengeForGenderChange(
        tamperEnabled: Boolean,
        current: com.savegaze.ml.GenderFilter,
        target: com.savegaze.ml.GenderFilter
    ): Boolean {
        if (current == target) return false
        return tamperEnabled && current != com.savegaze.ml.GenderFilter.NONE
    }

    fun isBlurProtectionActive(
        tamperEnabled: Boolean,
        genderFilter: com.savegaze.ml.GenderFilter
    ): Boolean = tamperEnabled && genderFilter != com.savegaze.ml.GenderFilter.NONE

    fun requiresChallengeForSensitivityChange(): Boolean = false

    fun requiresChallengeForBlurRadiusChange(
        tamperEnabled: Boolean,
        genderFilter: com.savegaze.ml.GenderFilter,
        targetRadiusPx: Int
    ): Boolean = isBlurProtectionActive(tamperEnabled, genderFilter) && targetRadiusPx < 5

    fun requiresChallengeForOpacityChange(
        tamperEnabled: Boolean,
        genderFilter: com.savegaze.ml.GenderFilter,
        targetOpacityPercent: Int
    ): Boolean = isBlurProtectionActive(tamperEnabled, genderFilter) && targetOpacityPercent < 50

    data class DeviceOwnerPolicySpec(
        val blockUninstall: Boolean,
        val disallowSafeBoot: Boolean,
        val disallowDebuggingFeatures: Boolean
    )

    fun deviceOwnerPoliciesForState(
        tamperEnabled: Boolean,
        blockAdbDebugging: Boolean
    ): DeviceOwnerPolicySpec = DeviceOwnerPolicySpec(
        blockUninstall = tamperEnabled,
        disallowSafeBoot = tamperEnabled,
        disallowDebuggingFeatures = tamperEnabled && blockAdbDebugging
    )

    fun isSafeModePrompt(packageName: String, visibleText: String): Boolean {
        val pkg = packageName.trim().lowercase()
        val isSystemOrSettings = pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg in ContentGuardLists.SETTINGS_PACKAGES
        if (!isSystemOrSettings) return false
        val lower = visibleText.lowercase()
        val mentionsSafeMode = lower.contains("safe mode") ||
            lower.contains("সেফ মোড") ||
            lower.contains("নিরাপদ মোড")
        if (!mentionsSafeMode) return false
        return lower.contains("reboot") ||
            lower.contains("restart") ||
            lower.contains("third-party") ||
            lower.contains("third party") ||
            lower.contains("disable all") ||
            lower.contains("downloaded apps") ||
            lower.contains("tap again") ||
            lower.contains("turn off") ||
            lower.contains("রিস্টার্ট") ||
            lower.contains("রিবুট")
    }

    fun requiresChallengeForBankingPause(tamperEnabled: Boolean): Boolean = false

    fun requiresChallengeToBypassBankingLock(
        tamperEnabled: Boolean,
        canAutoResume: Boolean = false
    ): Boolean = tamperEnabled && !canAutoResume

    fun addAccessibilityService(existingEnabled: String?, componentFlattened: String): String {
        val target = componentFlattened.trim()
        if (target.isEmpty()) return existingEnabled.orEmpty()
        val targetNorm = normalizeComponentName(target)
        val entries = existingEnabled
            ?.split(':')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it.contains('/') }
            .orEmpty()
        if (entries.any { normalizeComponentName(it) == targetNorm }) {
            return entries.joinToString(":")
        }
        return (entries + target).joinToString(":")
    }

    private fun normalizeComponentName(flattened: String): String {
        val slash = flattened.indexOf('/')
        if (slash <= 0 || slash >= flattened.lastIndex) return flattened
        val pkg = flattened.substring(0, slash)
        val cls = flattened.substring(slash + 1)
        return if (cls.startsWith(".")) "$pkg/$pkg$cls" else "$pkg/$cls"
    }

    data class BankingUsageEvent(
        val packageName: String,
        val isResumed: Boolean,
        val timestampMs: Long
    )

    fun isTransientBankingOverlayPackage(pkg: String?): Boolean {
        val lower = pkg?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        return lower == "com.android.systemui" ||
            lower.contains("permissioncontroller") ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard") ||
            lower.contains("honeyboard") ||
            lower.contains("biometrics") ||
            lower == "com.google.android.gms" ||
            lower == "com.android.intentresolver" ||
            lower == "android"
    }

    fun resolveBankingForegroundPackage(
        currentForegroundPkg: String?,
        events: List<BankingUsageEvent>,
        ownPkg: String
    ): String? {
        var active = currentForegroundPkg
        for (ev in events) {
            if (!ev.isResumed || ev.packageName.isBlank()) continue
            if (!isTransientBankingOverlayPackage(ev.packageName)) {
                active = ev.packageName
            } else if (active == null || isAllowedDuringBankingPause(active, ownPkg)) {
                active = ev.packageName
            }
        }
        return active
    }

    fun isLocalNetworkVpnExemptPackage(pkg: String?): Boolean {
        val p = pkg?.trim()?.lowercase().orEmpty()
        if (p.isEmpty()) return false
        return ContentGuardLists.LOCAL_NETWORK_EXEMPT_PACKAGES.any { it.equals(p, ignoreCase = true) } ||
            p == "zank.remote" ||
            p.startsWith("zank.remote.")
    }

    fun isAllowedDuringBankingPause(pkg: String?, ownPkg: String): Boolean {
        if (pkg.isNullOrBlank()) return true
        val p = pkg.trim()
        val lower = p.lowercase()
        if (p.equals(ownPkg, ignoreCase = true) || isTrustedFinanceApp(p)) return true
        // Home / launchers / app finder (exclude quicksearchbox — Google app has a built-in browser & Discover feed)
        if (lower.contains("launcher") ||
            lower == "com.miui.home" ||
            lower.contains("trebuchet") ||
            lower.endsWith(".home") ||
            lower.contains("galaxyfinder")
        ) {
            return true
        }
        return lower == "com.android.systemui" ||
            lower == "com.android.settings" ||
            lower == "com.samsung.accessibility" ||
            lower.contains("permissioncontroller") ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard") ||
            lower.contains("honeyboard") ||
            lower.contains("biometrics") ||
            lower == "com.google.android.gms" ||
            lower == "com.android.intentresolver" ||
            lower == "android" ||
            lower == "com.samsung.android.messaging" ||
            lower == "com.google.android.apps.messaging" ||
            lower == "com.android.mms" ||
            lower == "com.android.phone" ||
            lower == "com.android.server.telecom" ||
            lower.contains("incallui") ||
            lower.contains("dialer")
    }

    fun resolveEffectiveWindowPackage(eventPkg: String, activeWindowPkg: String?): String {
        val active = activeWindowPkg?.trim().orEmpty()
        return if (active.isNotEmpty()) active else eventPkg.trim()
    }

    fun shouldSkipGuardWindow(eventPkg: String, activeWindowPkg: String?, ownPkg: String): Boolean {
        val active = activeWindowPkg?.trim().orEmpty()
        if (active == ownPkg || eventPkg == ownPkg) return true
        val effective = resolveEffectiveWindowPackage(eventPkg, activeWindowPkg)
        return effective == "com.android.systemui" ||
            effective.contains("permissioncontroller", ignoreCase = true) ||
            isTrustedFinanceApp(effective)
    }

    fun isTrustedFinanceApp(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        if (p.isEmpty()) return false
        return ContentGuardLists.TRUSTED_FINANCE_PACKAGES.any { it.equals(p, ignoreCase = true) }
    }

    fun isVpnTemporaryPausePackage(pkg: String?): Boolean =
        isTrustedFinanceApp(pkg) || isLocalNetworkVpnExemptPackage(pkg)

    /**
     * Keeps the temporary VPN pause active while transient payment overlays (IME keyboard,
     * biometric prompt, permission dialog, SMS OTP autofill) appear over a banking or LAN app.
     */
    fun shouldKeepFinanceVpnPause(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        if (p.isEmpty()) return true
        if (isVpnTemporaryPausePackage(p)) return true
        val lower = p.lowercase()
        return lower == "com.android.systemui" ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("gboard") ||
            lower.contains("honeyboard") ||
            lower.contains("biometrics") ||
            lower.contains("permissioncontroller") ||
            lower == "com.google.android.gms"
    }

    fun isLauncherFinanceIconClick(eventPkg: String?, labelText: String?): Boolean {
        val pkg = eventPkg?.trim()?.lowercase().orEmpty()
        val isLauncher = pkg.contains("launcher") || pkg == "com.miui.home" ||
            pkg.contains("trebuchet") || pkg.endsWith(".home") ||
            pkg.contains("galaxyfinder") || pkg.contains("finder") || pkg.contains("quicksearchbox")
        if (!isLauncher) return false
        val raw = labelText?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty() || raw.length > 64) return false
        val primary = raw.substringBefore(',').substringBefore('\n').trim()
        return ContentGuardLists.TRUSTED_FINANCE_APP_LABELS.any { lbl ->
            primary == lbl || primary.startsWith("$lbl (") || primary.startsWith("$lbl:")
        } || ContentGuardLists.LOCAL_NETWORK_EXEMPT_APP_LABELS.any { lbl ->
            primary == lbl || primary.startsWith("$lbl (") || primary.startsWith("$lbl:")
        }
    }

    const val FINANCE_RELAUNCH_COOLDOWN_MS = 15_000L

    fun isStrictVpnStartupFinanceApp(pkg: String?): Boolean {
        val p = pkg?.trim().orEmpty()
        if (p.isEmpty()) return false
        return ContentGuardLists.STRICT_VPN_STARTUP_FINANCE_PACKAGES.any { it.equals(p, ignoreCase = true) }
    }

    fun isFinanceVpnWarningText(visibleText: String?): Boolean {
        val lower = visibleText?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        val hasVpnWord = Regex("\\bvpn\\b").containsMatchIn(lower)
        if (!hasVpnWord) return false
        return lower.contains("cannot continue") ||
            lower.contains("active") ||
            lower.contains("detected") ||
            lower.contains("disable") ||
            lower.contains("turn off") ||
            lower.contains("disconnect") ||
            lower.contains("close the app") ||
            lower.contains("security") ||
            lower.contains("not allowed") ||
            lower.contains("restricted")
    }

    fun isFinanceLoginReadyText(visibleText: String?): Boolean {
        val lower = visibleText?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty() || isFinanceVpnWarningText(lower)) return false
        return lower.contains("forgot rocket pin") ||
            lower.contains("enter pin") ||
            lower.contains("forgot pin") ||
            lower.contains("store locator") ||
            Regex("\\blogin\\b").containsMatchIn(lower)
    }

    fun isStartupOrDialogClassName(className: String?): Boolean {
        val lower = className?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        return lower.contains("startup") ||
            lower.contains("splash") ||
            lower.contains("dialog") ||
            lower.contains("alert") ||
            lower.contains("launcher")
    }

    fun shouldRelaunchFinanceAppAfterVpnPause(
        pkg: String?,
        vpnJustPaused: Boolean,
        windowClassName: String?,
        visibleText: String?,
        lastRelaunchAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!isTrustedFinanceApp(pkg)) return false
        if (lastRelaunchAtMs > 0L && (nowMs - lastRelaunchAtMs) < FINANCE_RELAUNCH_COOLDOWN_MS) {
            return false
        }
        if (isFinanceVpnWarningText(visibleText)) return true
        return vpnJustPaused &&
            isStrictVpnStartupFinanceApp(pkg) &&
            isStartupOrDialogClassName(windowClassName)
    }
}
