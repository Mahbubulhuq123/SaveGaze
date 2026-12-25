// SaveGaze Offscreen AI Fallback (NSFW.js MobileNet v2, 100% local on-device)
// Used automatically whenever SaveGaze PC desktop ONNX host is unavailable/offline.

let model = null;
let modelLoadPromise = null;
let modelLoadError = null;

async function loadModel() {
  if (model) return model;
  if (modelLoadError) throw new Error(modelLoadError);
  if (modelLoadPromise) return modelLoadPromise;

  modelLoadPromise = (async () => {
    try {
      if (typeof tf !== "undefined" && typeof tf.ready === "function") {
        await tf.ready();
      }
      model = await nsfwjs.load();
      return model;
    } catch (err) {
      modelLoadError = err?.message || "Failed to load NSFW.js model";
      modelLoadPromise = null;
      throw err;
    }
  })();

  return modelLoadPromise;
}

function loadImageDataUrl(dataUrl) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    const timer = setTimeout(() => reject(new Error("Image load timeout")), 8000);
    img.onload = () => {
      clearTimeout(timer);
      resolve(img);
    };
    img.onerror = () => {
      clearTimeout(timer);
      reject(new Error("Image decode failed"));
    };
    img.src = dataUrl;
  });
}

async function classifyDataUrl(imageDataUrl) {
  const nsfwModel = await loadModel();
  const img = await loadImageDataUrl(imageDataUrl);
  const predictions = await nsfwModel.classify(img);
  const result = {};
  for (const pred of predictions) {
    result[String(pred.className || "").toLowerCase()] = pred.probability;
  }
  return result;
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (message?.type !== "OFFSCREEN_CLASSIFY" && message?.type !== "OFFSCREEN_TEST") {
    return;
  }

  (async () => {
    try {
      if (message.type === "OFFSCREEN_TEST") {
        await loadModel();
        sendResponse({ offscreen: true, ok: true });
      } else {
        const predictions = await classifyDataUrl(message.imageDataUrl);
        sendResponse({ offscreen: true, predictions });
      }
    } catch (err) {
      sendResponse({ offscreen: true, error: err?.message || String(err) });
    }
  })();

  return true;
});
