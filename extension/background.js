importScripts("brand.js", "keywords.js");

const BRAND = self.__saveGazeBrand;
const NATIVE_HOST = BRAND.nativeHost;
const LOCKOUT_DURATION_MS = 5 * 60 * 1000;
const CROSS_BLOCK_LIMIT = 5;
const CROSS_BLOCK_WINDOW_MS = 10 * 60 * 1000;
const STATUS_SYNC_TTL_MS = 20_000;

const NSFW_IMG_THRESHOLD = 0.50;
const SEXY_IMG_THRESHOLD = 0.42;

const DEFAULT_SETTINGS = {
  extensionImageBlur: true,
  protectionEnabled: false,
  genderFilter: "None",
  blurStyle: "SolidBlack",
  blurOpacity: 100,
  blurRadius: 24,
  blurFaces: false,
  standardBlocking: false,
  blockIncognito: false,
  crossBlockLimit: false,
  passwordHash: null,
  customKeywords: [],
  customWebsites: [],
  customApps: []
};

function escapeRegex(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function normalizeHost(raw) {
  let s = (raw || "").trim().toLowerCase();
  s = s.replace(/^https?:\/\//, "").split(/[/?#]/)[0].split(":")[0];
  return s.replace(/^www\./, "").replace(/\.+$/, "");
}

function matchesWholeWord(text, keyword) {
  if (!text || !keyword) return false;
  const trimmedKw = keyword.trim();
  if (!trimmedKw) return false;

  let decodedText = text;
  try {
    decodedText = decodeURIComponent(text.replace(/\+/g, " "));
  } catch {}

  const parts = trimmedKw.split(/[\s+_\-]+/).filter(Boolean);
  if (parts.length === 0) return false;

  const patternStr = "(?<![a-zA-Z0-9])" + parts.map(escapeRegex).join("[\\s+_\\-]+") + "(?![a-zA-Z0-9])";
  return new RegExp(patternStr, "i").test(decodedText);
}

function isDomainMatch(urlOrHost, domains) {
  let host = "";
  try {
    host = normalizeHost(new URL(urlOrHost).hostname);
  } catch {
    host = normalizeHost(urlOrHost);
  }
  if (!host || !host.includes(".")) return null;
  for (const d of domains) {
    const clean = normalizeHost(d);
    if (!clean) continue;
    if (host === clean || host.endsWith("." + clean)) return clean;
  }
  return null;
}

// ── Single Persistent Native Messaging Port (zero .NET 8 fork-bombs) ──
let nativePort = null;
let nativeBackoffUntilMs = 0;
let nativeQueue = Promise.resolve();
let pendingNativeResolve = null;
let lastNativeConnected = false;
let lastNativeHasPassword = false;
let lastUninstallProtection = false;
let lastStatusSyncMs = 0;
let settingsSyncPromise = null;
let activeEngine = "none";

const tabBlurCounts = new Map();
const scanCache = new Map();
const MAX_SCAN_CACHE = 400;

let cachedSettings = { ...DEFAULT_SETTINGS };

function ensureNativePort() {
  if (nativePort) return nativePort;
  if (Date.now() < nativeBackoffUntilMs) return null;
  try {
    nativePort = chrome.runtime.connectNative(NATIVE_HOST);
    nativePort.onMessage.addListener((msg) => {
      nativeBackoffUntilMs = 0;
      if (pendingNativeResolve) {
        const fn = pendingNativeResolve;
        pendingNativeResolve = null;
        fn(msg);
      }
    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
      nativeBackoffUntilMs = Date.now() + 2500;
      lastNativeConnected = false;
      if (pendingNativeResolve) {
        const fn = pendingNativeResolve;
        pendingNativeResolve = null;
        fn({ status: "disconnected" });
      }
    });
    return nativePort;
  } catch {
    nativePort = null;
    lastNativeConnected = false;
    return null;
  }
}

function sendPortOnce(payload, timeoutMs) {
  return new Promise((resolve) => {
    const port = ensureNativePort();
    if (!port) {
      resolve({ status: "error", error: "native_unavailable" });
      return;
    }

    let settled = false;
    const done = (msg) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(msg || { status: "error" });
    };

    const timer = setTimeout(() => {
      if (pendingNativeResolve === done) {
        pendingNativeResolve = null;
        const stale = nativePort;
        nativePort = null;
        try { stale?.disconnect(); } catch {}
      }
      done({ status: "timeout" });
    }, timeoutMs);

    pendingNativeResolve = done;
    try {
      port.postMessage(payload);
    } catch {
      if (pendingNativeResolve === done) pendingNativeResolve = null;
      nativePort = null;
      done({ status: "error", error: "post_failed" });
    }
  });
}

function sendNativePortMessage(payload, timeoutMs = 10_000) {
  const op = nativeQueue.then(() => sendPortOnce(payload, timeoutMs));
  nativeQueue = op.catch(() => {});
  return op;
}

function isEffectiveBlurEnabled(s, nativeConn) {
  if (s.extensionImageBlur === false) return false;
  if (nativeConn) {
    return !!(s.protectionEnabled && s.genderFilter && s.genderFilter !== "None");
  }
  return s.extensionImageBlur !== false;
}

function blurConfigCacheTag() {
  const mode = lastNativeConnected
    ? `onnx:${cachedSettings.protectionEnabled ? 1 : 0}:${cachedSettings.genderFilter || "None"}:${cachedSettings.blurFaces ? 1 : 0}`
    : `nsfwjs:${cachedSettings.extensionImageBlur !== false ? 1 : 0}`;
  return mode;
}

async function readStoredSettings() {
  const { settings } = await chrome.storage.sync.get("settings");
  const merged = { ...DEFAULT_SETTINGS, ...(settings || {}) };
  if (typeof merged.extensionImageBlur !== "boolean") merged.extensionImageBlur = true;
  cachedSettings = merged;
  return merged;
}

async function getMergedSettings(forceRefresh = false) {
  const local = await readStoredSettings();
  const now = Date.now();
  if (!forceRefresh && lastStatusSyncMs > 0 && now - lastStatusSyncMs < STATUS_SYNC_TTL_MS) {
    return {
      settings: local,
      nativeConnected: lastNativeConnected,
      nativeHasPassword: lastNativeHasPassword,
      uninstallProtection: lastUninstallProtection,
      activeEngine
    };
  }

  if (settingsSyncPromise) return settingsSyncPromise;

  settingsSyncPromise = (async () => {
    try {
      const resp = await sendNativePortMessage({ action: "check_status" }, 8000);
      if (resp?.status === "ok" && resp.config) {
        const merged = {
          ...DEFAULT_SETTINGS,
          ...local,
          extensionImageBlur: local.extensionImageBlur !== false,
          protectionEnabled: resp.config.protectionEnabled ?? local.protectionEnabled,
          genderFilter: resp.config.genderFilter ?? local.genderFilter,
          blurStyle: resp.config.blurStyle ?? local.blurStyle,
          blurOpacity: resp.config.blurOpacity ?? local.blurOpacity,
          blurRadius: resp.config.blurRadius ?? local.blurRadius,
          blurFaces: resp.config.blurFaces ?? local.blurFaces,
          standardBlocking: resp.config.standardBlocking ?? local.standardBlocking,
          blockIncognito: resp.config.blockIncognito ?? local.blockIncognito,
          crossBlockLimit: resp.config.crossBlockLimit ?? local.crossBlockLimit,
          customKeywords: resp.config.customKeywords ?? local.customKeywords,
          customWebsites: resp.config.customWebsites ?? local.customWebsites,
          customApps: resp.config.customApps ?? local.customApps
        };
        cachedSettings = merged;
        lastNativeConnected = true;
        lastNativeHasPassword = !!resp.hasPassword;
        lastUninstallProtection = resp.config.uninstallProtection !== false;
        activeEngine = isEffectiveBlurEnabled(merged, true) ? "onnx" : "off";

        await chrome.storage.sync.set({ settings: merged });
        if (resp.config.lockoutUntilMs && resp.config.lockoutUntilMs > Date.now()) {
          await chrome.storage.local.set({ globalLockoutUntil: resp.config.lockoutUntilMs });
        }
        return {
          settings: merged,
          nativeConnected: true,
          nativeHasPassword: lastNativeHasPassword,
          uninstallProtection: lastUninstallProtection,
          activeEngine
        };
      }
    } catch {}
    finally {
      lastStatusSyncMs = Date.now();
      settingsSyncPromise = null;
    }

    lastNativeConnected = false;
    lastNativeHasPassword = false;
    lastUninstallProtection = false;
    activeEngine = local.extensionImageBlur !== false ? "nsfwjs" : "off";
    return {
      settings: local,
      nativeConnected: false,
      nativeHasPassword: false,
      uninstallProtection: false,
      activeEngine
    };
  })();

  return settingsSyncPromise;
}

async function syncSettingsToNative(settings) {
  await sendNativePortMessage({
    action: "sync_lists",
    data: {
      standardBlocking: settings.standardBlocking,
      blockIncognito: settings.blockIncognito,
      crossBlockLimit: settings.crossBlockLimit,
      customKeywords: settings.customKeywords || [],
      customWebsites: settings.customWebsites || [],
      customApps: settings.customApps || []
    }
  }, 6000);
}

async function maybeReloadOnDiskUpdate() {
  try {
    const manifestVer = chrome.runtime.getManifest().version;
    if (BRAND.version && manifestVer && BRAND.version !== manifestVer) {
      const { lastAutoReloadVer = "" } = await chrome.storage.local.get("lastAutoReloadVer");
      if (lastAutoReloadVer !== BRAND.version) {
        await chrome.storage.local.set({ lastAutoReloadVer: BRAND.version });
        chrome.runtime.reload();
        return true;
      }
    }
  } catch {}
  return false;
}

async function injectContentIntoOpenTabs() {
  if (!chrome.scripting?.executeScript) return;
  try {
    const tabs = await chrome.tabs.query({ url: ["http://*/*", "https://*/*"] });
    for (const tab of tabs) {
      if (!tab.id) continue;
      chrome.scripting.executeScript({
        target: { tabId: tab.id },
        files: ["brand.js", "keywords.js", "content.js"]
      }).catch(() => {});
    }
  } catch {}
}

chrome.runtime.onInstalled.addListener(async (details) => {
  if (details.reason === "install") {
    await chrome.storage.sync.set({ settings: DEFAULT_SETTINGS });
    await chrome.storage.local.set({ blockLog: {}, lockouts: {}, globalLockoutUntil: 0 });
  }
  await getMergedSettings(true);
  await injectContentIntoOpenTabs();
});

// Fast tab check: reads cached chrome.storage.sync (< 1ms, zero native host spawns per tab event)
chrome.tabs.onUpdated.addListener(async (tabId, changeInfo, tab) => {
  if (!changeInfo.url && changeInfo.status !== "complete") return;
  const targetUrl = changeInfo.url || tab.url;
  if (!targetUrl) return;

  const lowerUrl = targetUrl.toLowerCase();
  if (
    lowerUrl.startsWith("chrome://") ||
    lowerUrl.startsWith("chrome-extension://") ||
    lowerUrl.startsWith("brave://") ||
    lowerUrl.startsWith("edge://") ||
    lowerUrl.startsWith("about:")
  ) {
    return;
  }

  const settings = await readStoredSettings();
  if (!settings.standardBlocking) return;

  const allDomains = [...(self.__saveGazeDomains || []), ...(settings.customWebsites || [])];
  const matchedDomain = isDomainMatch(targetUrl, allDomains);
  if (matchedDomain) {
    await recordBlockAndRedirect(tabId, targetUrl, `Blocked domain: ${matchedDomain}`);
    return;
  }

  const customKws = settings.customKeywords || [];
  for (const kw of customKws) {
    if (matchesWholeWord(lowerUrl, kw)) {
      await recordBlockAndRedirect(tabId, targetUrl, `Custom blocked keyword: ${kw}`);
      return;
    }
  }
  for (const kw of self.__saveGazeKeywords || []) {
    if (matchesWholeWord(lowerUrl, kw)) {
      await recordBlockAndRedirect(tabId, targetUrl, `Blocked keyword in URL: ${kw}`);
      return;
    }
  }
});

chrome.tabs.onRemoved.addListener((tabId) => {
  tabBlurCounts.delete(tabId);
});

async function recordBlockAndRedirect(tabId, blockedUrl, reason) {
  const settings = await readStoredSettings();
  let domain = blockedUrl;
  try {
    domain = new URL(blockedUrl).hostname || blockedUrl;
  } catch {}

  let triggeredLockout = false;
  let lockoutUntil = 0;

  try {
    const resp = await sendNativePortMessage({
      action: "record_block",
      data: { reason, detail: domain }
    }, 5000);
    if (resp?.triggeredLockout) {
      triggeredLockout = true;
      lockoutUntil = resp.lockoutUntilMs;
    }
  } catch {}

  if (!triggeredLockout && settings.crossBlockLimit) {
    const { blockLog = {} } = await chrome.storage.local.get("blockLog");
    const now = Date.now();
    const list = (blockLog.__all || []).filter((t) => now - t < CROSS_BLOCK_WINDOW_MS);
    list.push(now);
    blockLog.__all = list;

    if (list.length >= CROSS_BLOCK_LIMIT) {
      blockLog.__all = [];
      lockoutUntil = now + LOCKOUT_DURATION_MS;
      triggeredLockout = true;
      const { lockouts = {} } = await chrome.storage.local.get("lockouts");
      lockouts[domain] = lockoutUntil;
      await chrome.storage.local.set({ lockouts, globalLockoutUntil: lockoutUntil });
    }
    await chrome.storage.local.set({ blockLog });
  }

  if (triggeredLockout && lockoutUntil > Date.now()) {
    const lockoutUrl = chrome.runtime.getURL(
      `lockout.html?domain=${encodeURIComponent(domain)}&until=${lockoutUntil}`
    );
    await chrome.tabs.update(tabId, { url: lockoutUrl });
    return;
  }

  const blockedPageUrl = chrome.runtime.getURL(
    `blocked.html?url=${encodeURIComponent(blockedUrl)}&reason=${encodeURIComponent(reason)}`
  );
  await chrome.tabs.update(tabId, { url: blockedPageUrl });
}

// ── Offscreen In-Browser NSFW.js Fallback ──
let creatingOffscreen = false;

async function ensureOffscreen() {
  const existing = await chrome.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT"] });
  if (existing.length > 0) return true;

  if (creatingOffscreen) {
    while (creatingOffscreen) await new Promise((r) => setTimeout(r, 40));
    return true;
  }
  creatingOffscreen = true;
  try {
    await chrome.offscreen.createDocument({
      url: "offscreen.html",
      reasons: ["DOM_PARSER"],
      justification: "On-device browser image blurring fallback when SaveGaze desktop host is offline"
    });
    await new Promise((r) => setTimeout(r, 250));
    return true;
  } catch {
    return false;
  } finally {
    creatingOffscreen = false;
  }
}

async function classifyWithOffscreen(imageDataUrl) {
  const ready = await ensureOffscreen();
  if (!ready) return { status: "error", blur: false, boxes: [], engine: "none" };

  for (let attempt = 0; attempt < 10; attempt++) {
    try {
      const resp = await chrome.runtime.sendMessage({
        type: "OFFSCREEN_CLASSIFY",
        imageDataUrl
      });
      if (resp?.offscreen) {
        if (resp.error || !resp.predictions) {
          return { status: "error", blur: false, boxes: [], engine: "nsfwjs" };
        }
        const p = resp.predictions;
        const isNsfw =
          (p.porn || 0) >= NSFW_IMG_THRESHOLD ||
          (p.hentai || 0) >= NSFW_IMG_THRESHOLD ||
          (p.sexy || 0) >= SEXY_IMG_THRESHOLD;
        activeEngine = "nsfwjs";
        return {
          status: "ok",
          blur: isNsfw,
          style: cachedSettings.blurStyle || "SolidBlack",
          opacity: cachedSettings.blurOpacity ?? 100,
          radius: cachedSettings.blurRadius ?? 24,
          boxes: [],
          protectedFaces: [],
          engine: "nsfwjs",
          score: Math.max(p.porn || 0, p.hentai || 0, p.sexy || 0)
        };
      }
    } catch (err) {
      const msg = String(err?.message || err);
      if (!msg.includes("Receiving end does not exist") || attempt === 9) {
        return { status: "error", blur: false, boxes: [], engine: "nsfwjs" };
      }
      await new Promise((r) => setTimeout(r, 120));
    }
  }
  return { status: "error", blur: false, boxes: [], engine: "nsfwjs" };
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message?.type === "OFFSCREEN_CLASSIFY" || message?.type === "OFFSCREEN_TEST") {
    return;
  }

  (async () => {
    try {
      switch (message.type) {
        case "PING":
          sendResponse({ ok: true, version: chrome.runtime.getManifest().version });
          break;

        case "GET_SETTINGS": {
          const data = await getMergedSettings(!!message.force);
          sendResponse(data);
          break;
        }

        case "GET_BLUR_STATUS": {
          const tabId = message.tabId;
          sendResponse({
            ok: true,
            activeEngine,
            nativeConnected: lastNativeConnected,
            blurredCount: typeof tabId === "number" ? (tabBlurCounts.get(tabId) || 0) : 0
          });
          break;
        }

        case "SAVE_SETTINGS": {
          const next = { ...DEFAULT_SETTINGS, ...(message.settings || {}) };
          cachedSettings = next;
          await chrome.storage.sync.set({ settings: next });
          scanCache.clear();
          await syncSettingsToNative(next);
          sendResponse({ ok: true });
          break;
        }

        case "CHECK_LOCKOUT": {
          const { lockouts = {}, globalLockoutUntil = 0 } = await chrome.storage.local.get([
            "lockouts",
            "globalLockoutUntil"
          ]);
          const now = Date.now();
          const until = Math.max(lockouts[message.domain] || 0, globalLockoutUntil || 0);
          if (until > now) {
            sendResponse({ locked: true, until });
          } else {
            if (lockouts[message.domain]) {
              delete lockouts[message.domain];
              await chrome.storage.local.set({ lockouts });
            }
            sendResponse({ locked: false });
          }
          break;
        }

        case "CONTENT_BLOCKED": {
          if (sender.tab?.id) {
            await recordBlockAndRedirect(sender.tab.id, message.url || sender.tab.url || "", message.reason);
          }
          sendResponse({ ok: true });
          break;
        }

        case "INTIMATE_CAPTION_HIT": {
          sendNativePortMessage({
            action: "intimate_caption_hit",
            data: { caption: message.caption || "[caption]" }
          }, 4000).catch(() => {});
          sendResponse({ ok: true });
          break;
        }

        case "VERIFY_PASSWORD": {
          const resp = await sendNativePortMessage({
            action: "verify_password",
            data: { password: message.password }
          }, 6000);
          if (resp?.status === "ok") {
            sendResponse({ valid: !!resp.valid });
            break;
          }

          const settings = await readStoredSettings();
          if (!settings.passwordHash) {
            sendResponse({ valid: true });
          } else {
            const h1 = await hashPassword(message.password, true);
            const h2 = await hashPassword(message.password, false);
            sendResponse({ valid: h1 === settings.passwordHash || h2 === settings.passwordHash });
          }
          break;
        }

        case "SET_PASSWORD": {
          const s = await readStoredSettings();
          s.passwordHash = message.password ? await hashPassword(message.password, true) : null;
          cachedSettings = s;
          await chrome.storage.sync.set({ settings: s });
          await sendNativePortMessage({
            action: "set_password",
            data: { oldPassword: message.oldPassword || "", newPassword: message.password || "" }
          }, 6000);
          sendResponse({ ok: true });
          break;
        }

        case "NATIVE_DISABLE_INCOGNITO": {
          const resp = await sendNativePortMessage({ action: "disable_incognito" }, 6000);
          sendResponse({ ok: resp?.status === "ok", response: resp });
          break;
        }

        case "SCAN_IMAGE": {
          const result = await scanImageForBlur(message.src || "", message.dataUrl || "", sender.tab?.id);
          sendResponse(result);
          break;
        }

        case "NATIVE_CHECK_STATUS": {
          const resp = await sendNativePortMessage({ action: "check_status" }, 6000);
          sendResponse({ ok: resp?.status === "ok", response: resp });
          break;
        }

        default:
          sendResponse({ error: "Unknown message type" });
      }
    } catch (err) {
      sendResponse({ error: err.message });
    }
  })();
  return true;
});

async function hashPassword(password, prefixedSalt) {
  const payload = prefixedSalt
    ? BRAND.passwordSaltPrefix + password
    : password + BRAND.legacyPasswordSaltSuffix;
  const data = new TextEncoder().encode(payload);
  const hashBuffer = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(hashBuffer))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

chrome.alarms.create("cleanup-lockouts", { periodInMinutes: 1 });
chrome.alarms.create("sync-native-status", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name === "sync-native-status") {
    const reloaded = await maybeReloadOnDiskUpdate();
    if (!reloaded) await getMergedSettings(true);
    return;
  }
  if (alarm.name === "cleanup-lockouts") {
    const { lockouts = {}, globalLockoutUntil = 0 } = await chrome.storage.local.get([
      "lockouts",
      "globalLockoutUntil"
    ]);
    const now = Date.now();
    let changed = false;
    for (const domain of Object.keys(lockouts)) {
      if (lockouts[domain] <= now) {
        delete lockouts[domain];
        changed = true;
      }
    }
    if (changed) await chrome.storage.local.set({ lockouts });
    if (globalLockoutUntil && globalLockoutUntil <= now) {
      await chrome.storage.local.set({ globalLockoutUntil: 0 });
    }
  }
});

chrome.management.onUninstalled.addListener(async (id) => {
  try {
    await sendNativePortMessage({ action: "extension_uninstalled", extensionId: id }, 3000);
  } catch {}
});

chrome.runtime.onStartup.addListener(async () => {
  await getMergedSettings(true);
  await injectContentIntoOpenTabs();
});

// One-time bootstrap on service worker wake so already-open tabs upgrade immediately
(async () => {
  const reloaded = await maybeReloadOnDiskUpdate();
  if (reloaded) return;
  await getMergedSettings(true);
  await injectContentIntoOpenTabs();
})();

function bytesToBase64(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

// Preserve compact JPEG/PNG as-is (avoids double-JPEG loss on small crops); re-encode WebP/AVIF/oversized to <=448px JPEG q=0.90
async function blobToJpegDataUrl(blob) {
  const mime = (blob.type || "").toLowerCase();
  if ((mime === "image/jpeg" || mime === "image/png") && blob.size <= 350_000) {
    const buf = await blob.arrayBuffer();
    return `data:${mime};base64,` + bytesToBase64(new Uint8Array(buf));
  }
  if (typeof createImageBitmap === "function" && typeof OffscreenCanvas === "function") {
    const bmp = await createImageBitmap(blob);
    try {
      const maxDim = 448;
      const scale = Math.min(1, maxDim / Math.max(bmp.width, bmp.height, 1));
      const w = Math.max(1, Math.round(bmp.width * scale));
      const h = Math.max(1, Math.round(bmp.height * scale));
      const canvas = new OffscreenCanvas(w, h);
      const ctx = canvas.getContext("2d");
      ctx.drawImage(bmp, 0, 0, w, h);
      const jpegBlob = await canvas.convertToBlob({ type: "image/jpeg", quality: 0.90 });
      const buf = await jpegBlob.arrayBuffer();
      return "data:image/jpeg;base64," + bytesToBase64(new Uint8Array(buf));
    } finally {
      bmp.close();
    }
  }
  const buf = await blob.arrayBuffer();
  const outMime = mime.startsWith("image/") ? mime : "image/jpeg";
  return `data:${outMime};base64,` + bytesToBase64(new Uint8Array(buf));
}

async function resolveImageDataUrl(src, dataUrl) {
  if (dataUrl && (dataUrl.startsWith("data:image/jpeg;base64,") || dataUrl.startsWith("data:image/png;base64,")) && dataUrl.length <= 500_000) {
    return dataUrl;
  }

  const inline =
    dataUrl && dataUrl.startsWith("data:image/") && !dataUrl.startsWith("data:image/svg")
      ? dataUrl
      : src && src.startsWith("data:image/") && !src.startsWith("data:image/svg")
        ? src
        : null;

  if (inline) {
    try {
      const resp = await fetch(inline);
      const blob = await resp.blob();
      if (blob.size < 64 || blob.size > 5_000_000) return null;
      return await blobToJpegDataUrl(blob);
    } catch {
      return inline;
    }
  }

  if (!src || !/^https?:\/\//i.test(src)) return null;
  if (/\.svg(?:[?#]|$)/i.test(src)) return null;

  for (const opts of [{}, { credentials: "omit" }]) {
    try {
      const resp = await fetch(src, opts);
      if (!resp.ok) continue;
      const ct = (resp.headers.get("content-type") || "").toLowerCase();
      if (ct.includes("svg")) return null;
      const blob = await resp.blob();
      if (blob.size < 64 || blob.size > 5_000_000) return null;
      return await blobToJpegDataUrl(blob);
    } catch {}
  }
  return null;
}

function cacheKeyForImage(src, dataUrl) {
  const base = src && !src.startsWith("data:")
    ? src
    : (() => {
        const raw = dataUrl || src || "";
        return `${raw.length}:${raw.slice(0, 48)}:${raw.slice(-32)}`;
      })();
  return base ? `${base}|${blurConfigCacheTag()}` : "";
}

async function scanImageForBlur(src, dataUrl, tabId) {
  // Always read fresh cached settings; only hit desktop port (deduplicated) when TTL expired
  const state = await getMergedSettings(false);
  if (!isEffectiveBlurEnabled(state.settings, state.nativeConnected)) {
    return { status: "ok", blur: false, boxes: [], engine: "off" };
  }

  const key = cacheKeyForImage(src, dataUrl);
  if (key && scanCache.has(key)) {
    const cached = scanCache.get(key);
    if (cached?.blur && typeof tabId === "number") {
      tabBlurCounts.set(tabId, (tabBlurCounts.get(tabId) || 0) + 1);
    }
    return cached;
  }

  const imageDataUrl = await resolveImageDataUrl(src, dataUrl);
  if (!imageDataUrl || imageDataUrl.length > 2_100_000) {
    return { status: "ok", blur: false, boxes: [] };
  }

  let res = null;
  if (state.nativeConnected) {
    res = await sendNativePortMessage({ action: "scan_image", data: { imageBase64: imageDataUrl } }, 15_000);
    if (res?.status === "error" || res?.status === "disconnected") {
      res = await sendNativePortMessage({ action: "scan_image", data: { imageBase64: imageDataUrl } }, 15_000);
    }
    if (res?.status === "ok") {
      activeEngine = "onnx";
      res.engine = "onnx";
    }
  }

  // Automatic in-browser NSFW.js offscreen fallback when desktop ONNX host is offline or timed out
  if (!res || res.status !== "ok") {
    res = await classifyWithOffscreen(imageDataUrl);
  }

  if (key && res?.status === "ok") {
    if (scanCache.size >= MAX_SCAN_CACHE) {
      const oldest = scanCache.keys().next().value;
      scanCache.delete(oldest);
    }
    scanCache.set(key, res);
  }

  if (res?.blur && typeof tabId === "number") {
    tabBlurCounts.set(tabId, (tabBlurCounts.get(tabId) || 0) + 1);
  }
  return res;
}
