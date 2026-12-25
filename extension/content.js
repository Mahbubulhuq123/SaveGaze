// SaveGaze Content Script
// - Live typing single-word blocked keyword guard inside search bars (YouTube, Google, Facebook, Instagram, etc.)
// - URL, domain & page content keyword guard
// - Closed-caption / subtitle intimate guard forwarded to SaveGaze PC native host
// - Unclosable lockout overlay

(function () {
  "use strict";

  const BRAND = window.__saveGazeBrand || { appName: "SaveGaze", version: "1.7.0" };
  if (window.__saveGazeInjectedVersion === BRAND.version) return;
  if (typeof window.__saveGazeCleanup === "function") {
    try { window.__saveGazeCleanup(); } catch {}
  }
  window.__saveGazeInjectedVersion = BRAND.version;

  const cleanupFns = [];
  window.__saveGazeCleanup = () => {
    for (const fn of cleanupFns) {
      try { fn(); } catch {}
    }
    cleanupFns.length = 0;
    document.querySelectorAll("[data-sg-overlay='1']").forEach((el) => el.remove());
    document.querySelectorAll("[data-sg-pos-patched='1']").forEach((el) => {
      el.style.removeProperty("position");
      delete el.dataset.sgPosPatched;
    });
    const layer = document.getElementById("sg-blur-layer");
    if (layer) layer.remove();
    document.querySelectorAll("[data-sg-observed]").forEach((el) => delete el.dataset.sgObserved);
    document.querySelectorAll("[data-sg-src]").forEach((el) => delete el.dataset.sgSrc);
  };

  const CAPTION_REGEX = /[\[(]\s*(?:woman|girl|female|man|couple|both)?\s*(?:moaning|moans|groaning|groans|panting|heavy breathing|kissing|making out|sexual\s+\w+|orgasm)\s*[\])]/i;

  let settings = null;
  let pageBlocked = false;
  let lastCaptionNotifyMs = 0;

  async function readLocalSettings() {
    try {
      const data = await chrome.storage.sync.get("settings");
      if (data?.settings) return data.settings;
    } catch {}
    return null;
  }

  async function loadSettings(preferCached = true) {
    if (preferCached) {
      const cached = await readLocalSettings();
      if (cached) {
        settings = cached;
        // Refresh from desktop in background without blocking frame-1 blurring
        chrome.runtime.sendMessage({ type: "GET_SETTINGS" }, (resp) => {
          if (!chrome.runtime.lastError && resp?.settings) {
            settings = resp.settings;
          }
        });
        return settings;
      }
    }
    return new Promise((resolve) => {
      chrome.runtime.sendMessage({ type: "GET_SETTINGS" }, (response) => {
        if (!chrome.runtime.lastError && response?.settings) {
          settings = response.settings;
        } else if (!settings) {
          settings = {
            extensionImageBlur: true,
            protectionEnabled: false,
            genderFilter: "None",
            standardBlocking: true,
            crossBlockLimit: true,
            customKeywords: [],
            customWebsites: []
          };
        }
        resolve(settings);
      });
    });
  }

  async function checkLockout() {
    const domain = window.location.hostname;
    return new Promise((resolve) => {
      chrome.runtime.sendMessage({ type: "CHECK_LOCKOUT", domain }, (response) => {
        resolve(response || { locked: false });
      });
    });
  }

  function escapeRegex(str) {
    return str.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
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

    let decoded = text;
    try {
      decoded = decodeURIComponent(text.replace(/\+/g, " "));
    } catch {}

    const parts = trimmedKw.split(/[\s+_\-]+/).filter(Boolean);
    if (parts.length === 0) return false;

    const patternStr = "(?<![a-zA-Z0-9])" + parts.map(escapeRegex).join("[\\s+_\\-]+") + "(?![a-zA-Z0-9])";
    return new RegExp(patternStr, "i").test(decoded);
  }

  function findBlockedMatchInText(text, includeThresholdForDefault) {
    if (!settings?.standardBlocking || !text) return null;

    const domains = [...(window.__saveGazeDomains || []), ...(settings.customWebsites || [])];
    const lower = text.toLowerCase();
    for (const d of domains) {
      const clean = normalizeHost(d);
      if (clean && clean.length >= 5 && matchesWholeWord(lower, clean)) {
        return `Blocked domain: ${clean}`;
      }
    }

    for (const kw of settings.customKeywords || []) {
      if (matchesWholeWord(lower, kw)) {
        return `Custom blocked keyword: ${kw}`;
      }
    }

    const defaultKws = window.__saveGazeKeywords || [];
    if (!includeThresholdForDefault) {
      for (const kw of defaultKws) {
        if (matchesWholeWord(lower, kw)) {
          return `Blocked keyword: ${kw}`;
        }
      }
    } else {
      let hits = 0;
      for (const kw of defaultKws) {
        if (matchesWholeWord(lower, kw)) {
          hits++;
          if (hits >= 3) return `Multiple adult keywords detected (${hits} matches)`;
        }
      }
    }
    return null;
  }

  function checkDomain() {
    if (!settings?.standardBlocking) return;
    const domains = [...(window.__saveGazeDomains || []), ...(settings.customWebsites || [])];
    const host = normalizeHost(window.location.hostname);
    if (!host) return;
    for (const d of domains) {
      const clean = normalizeHost(d);
      if (clean && (host === clean || host.endsWith("." + clean))) {
        blockPage(`Blocked domain: ${clean}`);
        return;
      }
    }
  }

  function scanPageText() {
    if (!settings?.standardBlocking || pageBlocked) return;
    const urlReason = findBlockedMatchInText(window.location.href, false);
    if (urlReason) {
      blockPage(urlReason);
      return;
    }

    const titleReason = findBlockedMatchInText(document.title || "", false);
    if (titleReason) {
      blockPage(titleReason);
      return;
    }

    const bodyText = (document.body?.innerText || "").substring(0, 50000);
    const bodyReason = findBlockedMatchInText(bodyText, true);
    if (bodyReason) {
      blockPage(bodyReason);
    }
  }

  function blockPage(reason) {
    if (pageBlocked) return;
    pageBlocked = true;
    chrome.runtime.sendMessage({
      type: "CONTENT_BLOCKED",
      reason,
      url: window.location.href
    });
  }

  function isSearchOrEditableElement(el) {
    if (!el || !(el instanceof HTMLElement)) return false;
    if (el.tagName === "INPUT") {
      const t = (el.getAttribute("type") || "text").toLowerCase();
      return t === "text" || t === "search" || t === "url";
    }
    if (el.tagName === "TEXTAREA") return true;
    if (el.isContentEditable) return true;
    const role = (el.getAttribute("role") || "").toLowerCase();
    return role === "searchbox" || role === "combobox" || role === "textbox";
  }

  function readElementInputText(el) {
    if (!el) return "";
    if (typeof el.value === "string") return el.value;
    return el.innerText || el.textContent || "";
  }

  function setupLiveSearchInputGuard() {
    let debounceId = null;
    const inspectTarget = (target) => {
      if (!settings?.standardBlocking || pageBlocked) return;
      if (!isSearchOrEditableElement(target)) return;
      const val = readElementInputText(target);
      if (!val || val.length > 300) return;

      const hit = findBlockedMatchInText(val, false);
      if (hit) {
        if ("value" in target) target.value = "";
        else target.textContent = "";
        blockPage(`Blocked search input (${hit})`);
      }
    };

    document.addEventListener(
      "input",
      (e) => {
        const target = e.target;
        clearTimeout(debounceId);
        debounceId = setTimeout(() => inspectTarget(target), 80);
      },
      true
    );

    document.addEventListener(
      "keydown",
      (e) => {
        if (e.key === "Enter") inspectTarget(e.target);
      },
      true
    );
  }

  function setupCaptionObserver() {
    const checkCaptions = () => {
      const now = Date.now();
      if (now - lastCaptionNotifyMs < 2500) return;

      const nodes = document.querySelectorAll(
        ".ytp-caption-segment, .captions-text, .player-timedtext-text-container, [class*='subtitle'], [class*='caption']"
      );
      for (const node of nodes) {
        const txt = node.textContent || "";
        const m = txt.match(CAPTION_REGEX);
        if (m) {
          lastCaptionNotifyMs = now;
          chrome.runtime.sendMessage({ type: "INTIMATE_CAPTION_HIT", caption: m[0] });
          break;
        }
      }
    };

    const observer = new MutationObserver(() => checkCaptions());
    if (document.body || document.documentElement) {
      observer.observe(document.body || document.documentElement, {
        childList: true,
        subtree: true,
        characterData: true
      });
    }
  }

  function showLockoutOverlay(until) {
    if (document.getElementById("sg-lockout-overlay")) return;
    const overlay = document.createElement("div");
    overlay.id = "sg-lockout-overlay";
    overlay.className = "cg-lockout-overlay";

    overlay.innerHTML = `
      <div class="cg-lockout-content">
        <div class="cg-lockout-icon">&#128737;</div>
        <h1>${BRAND.appName} Lockout</h1>
        <p>You are temporarily locked out due to repeated blocked content attempts.</p>
        <div class="cg-lockout-timer">5:00</div>
        <p class="cg-lockout-sub">Please wait for the cooldown period to finish.</p>
      </div>
    `;
    document.documentElement.appendChild(overlay);

    const updateTimer = () => {
      const remaining = until - Date.now();
      if (remaining <= 0) {
        overlay.remove();
        return;
      }
      const mins = Math.floor(remaining / 60000);
      const secs = Math.floor((remaining % 60000) / 1000);
      const timerEl = overlay.querySelector(".cg-lockout-timer");
      if (timerEl) timerEl.textContent = `${mins}:${secs.toString().padStart(2, "0")}`;
      requestAnimationFrame(updateTimer);
    };
    updateTimer();
  }

  function isDomBlurEnabled(s) {
    if (!s || s.extensionImageBlur === false) return false;
    if (s.protectionEnabled && s.genderFilter && s.genderFilter !== "None") return true;
    // Standalone mode (no desktop config synced yet): allow in-browser NSFW.js when extensionImageBlur is ON
    return s.protectionEnabled === undefined && s.extensionImageBlur === true;
  }

  const blurredMap = new Map();

  function parseObjectPosToken(tok, freeSpace) {
    if (!tok) return freeSpace * 0.5;
    const t = tok.toLowerCase();
    if (t === "left" || t === "top") return 0;
    if (t === "right" || t === "bottom") return freeSpace;
    if (t === "center") return freeSpace * 0.5;
    if (t.endsWith("%")) return freeSpace * (parseFloat(t) / 100);
    if (t.endsWith("px")) return parseFloat(t);
    return freeSpace * 0.5;
  }

  function computeRenderedImageBounds(el) {
    const rect = el.getBoundingClientRect();
    const cs = getComputedStyle(el);
    const bl = parseFloat(cs.borderLeftWidth) || 0;
    const br = parseFloat(cs.borderRightWidth) || 0;
    const bt = parseFloat(cs.borderTopWidth) || 0;
    const bb = parseFloat(cs.borderBottomWidth) || 0;
    const pl = parseFloat(cs.paddingLeft) || 0;
    const pr = parseFloat(cs.paddingRight) || 0;
    const pt = parseFloat(cs.paddingTop) || 0;
    const pb = parseFloat(cs.paddingBottom) || 0;

    const contentLeft = rect.left + bl + pl;
    const contentTop = rect.top + bt + pt;
    const cw = Math.max(0, rect.width - bl - br - pl - pr);
    const ch = Math.max(0, rect.height - bt - bb - pt - pb);
    if (cw < 4 || ch < 4) return null;

    let renX = 0;
    let renY = 0;
    let renW = cw;
    let renH = ch;

    if (el instanceof HTMLImageElement && el.naturalWidth > 0 && el.naturalHeight > 0) {
      const nw = el.naturalWidth;
      const nh = el.naturalHeight;
      const fit = (cs.objectFit || "fill").toLowerCase();
      if (fit === "contain" || fit === "scale-down") {
        const scale = fit === "scale-down" ? Math.min(1, cw / nw, ch / nh) : Math.min(cw / nw, ch / nh);
        renW = nw * scale;
        renH = nh * scale;
      } else if (fit === "cover") {
        const scale = Math.max(cw / nw, ch / nh);
        renW = nw * scale;
        renH = nh * scale;
      } else if (fit === "none") {
        renW = nw;
        renH = nh;
      }
      if (fit !== "fill") {
        const parts = (cs.objectPosition || "50% 50%").trim().split(/\s+/);
        renX = parseObjectPosToken(parts[0], cw - renW);
        renY = parseObjectPosToken(parts[1] || parts[0], ch - renH);
      }
    }

    return { contentLeft, contentTop, cw, ch, renX, renY, renW, renH };
  }

  function mapNormBoxToContentRect(bounds, box) {
    if (!bounds || !box) return null;
    const x1 = Math.max(0, Math.min(bounds.cw, bounds.renX + box.x1 * bounds.renW));
    const y1 = Math.max(0, Math.min(bounds.ch, bounds.renY + box.y1 * bounds.renH));
    const x2 = Math.max(0, Math.min(bounds.cw, bounds.renX + box.x2 * bounds.renW));
    const y2 = Math.max(0, Math.min(bounds.ch, bounds.renY + box.y2 * bounds.renH));
    if (x2 - x1 < 4 || y2 - y1 < 4) return null;
    return { x1, y1, x2, y2 };
  }

  function projectBoxesForElement(el, res) {
    const bounds = computeRenderedImageBounds(el);
    if (!bounds || !Array.isArray(res?.boxes) || res.boxes.length === 0) return [];

    const blurFaces = !!settings?.blurFaces;
    const protectedFaces = !blurFaces && Array.isArray(res.protectedFaces)
      ? res.protectedFaces.map((f) => mapNormBoxToContentRect(bounds, f)).filter(Boolean)
      : [];

    const rects = [];
    for (const box of res.boxes) {
      const r = mapNormBoxToContentRect(bounds, box);
      if (!r) continue;
      let py1 = r.y1;
      for (const f of protectedFaces) {
        if (f.x2 > r.x1 && f.x1 < r.x2 && f.y2 > py1 && f.y2 < r.y2 - 8) {
          py1 = Math.max(py1, f.y2);
        }
      }
      if (r.y2 - py1 < 4) continue;
      rects.push({
        left: bounds.contentLeft + r.x1,
        top: bounds.contentTop + py1,
        width: r.x2 - r.x1,
        height: r.y2 - py1
      });
    }
    return rects;
  }

  function applyOverlayBoxStyle(div, res) {
    const style = res?.style || settings?.blurStyle || "SolidBlack";
    const opacityPct = Math.max(0, Math.min(100, typeof res?.opacity === "number" ? res.opacity : (settings?.blurOpacity ?? 100)));
    const radius = Math.max(0, Math.min(40, typeof res?.radius === "number" ? res.radius : (settings?.blurRadius ?? 24)));
    const alpha = opacityPct / 100;
    div.style.setProperty("border-radius", `${Math.min(12, Math.round(radius * 0.35))}px`, "important");

    if (style === "DarkFrosted") {
      div.style.setProperty("background", `rgba(18, 20, 24, ${Math.max(0.55, alpha * 0.85).toFixed(2)})`, "important");
      div.style.setProperty("backdrop-filter", `blur(${Math.max(6, radius)}px)`, "important");
      div.style.setProperty("-webkit-backdrop-filter", `blur(${Math.max(6, radius)}px)`, "important");
      div.style.setProperty("border", "1px solid rgba(255, 255, 255, 0.12)", "important");
    } else if (style === "LightCensor") {
      div.style.setProperty("background", `rgba(240, 240, 245, ${Math.max(0.70, alpha * 0.92).toFixed(2)})`, "important");
      div.style.setProperty("backdrop-filter", `blur(${Math.max(6, radius)}px)`, "important");
      div.style.setProperty("-webkit-backdrop-filter", `blur(${Math.max(6, radius)}px)`, "important");
      div.style.setProperty("border", "1px solid rgba(160, 160, 170, 0.25)", "important");
    } else {
      div.style.setProperty("background", `rgba(0, 0, 0, ${alpha.toFixed(2)})`, "important");
      div.style.removeProperty("backdrop-filter");
      div.style.removeProperty("-webkit-backdrop-filter");
      div.style.setProperty("border", "0", "important");
    }
  }

  function isSafeOverlayParent(el) {
    const parent = el.parentElement;
    if (!parent) return null;
    const tag = parent.tagName;
    if (/^(BODY|HTML|MAIN|SECTION|ARTICLE|UL|OL|TABLE|TBODY|THEAD|TR|TD|TH)$/.test(tag)) return null;
    const cs = getComputedStyle(parent);
    if (cs.display === "inline" || cs.display === "contents") return null;
    const realChildren = Array.from(parent.children).filter((c) => c.dataset?.sgOverlay !== "1").length;
    if (realChildren > 4) return null;
    return parent;
  }

  function getFixedBlurLayer() {
    let layer = document.getElementById("sg-blur-layer");
    if (!layer) {
      layer = document.createElement("div");
      layer.id = "sg-blur-layer";
      layer.dataset.sgOverlay = "1";
      (document.body || document.documentElement).appendChild(layer);
    }
    return layer;
  }

  function positionOverlayNodes(el, entry) {
    if (!el.isConnected) {
      clearElBlurFilter(el);
      return;
    }
    const rects = projectBoxesForElement(el, entry.res);
    const parent = entry.hostMode === "parent" ? entry.hostParent : null;
    if (parent && !parent.isConnected) {
      clearElBlurFilter(el);
      return;
    }

    let originX = 0;
    let originY = 0;
    let posType = "fixed";
    if (parent) {
      const pr = parent.getBoundingClientRect();
      const pcs = getComputedStyle(parent);
      originX = pr.left + (parseFloat(pcs.borderLeftWidth) || 0);
      originY = pr.top + (parseFloat(pcs.borderTopWidth) || 0);
      posType = "absolute";
    }

    const host = parent || getFixedBlurLayer();
    while (entry.nodes.length > rects.length) {
      entry.nodes.pop().remove();
    }
    while (entry.nodes.length < rects.length) {
      const div = document.createElement("div");
      div.className = "sg-box-overlay";
      div.dataset.sgOverlay = "1";
      host.appendChild(div);
      entry.nodes.push(div);
    }

    for (let i = 0; i < rects.length; i++) {
      const r = rects[i];
      const div = entry.nodes[i];
      div.style.setProperty("position", posType, "important");
      div.style.setProperty("left", `${(r.left - originX).toFixed(1)}px`, "important");
      div.style.setProperty("top", `${(r.top - originY).toFixed(1)}px`, "important");
      div.style.setProperty("width", `${r.width.toFixed(1)}px`, "important");
      div.style.setProperty("height", `${r.height.toFixed(1)}px`, "important");
      applyOverlayBoxStyle(div, entry.res);
    }
  }

  function renderDomBlurBoxes(el, res) {
    // Clear any prior overlay/filter before rendering new boxes
    clearElBlurFilter(el);
    if (!Array.isArray(res?.boxes) || res.boxes.length === 0) {
      applyElBlurFilter(el, res);
      return;
    }

    const parent = isSafeOverlayParent(el);
    if (parent && getComputedStyle(parent).position === "static") {
      parent.style.position = "relative";
      parent.dataset.sgPosPatched = "1";
    }

    const entry = {
      res,
      hostMode: parent ? "parent" : "fixed",
      hostParent: parent,
      nodes: [],
      resizeObs: null
    };
    blurredMap.set(el, entry);
    positionOverlayNodes(el, entry);

    if (typeof ResizeObserver === "function") {
      const ro = new ResizeObserver(() => {
        const cur = blurredMap.get(el);
        if (cur) positionOverlayNodes(el, cur);
      });
      ro.observe(el);
      entry.resizeObs = ro;
    }
  }

  function applyElBlurFilter(el, res) {
    const style = res?.style || settings?.blurStyle || "SolidBlack";
    const opacity = typeof res?.opacity === "number" ? res.opacity : (settings?.blurOpacity ?? 100);
    const radius = Math.max(12, typeof res?.radius === "number" ? res.radius : (settings?.blurRadius ?? 24));
    el.classList.remove("sg-dom-blur-black", "sg-dom-blur-frost");
    let filterVal;
    if (style === "SolidBlack" && opacity >= 90) {
      filterVal = "brightness(0)";
      el.classList.add("sg-dom-blur-black");
      el.style.setProperty("background-color", "#000", "important");
    } else if (style === "SolidBlack") {
      filterVal = `blur(${radius}px) brightness(${Math.max(0.08, 1 - opacity / 100).toFixed(2)})`;
      el.classList.add("sg-dom-blur-frost");
      el.style.removeProperty("background-color");
    } else if (style === "LightCensor") {
      filterVal = `blur(${radius}px) brightness(1.35)`;
      el.style.removeProperty("background-color");
    } else {
      filterVal = `blur(${radius}px) brightness(0.45)`;
      el.classList.add("sg-dom-blur-frost");
      el.style.removeProperty("background-color");
    }
    el.style.setProperty("filter", filterVal, "important");
    el.style.setProperty("-webkit-filter", filterVal, "important");
    el.dataset.sgBlurred = "1";
  }

  function clearElBlurFilter(el) {
    const entry = blurredMap.get(el);
    if (entry) {
      if (entry.resizeObs) entry.resizeObs.disconnect();
      for (const n of entry.nodes) n.remove();
      if (entry.hostParent && entry.hostParent.dataset?.sgPosPatched === "1") {
        const hasOther = entry.hostParent.querySelector("[data-sg-overlay='1']");
        if (!hasOther) {
          entry.hostParent.style.removeProperty("position");
          delete entry.hostParent.dataset.sgPosPatched;
        }
      }
      blurredMap.delete(el);
    }
    if (el.dataset.sgBlurred === "1") {
      el.classList.remove("sg-dom-blur-black", "sg-dom-blur-frost");
      el.style.removeProperty("filter");
      el.style.removeProperty("-webkit-filter");
      el.style.removeProperty("background-color");
      delete el.dataset.sgBlurred;
    }
  }

  function clearAllDomBlurs() {
    for (const el of Array.from(blurredMap.keys())) clearElBlurFilter(el);
    document.querySelectorAll("[data-sg-blurred='1']").forEach(clearElBlurFilter);
    const layer = document.getElementById("sg-blur-layer");
    if (layer && layer.children.length === 0) layer.remove();
  }

  function reapplyBlurStyleToAll() {
    for (const [el, entry] of blurredMap.entries()) {
      entry.res = {
        ...entry.res,
        style: settings?.blurStyle || "SolidBlack",
        opacity: settings?.blurOpacity ?? 100,
        radius: settings?.blurRadius ?? 24
      };
      positionOverlayNodes(el, entry);
    }
    document.querySelectorAll("[data-sg-blurred='1']").forEach((el) => applyElBlurFilter(el, null));
  }

  function tryExtractCanvasDataUrl(img) {
    try {
      if (!img.complete || img.naturalWidth < 1 || img.naturalHeight < 1) return "";
      const maxDim = 448;
      const scale = Math.min(1, maxDim / Math.max(img.naturalWidth, img.naturalHeight));
      const w = Math.max(1, Math.round(img.naturalWidth * scale));
      const h = Math.max(1, Math.round(img.naturalHeight * scale));
      const canvas = document.createElement("canvas");
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext("2d");
      if (!ctx) return "";
      ctx.drawImage(img, 0, 0, w, h);
      return canvas.toDataURL("image/jpeg", 0.90);
    } catch {
      return "";
    }
  }

  function extractInlineBgUrl(el) {
    const raw = el.style?.backgroundImage || "";
    if (!raw || raw === "none") return "";
    const m = raw.match(/url\(\s*['"]?((?:https?:\/\/|data:image\/)[^'")]+)['"]?\s*\)/i);
    if (!m) return "";
    const url = m[1];
    return url.startsWith("data:image/svg") || /\.svg(?:[?#]|$)/i.test(url) ? "" : url;
  }

  function setupDomImageBlur() {
    let blurActive = isDomBlurEnabled(settings);
    let flushTimer = null;
    let inFlight = 0;
    const MAX_IN_FLIGHT = 2;
    const pendingEls = new Set();
    let rafReposition = 0;

    const shouldSkipForSize = (el) => {
      const rect = el.getBoundingClientRect();
      if (rect.width > 0 && rect.height > 0) {
        return rect.width < 56 || rect.height < 56;
      }
      if (el instanceof HTMLImageElement) {
        return el.naturalWidth < 80 || el.naturalHeight < 80;
      }
      return true;
    };

    const pickNextPending = () => {
      const vh = window.innerHeight || 900;
      let bestEl = null;
      let bestInView = false;
      let bestArea = -1;
      for (const el of pendingEls) {
        if (!el.isConnected) {
          pendingEls.delete(el);
          continue;
        }
        const r = el.getBoundingClientRect();
        const inView = r.bottom > 0 && r.top < vh;
        const area = (r.width * r.height) || ((el.naturalWidth || 0) * (el.naturalHeight || 0));
        if (
          !bestEl ||
          (inView && !bestInView) ||
          (inView === bestInView && area > bestArea)
        ) {
          bestEl = el;
          bestInView = inView;
          bestArea = area;
        }
      }
      if (bestEl) pendingEls.delete(bestEl);
      return bestEl;
    };

    const pumpQueue = () => {
      flushTimer = null;
      if (!blurActive) {
        pendingEls.clear();
        return;
      }
      while (inFlight < MAX_IN_FLIGHT && pendingEls.size > 0) {
        const el = pickNextPending();
        if (!el) break;
        scanElementNow(el);
      }
    };

    const schedulePump = (delayMs = 20) => {
      if (!blurActive || flushTimer || inFlight >= MAX_IN_FLIGHT) return;
      flushTimer = setTimeout(pumpQueue, delayMs);
    };

    const finishSlot = () => {
      inFlight = Math.max(0, inFlight - 1);
      if (pendingEls.size > 0) schedulePump(0);
    };

    const scanElementNow = (el) => {
      if (!blurActive) return;
      if (el instanceof HTMLImageElement) {
        const src = el.currentSrc || el.src || "";
        if (!src || src.startsWith("data:image/svg") || /\.svg(?:[?#]|$)/i.test(src)) return;
        if (shouldSkipForSize(el)) return;
        if (el.dataset.sgSrc === src) return;
        el.dataset.sgSrc = src;

        inFlight++;
        const dataUrl = src.startsWith("data:image/") ? src : tryExtractCanvasDataUrl(el);
        chrome.runtime.sendMessage({ type: "SCAN_IMAGE", src, dataUrl }, (res) => {
          try {
            if (chrome.runtime.lastError || !res || res.status !== "ok") {
              if (el.dataset.sgSrc === src) delete el.dataset.sgSrc;
              return;
            }
            const curSrc = el.currentSrc || el.src || "";
            if (curSrc !== src) {
              // Google Images frequently swaps data: placeholder -> encrypted-tbn0 mid-scan; re-queue immediately
              if (el.dataset.sgSrc === src) delete el.dataset.sgSrc;
              if (curSrc) queueElement(el);
              return;
            }
            if (!blurActive) {
              clearElBlurFilter(el);
              return;
            }
            if (res.blur) renderDomBlurBoxes(el, res);
            else clearElBlurFilter(el);
          } finally {
            finishSlot();
          }
        });
      } else if (el instanceof HTMLElement) {
        const rect = el.getBoundingClientRect();
        if (rect.width < 80 || rect.height < 80) return;
        const src = extractInlineBgUrl(el);
        if (!src || el.dataset.sgSrc === src) return;
        el.dataset.sgSrc = src;

        inFlight++;
        const dataUrl = src.startsWith("data:image/") ? src : "";
        chrome.runtime.sendMessage({ type: "SCAN_IMAGE", src, dataUrl }, (res) => {
          try {
            if (chrome.runtime.lastError || !res || res.status !== "ok") {
              if (el.dataset.sgSrc === src) delete el.dataset.sgSrc;
              return;
            }
            const curSrc = extractInlineBgUrl(el);
            if (curSrc !== src) {
              if (el.dataset.sgSrc === src) delete el.dataset.sgSrc;
              if (curSrc) queueElement(el);
              return;
            }
            if (!blurActive) {
              clearElBlurFilter(el);
              return;
            }
            if (res.blur) renderDomBlurBoxes(el, res);
            else clearElBlurFilter(el);
          } finally {
            finishSlot();
          }
        });
      }
    };

    const queueElement = (el) => {
      if (!blurActive) return;
      pendingEls.add(el);
      schedulePump(20);
    };

    const io = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (entry.isIntersecting) queueElement(entry.target);
        }
      },
      { rootMargin: "200px" }
    );

    const watchImg = (img) => {
      if (!(img instanceof HTMLImageElement)) return;
      if (img.dataset.sgObserved === "1") {
        const src = img.currentSrc || img.src || "";
        if (src && src !== img.dataset.sgSrc) queueElement(img);
        return;
      }
      img.dataset.sgObserved = "1";
      io.observe(img);
      img.addEventListener("load", () => {
        const src = img.currentSrc || img.src || "";
        if (src && src !== img.dataset.sgSrc) queueElement(img);
      });
    };

    const watchBgEl = (el) => {
      if (!(el instanceof HTMLElement) || el instanceof HTMLImageElement) return;
      if (el.dataset?.sgOverlay === "1") return;
      if (!extractInlineBgUrl(el)) return;
      if (el.dataset.sgObserved === "1") {
        const src = extractInlineBgUrl(el);
        if (src && src !== el.dataset.sgSrc) queueElement(el);
        return;
      }
      el.dataset.sgObserved = "1";
      io.observe(el);
    };

    const scanAllDom = () => {
      document.querySelectorAll("img").forEach(watchImg);
      document.querySelectorAll("[style*='background-image']").forEach(watchBgEl);
    };

    const resetAndRescanAll = () => {
      document.querySelectorAll("[data-sg-src]").forEach((el) => delete el.dataset.sgSrc);
      clearAllDomBlurs();
      scanAllDom();
      document.querySelectorAll("img, [style*='background-image']").forEach((el) => {
        const r = el.getBoundingClientRect();
        if (r.bottom >= -200 && r.top <= (window.innerHeight || 900) + 200) {
          queueElement(el);
        }
      });
    };

    const scheduleFixedReposition = () => {
      if (rafReposition) return;
      rafReposition = requestAnimationFrame(() => {
        rafReposition = 0;
        for (const [el, entry] of blurredMap.entries()) {
          if (entry.hostMode === "fixed") positionOverlayNodes(el, entry);
        }
      });
    };
    window.addEventListener("scroll", scheduleFixedReposition, { capture: true, passive: true });
    window.addEventListener("resize", scheduleFixedReposition, { passive: true });

    const mo = new MutationObserver((mutations) => {
      for (const m of mutations) {
        if (m.type === "attributes") {
          if (m.target?.dataset?.sgOverlay === "1" || m.target?.id === "sg-blur-layer") continue;
          if (m.attributeName === "style" && m.target?.dataset?.sgPosPatched === "1") continue;
          if (m.target instanceof HTMLImageElement) watchImg(m.target);
          else if (m.target instanceof HTMLElement && m.attributeName === "style") watchBgEl(m.target);
          continue;
        }
        for (const node of m.addedNodes) {
          if (node?.dataset?.sgOverlay === "1" || node?.id === "sg-blur-layer") continue;
          if (node instanceof HTMLImageElement) watchImg(node);
          else if (node instanceof Element) {
            if (node instanceof HTMLElement && node.style?.backgroundImage) watchBgEl(node);
            node.querySelectorAll("img").forEach(watchImg);
            node.querySelectorAll("[style*='background-image']").forEach(watchBgEl);
          }
        }
      }
    });

    if (document.body || document.documentElement) {
      mo.observe(document.body || document.documentElement, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ["src", "srcset", "style"]
      });
    }

    const applySettingsUpdate = (next) => {
      if (!next) return;
      const prevGender = settings?.genderFilter;
      const prevFaces = settings?.blurFaces;
      const prevExtBlur = settings?.extensionImageBlur;
      settings = { ...(settings || {}), ...next };
      const nextActive = isDomBlurEnabled(settings);
      if (!nextActive) {
        blurActive = false;
        pendingEls.clear();
        clearAllDomBlurs();
        return;
      }
      const needRescan = !blurActive || prevGender !== settings.genderFilter || prevFaces !== settings.blurFaces || prevExtBlur !== settings.extensionImageBlur;
      blurActive = true;
      if (needRescan) resetAndRescanAll();
      else reapplyBlurStyleToAll();
    };

    const onStorageChange = (changes, area) => {
      if (area === "sync" && changes.settings?.newValue) {
        applySettingsUpdate(changes.settings.newValue);
      }
    };
    chrome.storage?.onChanged?.addListener(onStorageChange);

    const onVisibilityChange = () => {
      if (document.visibilityState === "visible") {
        loadSettings(false).then((s) => applySettingsUpdate(s));
      }
    };
    document.addEventListener("visibilitychange", onVisibilityChange);

    // Periodic visible-image sweep catches lazy-loaded thumbnails whose src swaps after IntersectionObserver fires
    const sweepId = setInterval(() => {
      if (!blurActive || document.visibilityState !== "visible") return;
      const vh = window.innerHeight || 900;
      document.querySelectorAll("img, [style*='background-image']").forEach((el) => {
        if (el.dataset?.sgOverlay === "1") return;
        const r = el.getBoundingClientRect();
        if (r.bottom < -200 || r.top > vh + 200) return;
        if (el instanceof HTMLImageElement) {
          watchImg(el);
          const src = el.currentSrc || el.src || "";
          if (src && src !== el.dataset.sgSrc) queueElement(el);
        } else {
          watchBgEl(el);
          const src = extractInlineBgUrl(el);
          if (src && src !== el.dataset.sgSrc) queueElement(el);
        }
      });
    }, 1500);

    cleanupFns.push(() => {
      if (flushTimer) clearTimeout(flushTimer);
      if (rafReposition) cancelAnimationFrame(rafReposition);
      clearInterval(sweepId);
      io.disconnect();
      mo.disconnect();
      window.removeEventListener("scroll", scheduleFixedReposition, true);
      window.removeEventListener("resize", scheduleFixedReposition);
      chrome.storage?.onChanged?.removeListener(onStorageChange);
      document.removeEventListener("visibilitychange", onVisibilityChange);
      clearAllDomBlurs();
    });

    if (blurActive) {
      scanAllDom();
    }
  }

  async function init() {
    await loadSettings();
    const lockoutStatus = await checkLockout();
    if (lockoutStatus.locked) {
      showLockoutOverlay(lockoutStatus.until);
      return;
    }

    checkDomain();
    if (!pageBlocked) scanPageText();
    if (!pageBlocked) {
      setupLiveSearchInputGuard();
      setupCaptionObserver();
      setupDomImageBlur();
    }
  }

  init();
})();
