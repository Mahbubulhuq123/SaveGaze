importScripts("brand.js", "keywords.js");

const BRAND = self.__saveGazeBrand;
const NATIVE_HOST = BRAND.nativeHost;
const LOCKOUT_DURATION_MS = 5 * 60 * 1000;
const CROSS_BLOCK_LIMIT = 5;
const CROSS_BLOCK_WINDOW_MS = 10 * 60 * 1000;

const DEFAULT_SETTINGS = {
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

let cachedBlurConfig = {
  protectionEnabled: false,
  genderFilter: "None",
  blurStyle: "SolidBlack",
  blurOpacity: 100,
  blurRadius: 24,
  blurFaces: false
};
let lastStatusSyncMs = 0;

function updateCachedBlurConfig(merged) {
  if (!merged) return;
  cachedBlurConfig = {
    protectionEnabled: !!merged.protectionEnabled,
    genderFilter: merged.genderFilter || "None",
    blurStyle: merged.blurStyle || "SolidBlack",
    blurOpacity: typeof merged.blurOpacity === "number" ? merged.blurOpacity : 100,
    blurRadius: typeof merged.blurRadius === "number" ? merged.blurRadius : 24,
    blurFaces: !!merged.blurFaces
  };
}

function blurConfigCacheTag() {
  return `${cachedBlurConfig.protectionEnabled ? 1 : 0}:${cachedBlurConfig.genderFilter}:${cachedBlurConfig.blurFaces ? 1 : 0}`;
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

async function getMergedSettings() {
  const { settings = DEFAULT_SETTINGS } = await chrome.storage.sync.get("settings");
  try {
    const resp = await chrome.runtime.sendNativeMessage(NATIVE_HOST, { action: "check_status" });
    if (resp?.status === "ok" && resp.config) {
      const merged = {
        ...DEFAULT_SETTINGS,
        ...settings,
        protectionEnabled: resp.config.protectionEnabled ?? settings.protectionEnabled,
        genderFilter: resp.config.genderFilter ?? settings.genderFilter,
        blurStyle: resp.config.blurStyle ?? settings.blurStyle,
        blurOpacity: resp.config.blurOpacity ?? settings.blurOpacity,
        blurRadius: resp.config.blurRadius ?? settings.blurRadius,
        blurFaces: resp.config.blurFaces ?? settings.blurFaces,
        standardBlocking: resp.config.standardBlocking ?? settings.standardBlocking,
        blockIncognito: resp.config.blockIncognito ?? settings.blockIncognito,
        crossBlockLimit: resp.config.crossBlockLimit ?? settings.crossBlockLimit,
        customKeywords: resp.config.customKeywords ?? settings.customKeywords,
        customWebsites: resp.config.customWebsites ?? settings.customWebsites,
        customApps: resp.config.customApps ?? settings.customApps
      };
      updateCachedBlurConfig(merged);
      lastStatusSyncMs = Date.now();
      await chrome.storage.sync.set({ settings: merged });
      if (resp.config.lockoutUntilMs && resp.config.lockoutUntilMs > Date.now()) {
        await chrome.storage.local.set({ globalLockoutUntil: resp.config.lockoutUntilMs });
      }
      return {
        settings: merged,
        nativeConnected: true,
        nativeHasPassword: !!resp.hasPassword,
        uninstallProtection: resp.config.uninstallProtection !== false
      };
    }
  } catch {}
  // Standalone (no desktop app): default OFF for fresh users (desktop config overrides when synced)
  const fallback = { ...DEFAULT_SETTINGS, ...settings };
  updateCachedBlurConfig(fallback);
  return { settings: fallback, nativeConnected: false, nativeHasPassword: false, uninstallProtection: false };
}

async function syncSettingsToNative(settings) {
  try {
    await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
      action: "sync_lists",
      data: {
        standardBlocking: settings.standardBlocking,
        blockIncognito: settings.blockIncognito,
        crossBlockLimit: settings.crossBlockLimit,
        customKeywords: settings.customKeywords || [],
        customWebsites: settings.customWebsites || [],
        customApps: settings.customApps || []
      }
    });
  } catch {}
}

chrome.runtime.onInstalled.addListener(async (details) => {
  if (details.reason === "install") {
    await chrome.storage.sync.set({ settings: DEFAULT_SETTINGS });
    await chrome.storage.local.set({ blockLog: {}, lockouts: {}, globalLockoutUntil: 0 });
  }
  await getMergedSettings();
  await injectContentIntoOpenTabs();
});

chrome.tabs.onUpdated.addListener(async (tabId, changeInfo, tab) => {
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

  const { settings } = await getMergedSettings();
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

async function recordBlockAndRedirect(tabId, blockedUrl, reason) {
  const { settings } = await getMergedSettings();
  let domain = blockedUrl;
  try {
    domain = new URL(blockedUrl).hostname || blockedUrl;
  } catch {}

  let triggeredLockout = false;
  let lockoutUntil = 0;

  try {
    const resp = await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
      action: "record_block",
      data: { reason, detail: domain }
    });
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

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  (async () => {
    try {
      switch (message.type) {
        case "PING":
          sendResponse({ ok: true, version: chrome.runtime.getManifest().version });
          break;

        case "GET_SETTINGS": {
          const data = await getMergedSettings();
          sendResponse(data);
          break;
        }

        case "SAVE_SETTINGS": {
          await chrome.storage.sync.set({ settings: message.settings });
          await syncSettingsToNative(message.settings);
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
          try {
            await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
              action: "intimate_caption_hit",
              data: { caption: message.caption || "[caption]" }
            });
          } catch {}
          sendResponse({ ok: true });
          break;
        }

        case "VERIFY_PASSWORD": {
          try {
            const resp = await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
              action: "verify_password",
              data: { password: message.password }
            });
            if (resp?.status === "ok") {
              sendResponse({ valid: !!resp.valid });
              break;
            }
          } catch {}

          const { settings = DEFAULT_SETTINGS } = await chrome.storage.sync.get("settings");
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
          const { settings: s = DEFAULT_SETTINGS } = await chrome.storage.sync.get("settings");
          s.passwordHash = message.password ? await hashPassword(message.password, true) : null;
          await chrome.storage.sync.set({ settings: s });
          try {
            await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
              action: "set_password",
              data: { oldPassword: message.oldPassword || "", newPassword: message.password || "" }
            });
          } catch {}
          sendResponse({ ok: true });
          break;
        }

        case "NATIVE_DISABLE_INCOGNITO": {
          try {
            const resp = await chrome.runtime.sendNativeMessage(NATIVE_HOST, { action: "disable_incognito" });
            sendResponse({ ok: true, response: resp });
          } catch (e) {
            sendResponse({ ok: false, error: e.message });
          }
          break;
        }

        case "SCAN_IMAGE": {
          const result = await scanImageForBlur(message.src || "", message.dataUrl || "");
          sendResponse(result);
          break;
        }

        case "NATIVE_CHECK_STATUS": {
          try {
            const resp = await chrome.runtime.sendNativeMessage(NATIVE_HOST, { action: "check_status" });
            sendResponse({ ok: true, response: resp });
          } catch (e) {
            sendResponse({ ok: false, error: e.message });
          }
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
    if (!reloaded) await getMergedSettings();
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
    await chrome.runtime.sendNativeMessage(NATIVE_HOST, {
      action: "extension_uninstalled",
      extensionId: id
    });
  } catch {}
});

chrome.runtime.onStartup.addListener(async () => {
  await getMergedSettings();
  await injectContentIntoOpenTabs();
});

// One-time bootstrap on service worker wake so already-open tabs upgrade immediately
(async () => {
  const reloaded = await maybeReloadOnDiskUpdate();
  if (reloaded) return;
  await getMergedSettings();
  await injectContentIntoOpenTabs();
})();

// Persistent native port + sequential queue + bounded cache for 0ms re-scroll image blurring
const scanCache = new Map();
const MAX_SCAN_CACHE = 400;
let scanPort = null;
let scanQueue = Promise.resolve();
let pendingScanResolve = null;

function ensureScanPort() {
  if (scanPort) return scanPort;
  try {
    scanPort = chrome.runtime.connectNative(NATIVE_HOST);
    scanPort.onMessage.addListener((msg) => {
      if (pendingScanResolve) {
        const fn = pendingScanResolve;
        pendingScanResolve = null;
        fn(msg);
      }
    });
    scanPort.onDisconnect.addListener(() => {
      scanPort = null;
      if (pendingScanResolve) {
        const fn = pendingScanResolve;
        pendingScanResolve = null;
        fn({ status: "error", blur: false, boxes: [] });
      }
    });
    return scanPort;
  } catch {
    scanPort = null;
    return null;
  }
}

function sendScanOverPort(imageBase64) {
  return new Promise((resolve) => {
    const port = ensureScanPort();
    if (!port) {
      resolve({ status: "error", blur: false, boxes: [] });
      return;
    }
    const timer = setTimeout(() => {
      if (pendingScanResolve === done) {
        pendingScanResolve = null;
        // Reset port on timeout so a late native reply cannot desync the next queued request
        const stalePort = scanPort;
        scanPort = null;
        try { stalePort?.disconnect(); } catch {}
        resolve({ status: "timeout", blur: false, boxes: [] });
      }
    }, 20000);
    const done = (msg) => {
      clearTimeout(timer);
      resolve(msg || { status: "error", blur: false, boxes: [] });
    };
    pendingScanResolve = done;
    try {
      port.postMessage({ action: "scan_image", data: { imageBase64 } });
    } catch {
      clearTimeout(timer);
      pendingScanResolve = null;
      scanPort = null;
      resolve({ status: "error", blur: false, boxes: [] });
    }
  });
}

function bytesToBase64(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

// Re-encode WebP/AVIF/oversized images to <=448px JPEG so desktop GDI+ always decodes them quickly
async function blobToJpegBase64(blob) {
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
      const jpegBlob = await canvas.convertToBlob({ type: "image/jpeg", quality: 0.75 });
      const buf = await jpegBlob.arrayBuffer();
      return bytesToBase64(new Uint8Array(buf));
    } finally {
      bmp.close();
    }
  }
  const buf = await blob.arrayBuffer();
  return bytesToBase64(new Uint8Array(buf));
}

async function resolveImageBase64(src, dataUrl) {
  // Fast path: content.js already exported a <=448px JPEG via <canvas>
  if (dataUrl && dataUrl.startsWith("data:image/jpeg;base64,")) {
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
      if (blob.size < 64 || blob.size > 5000000) return null;
      return await blobToJpegBase64(blob);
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
      if (blob.size < 64 || blob.size > 5000000) return null;
      return await blobToJpegBase64(blob);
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

async function scanImageForBlur(src, dataUrl) {
  if (Date.now() - lastStatusSyncMs > 15000) {
    await getMergedSettings();
  }
  if (!cachedBlurConfig.protectionEnabled || cachedBlurConfig.genderFilter === "None") {
    return { status: "ok", blur: false, boxes: [] };
  }

  const key = cacheKeyForImage(src, dataUrl);
  if (key && scanCache.has(key)) return scanCache.get(key);

  const imageBase64 = await resolveImageBase64(src, dataUrl);
  if (!imageBase64 || imageBase64.length > 2100000) {
    return { status: "ok", blur: false, boxes: [] };
  }

  const runOnce = () =>
    new Promise((resolve) => {
      scanQueue = scanQueue
        .then(() => sendScanOverPort(imageBase64))
        .then(resolve)
        .catch(() => resolve({ status: "error", blur: false, boxes: [] }));
    });

  let res = await runOnce();
  if (res?.status === "error") {
    res = await runOnce();
  }

  if (key && res?.status === "ok") {
    if (scanCache.size >= MAX_SCAN_CACHE) {
      const oldest = scanCache.keys().next().value;
      scanCache.delete(oldest);
    }
    scanCache.set(key, res);
  }
  return res;
}
