// Détection d'objets hors du fil principal : l'interface reste fluide pendant l'analyse.
let det = null;
async function init(base) {
  const mp = await import(base + 'vision_bundle.mjs');
  // Dans un fil « module », MediaPipe ne peut pas charger son amorce WASM par importScripts :
  // on l'évalue nous-mêmes dans la portée globale pour définir ModuleFactory.
  if (typeof self.ModuleFactory === 'undefined') {
    const code = await (await fetch(base + 'mpwasm/vision_wasm_internal.js')).text();
    (0, eval)(code);
    if (typeof ModuleFactory !== 'undefined') self.ModuleFactory = ModuleFactory;
  }
  const fs = await mp.FilesetResolver.forVisionTasks(base + 'mpwasm');
  det = await mp.ObjectDetector.createFromOptions(fs, {
    baseOptions: { modelAssetPath: base + 'effdet.tflite', delegate: 'CPU' },
    scoreThreshold: 0.3, maxResults: 15, runningMode: 'IMAGE'
  });
}
self.onmessage = async (e) => {
  const { id, base, bitmap } = e.data;
  try {
    if (!det) await init(base);
    const res = det.detect(bitmap);
    bitmap.close && bitmap.close();
    self.postMessage({ id, detections: res.detections.map(d => ({ categories: d.categories.map(c => ({ categoryName: c.categoryName, score: c.score })), boundingBox: d.boundingBox })) });
  } catch (err) { self.postMessage({ id, error: String(err && err.message || err) }); }
};
