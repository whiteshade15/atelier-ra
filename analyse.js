// Atelier RA — analyse de scène sur image figée, sans ARCore.
// 1. Profondeur relative par IA (Depth Anything V2 Small, ONNX quantifié, sur le téléphone).
// 2. Mise à l'échelle métrique : le sol est connu par l'étalonnage (hauteur + orientation + champ de vision).
//    La disparité prédite d ≈ a·(1/Z) + b ; un RANSAC sur les pixels sous l'horizon trouve (a, b)
//    et, du même coup, quels pixels sont du sol (les inliers). Toute l'image passe alors en mètres.
// 3. Points 3D → carte d'occupation au sol (libre / obstacle / inconnu), maillage d'occultation,
//    détection d'objets (EfficientDet, MediaPipe) positionnés en 3D, espace libre et placement automatique.
const BASE = new URL('./ml/', import.meta.url).href;
let ort = null, depthSess = null, detWorker = null, detSeq = 0;
const tick = () => new Promise(r => setTimeout(r, 0));          // rend la main à l'interface entre deux étapes
export class Cancelled extends Error {}
function detectInWorker(img, timeoutMs = 30000) {
  if (!detWorker) detWorker = new Worker(new URL('./detect-worker.js', import.meta.url), { type: 'module' });
  return new Promise(async (res, rej) => {
    const id = ++detSeq, bm = await createImageBitmap(img);
    const to = setTimeout(() => { detWorker.removeEventListener('message', on); rej(new Error('détection trop lente')); }, timeoutMs);
    const on = e => { if (e.data.id !== id) return; clearTimeout(to); detWorker.removeEventListener('message', on);
      e.data.error ? rej(new Error(e.data.error)) : res(e.data.detections); };
    detWorker.addEventListener('message', on);
    detWorker.postMessage({ id, base: BASE, bitmap: bm }, [bm]);
  });
}

const FR = {
  person: 'Personne', couch: 'Canapé', chair: 'Chaise', 'dining table': 'Table', bed: 'Lit',
  'potted plant': 'Plante', tv: 'Télévision', laptop: 'Ordinateur', refrigerator: 'Réfrigérateur',
  bench: 'Banc', car: 'Voiture', bicycle: 'Vélo', motorcycle: 'Moto', toilet: 'Toilettes', sink: 'Évier',
  oven: 'Four', microwave: 'Micro-ondes', vase: 'Vase', clock: 'Horloge', book: 'Livre', suitcase: 'Valise',
  backpack: 'Sac à dos', handbag: 'Sac', umbrella: 'Parapluie', dog: 'Chien', cat: 'Chat', bottle: 'Bouteille',
  cup: 'Tasse', bowl: 'Bol', 'fire hydrant': "Bouche d'incendie", 'stop sign': 'Panneau stop',
  'traffic light': 'Feu', 'parking meter': 'Horodateur', truck: 'Camion', bus: 'Bus', keyboard: 'Clavier',
  mouse: 'Souris', remote: 'Télécommande', 'cell phone': 'Téléphone', bird: 'Oiseau', 'teddy bear': 'Peluche'
};

export async function loadModels(progress = () => {}) {
  if (!ort) {
    progress("Chargement du moteur d'IA…");
    ort = await import(BASE + 'ort.wasm.min.mjs');
    ort.env.wasm.wasmPaths = BASE;
    ort.env.wasm.numThreads = 1;
    ort.env.wasm.proxy = true;   // calcul de profondeur dans un fil séparé : l'écran ne se fige plus pendant l'analyse
  }
  if (!depthSess) {
    progress('Chargement du modèle de profondeur (une seule fois)…');
    depthSess = await ort.InferenceSession.create(BASE + 'depth.onnx', { executionProviders: ['wasm'], graphOptimizationLevel: 'all' });
  }
}

async function runDepth(img) {
  const W = img.width, H = img.height, L = 434;
  let dw, dh;
  if (H >= W) { dh = L; dw = Math.max(14, Math.round(L * W / H / 14) * 14); }
  else { dw = L; dh = Math.max(14, Math.round(L * H / W / 14) * 14); }
  const c = document.createElement('canvas'); c.width = dw; c.height = dh;
  const g = c.getContext('2d', { willReadFrequently: true }); g.imageSmoothingQuality = 'high'; g.drawImage(img, 0, 0, dw, dh);
  const px = g.getImageData(0, 0, dw, dh).data, N = dw * dh, f = new Float32Array(3 * N);
  const M = [0.485, 0.456, 0.406], S = [0.229, 0.224, 0.225];
  for (let i = 0; i < N; i++) for (let k = 0; k < 3; k++) f[k * N + i] = (px[i * 4 + k] / 255 - M[k]) / S[k];
  const out = await depthSess.run({ [depthSess.inputNames[0]]: new ort.Tensor('float32', f, [1, 3, dh, dw]) });
  const t = out[depthSess.outputNames[0]];
  return { d: Float32Array.from(t.data), w: t.dims[t.dims.length - 1], h: t.dims[t.dims.length - 2] };
}

/**
 * @param ctx {THREE, img (canvas cadré comme l'écran), q (quaternion caméra figé), h (hauteur m), tanV (tan demi-angle vertical), aspect}
 */
export async function analyse(ctx, progress = () => {}, isCancelled = () => false) {
  const { THREE, img, q, h, tanV, aspect } = ctx;
  const check = async () => { await tick(); if (isCancelled()) throw new Cancelled('Analyse annulée.'); };
  // la détection d'objets démarre tout de suite dans son propre fil, en parallèle de la profondeur
  const detP = detectInWorker(img).catch(() => []);
  await loadModels(progress); await check();
  progress('Estimation de la profondeur…');
  const t0 = performance.now();
  const D = await runDepth(img);
  const tDepth = performance.now() - t0; await check();
  const { w, d } = D, hh = D.h, N = w * hh;

  // Rayons (repère monde, profondeur caméra = 1) et profondeur théorique du sol par pixel
  const dir = new Float32Array(N * 3), floorZ = new Float32Array(N), v = new THREE.Vector3();
  for (let j = 0; j < hh; j++) for (let i = 0; i < w; i++) {
    const k = j * w + i;
    v.set(((i + 0.5) / w * 2 - 1) * tanV * aspect, (1 - (j + 0.5) / hh * 2) * tanV, -1).applyQuaternion(q);
    dir[k * 3] = v.x; dir[k * 3 + 1] = v.y; dir[k * 3 + 2] = v.z;
    floorZ[k] = v.y < -1e-3 ? h / -v.y : 0;
  }

  // RANSAC : d = a/Z + b sur les pixels où le sol est géométriquement possible
  progress('Repérage du sol…');
  const cand = [];
  for (let k = 0; k < N; k++) if (floorZ[k] > 0.3 && floorZ[k] < 12) cand.push(k);
  if (cand.length < 300) throw new Error('Visez davantage le sol (inclinez le téléphone vers le bas).');
  let dmin = Infinity, dmax = -Infinity;
  for (let k = 0; k < N; k++) { if (d[k] < dmin) dmin = d[k]; if (d[k] > dmax) dmax = d[k]; }
  const TAU = 0.06; // tolérance : 6 % d'écart de distance
  let best = { n: 0 };
  for (let it = 0; it < 260; it++) {
    const p = cand[(Math.random() * cand.length) | 0], r = cand[(Math.random() * cand.length) | 0];
    const x1 = 1 / floorZ[p], x2 = 1 / floorZ[r];
    if (Math.abs(x1 - x2) < 0.02) continue;
    const a = (d[p] - d[r]) / (x1 - x2), b = d[p] - a * x1;
    if (!(a > 0)) continue;
    let n = 0;
    for (let s = 0; s < cand.length; s += 5) { const k = cand[s], pr = a / floorZ[k]; if (Math.abs(d[k] - (pr + b)) < TAU * pr) n++; }
    if (n > best.n) best = { n, a, b };
  }
  if (!best.a) throw new Error("Sol non identifiable : visez une zone de sol dégagée et bien éclairée.");
  // Affinage par moindres carrés sur les inliers
  let sx = 0, sy = 0, sxx = 0, sxy = 0, n = 0;
  for (const k of cand) {
    const x = 1 / floorZ[k];
    if (Math.abs(d[k] - (best.a * x + best.b)) < TAU * best.a * x) { sx += x; sy += d[k]; sxx += x * x; sxy += x * d[k]; n++; }
  }
  let a = best.a, b = best.b;
  const den = n * sxx - sx * sx;
  if (n > 50 && Math.abs(den) > 1e-12) { const a2 = (n * sxy - sx * sy) / den; if (a2 > 0) { a = a2; b = (sy - a * sx) / n; } }
  const floorFrac = n / cand.length;
  if (floorFrac < 0.12) throw new Error("Trop peu de sol visible : reculez ou visez plus bas.");

  await check();
  // Profondeur métrique, masque du sol, points 3D
  const Z = new Float32Array(N), cls = new Uint8Array(N); // cls : 1 sol, 2 obstacle, 0 autre (mur lointain, ciel…)
  const P = new Float32Array(N * 3);
  for (let k = 0; k < N; k++) {
    const dd = d[k] - b;
    const z = dd > 1e-6 ? Math.min(15, Math.max(0.2, a / dd)) : 15;
    Z[k] = z;
    const x = z * dir[k * 3], y = h + z * dir[k * 3 + 1], zz = z * dir[k * 3 + 2];
    P[k * 3] = x; P[k * 3 + 1] = y; P[k * 3 + 2] = zz;
    if (y > 0.08 && y < 2.1 && z < 10) cls[k] = 2;
    if (floorZ[k] > 0 && Math.abs(d[k] - (a / floorZ[k] + b)) < 0.05 * a / floorZ[k]) {
      // Pente verticale : sur un sol, la disparité baisse en remontant dans l'image au rythme prévu par le plan ;
      // sur une face verticale (bas d'un meuble) elle reste quasi constante → rejeté.
      const ku = k - 3 * w;
      if (ku >= 0 && floorZ[ku] > 0) {
        const pred = a / floorZ[k] - a / floorZ[ku], act = d[k] - d[ku];
        if (pred > 1e-6 && (act < 0.45 * pred || act > 2.2 * pred)) continue;
      }
      cls[k] = 1;
    }
  }

  // Garde-fou : le sol doit être visible en bas de l'image (là où il est le plus proche). Sinon une surface
  // horizontale surélevée (assise, plateau de table) peut être prise pour le sol — ambiguïté d'échelle.
  { let fl = 0, tot = 0; for (let j = Math.floor(hh * 0.82); j < hh; j++) for (let i = 0; i < w; i += 2) { tot++; if (cls[j * w + i] === 1) fl++; }
    if (fl / tot < 0.3) throw new Error("Le bas de l'image doit montrer le sol : reculez d'un pas ou inclinez le téléphone vers le bas, puis relancez l'analyse."); }

  // Correction par le point de contact : là où un objet touche le sol (frontière sol → objet dans une colonne),
  // sa distance est connue exactement par la géométrie du sol. On recale la profondeur IA de toute la portion
  // d'objet située au-dessus (facteur multiplicatif borné), ce qui corrige l'erreur d'échelle propre à chaque objet.
  const corr = new Float32Array(N).fill(1);
  for (let i = 0; i < w; i++) {
    for (let j = hh - 1; j > 0; j--) {
      const k = j * w + i, up = k - w;
      if (cls[k] !== 1 || cls[up] === 1) continue;
      const zc = floorZ[k]; if (!(zc > 0.3)) continue;
      const sc = Math.min(1.6, Math.max(0.6, zc / Z[up]));
      let prev = Z[up];
      for (let jj = j - 1; jj >= 0; jj--) {
        const kk = jj * w + i;
        if (cls[kk] === 1) break;
        if (Z[kk] / prev > 1.25 || prev / Z[kk] > 1.25) break;   // discontinuité : autre surface (mur derrière…)
        prev = Z[kk]; corr[kk] = sc;
      }
    }
  }
  for (let k = 0; k < N; k++) {
    if (corr[k] === 1 || cls[k] === 1) continue;
    const z = Z[k] = Math.min(15, Math.max(0.2, Z[k] * corr[k]));
    const x = z * dir[k * 3], y = h + z * dir[k * 3 + 1], zz = z * dir[k * 3 + 2];
    P[k * 3] = x; P[k * 3 + 1] = y; P[k * 3 + 2] = zz;
    cls[k] = (y > 0.08 && y < 2.1 && z < 10) ? 2 : 0;
  }

  await check();
  // Carte d'occupation au sol : 0 inconnu, 1 libre, 2 obstacle (cellules de 5 cm, ±8 m)
  const CELL = 0.05, EXT = 8, G = Math.round(2 * EXT / CELL), occ = new Uint8Array(G * G);
  const gi = (x, z) => { const i = Math.floor((x + EXT) / CELL), j = Math.floor((z + EXT) / CELL); return (i < 0 || j < 0 || i >= G || j >= G) ? -1 : j * G + i; };
  for (let k = 0; k < N; k++) {
    if (cls[k] === 1) { const fz = floorZ[k], c = gi(fz * dir[k * 3], fz * dir[k * 3 + 2]); if (c >= 0 && occ[c] !== 2) occ[c] = 1; }
    else if (cls[k] === 2) { const c = gi(P[k * 3], P[k * 3 + 2]); if (c >= 0) occ[c] = 2; }
  }
  // Fermeture : comble les trous du sol lointain (pixels clairsemés), puis dilate les obstacles de 5 cm
  for (let pass = 0; pass < 3; pass++) {
    const nxt = occ.slice();
    for (let j = 1; j < G - 1; j++) for (let i = 1; i < G - 1; i++) {
      const c = j * G + i; if (occ[c] !== 0) continue;
      let f = 0;
      for (let dj = -1; dj <= 1; dj++) for (let di = -1; di <= 1; di++) if (occ[c + dj * G + di] === 1) f++;
      if (f >= 4) nxt[c] = 1;
    }
    occ.set(nxt);
  }
  { const nxt = occ.slice();
    for (let j = 1; j < G - 1; j++) for (let i = 1; i < G - 1; i++) if (occ[j * G + i] === 2)
      for (let dj = -1; dj <= 1; dj++) for (let di = -1; di <= 1; di++) nxt[(j + dj) * G + i + di] = 2;
    occ.set(nxt); }
  // Distance (m) à l'obstacle le plus proche (chanfrein 2 passes)
  const dist = new Float32Array(G * G).fill(1e9);
  for (let c = 0; c < G * G; c++) if (occ[c] === 2) dist[c] = 0;
  const D1 = CELL, D2 = CELL * Math.SQRT2;
  for (let j = 1; j < G; j++) for (let i = 1; i < G - 1; i++) { const c = j * G + i;
    dist[c] = Math.min(dist[c], dist[c - 1] + D1, dist[c - G] + D1, dist[c - G - 1] + D2, dist[c - G + 1] + D2); }
  for (let j = G - 2; j >= 0; j--) for (let i = G - 2; i > 0; i--) { const c = j * G + i;
    dist[c] = Math.min(dist[c], dist[c + 1] + D1, dist[c + G] + D1, dist[c + G + 1] + D2, dist[c + G - 1] + D2); }

  await check();
  // Maillage d'occultation (profondeur seule) : les objets réels masquent le produit placé derrière eux
  const step = 2, gw = Math.floor((w - 1) / step) + 1, gh = Math.floor((hh - 1) / step) + 1;
  const pos = new Float32Array(gw * gh * 3), idx = [];
  for (let j = 0; j < gh; j++) for (let i = 0; i < gw; i++) {
    const k = (j * step) * w + i * step, o = (j * gw + i) * 3;
    pos[o] = P[k * 3]; pos[o + 1] = P[k * 3 + 1]; pos[o + 2] = P[k * 3 + 2];
  }
  const kOf = (i, j) => (j * step) * w + i * step;
  for (let j = 0; j < gh - 1; j++) for (let i = 0; i < gw - 1; i++) {
    const ks = [kOf(i, j), kOf(i + 1, j), kOf(i, j + 1), kOf(i + 1, j + 1)];
    if (ks.some(k => cls[k] === 1 || Z[k] > 9.5)) continue;
    let zmin = Infinity, zmax = 0; for (const k of ks) { zmin = Math.min(zmin, Z[k]); zmax = Math.max(zmax, Z[k]); }
    if (zmax / zmin > 1.1) continue; // discontinuité de profondeur : pas de « toile » entre deux objets
    const v0 = j * gw + i, v1 = v0 + 1, v2 = v0 + gw, v3 = v2 + 1;
    idx.push(v0, v2, v1, v1, v2, v3);
  }
  const geo = new THREE.BufferGeometry();
  geo.setAttribute('position', new THREE.BufferAttribute(pos, 3));
  geo.setIndex(new THREE.BufferAttribute(new Uint32Array(idx), 1));
  const occluder = new THREE.Mesh(geo, new THREE.MeshBasicMaterial({ colorWrite: false, side: THREE.DoubleSide }));
  occluder.renderOrder = -1; occluder.frustumCulled = false; occluder.name = 'occultation';

  const cRv = new THREE.Vector3(1, 0, 0).applyQuaternion(q), cFv = new THREE.Vector3(0, 0, -1).applyQuaternion(q);
  const nR = Math.hypot(cRv.x, cRv.z) || 1, nF = Math.hypot(cFv.x, cFv.z) || 1;
  const cR = [cRv.x / nR, cRv.z / nR], cF = [cFv.x / nF, cFv.z / nF];
  // Détection d'objets, positionnés en 3D par la profondeur médiane de leur boîte
  progress('Reconnaissance des objets…'); await check();
  const objs = [];
  try {
    const dets = await detP; await check();
    for (const dt of dets) {
      const c = dt.categories[0], bb = dt.boundingBox; if (!c || !bb) continue;
      const x0 = Math.max(0, Math.floor(bb.originX / img.width * w)), x1 = Math.min(w - 1, Math.ceil((bb.originX + bb.width) / img.width * w));
      const y0 = Math.max(0, Math.floor(bb.originY / img.height * hh)), y1 = Math.min(hh - 1, Math.ceil((bb.originY + bb.height) / img.height * hh));
      const zs = [];
      for (let j = y0; j <= y1; j += 2) for (let i = x0; i <= x1; i += 2) { const k = j * w + i; if (cls[k] !== 1) zs.push(Z[k]); }
      if (zs.length < 6) continue;
      zs.sort((p, q2) => p - q2);
      const zm = zs[(zs.length * 0.4) | 0];
      const cx = (bb.originX + bb.width / 2) / img.width, cy = (bb.originY + bb.height * 0.3) / img.height;
      v.set((cx * 2 - 1) * tanV * aspect, (1 - cy * 2) * tanV, -1).applyQuaternion(q);
      const pW = [zm * v.x, h + zm * v.y, zm * v.z];
      // Dimensions : points 3D de la boîte appartenant à l'objet (profondeur proche de la médiane, hors sol et hors fond)
      const rx = cR[0], rz = cR[1], fx = cF[0], fz = cF[1], U = [], V = [], Y = [];
      for (let j = y0; j <= y1; j++) for (let i = x0; i <= x1; i++) {
        const k = j * w + i; if (cls[k] === 1) continue;
        const z = Z[k]; if (z < zm * 0.8 || z > zm * 1.3) continue;
        const X = P[k * 3], Yy = P[k * 3 + 1], ZZ = P[k * 3 + 2]; if (Yy < 0.02) continue;
        U.push(X * rx + ZZ * rz); V.push(X * fx + ZZ * fz); Y.push(Yy);
      }
      let dims = null;
      if (U.length > 30) {
        const pc = (A, q2) => { const B = Float32Array.from(A).sort(); return B[Math.min(B.length - 1, Math.max(0, Math.round(q2 * (B.length - 1))))]; };
        dims = { w: pc(U, 0.97) - pc(U, 0.03), h: pc(Y, 0.97), d: Math.max(0.05, pc(V, 0.92) - pc(V, 0.08)) };
      }
      objs.push({ name: FR[c.categoryName] || c.categoryName, raw: c.categoryName, score: c.score, dist: Math.hypot(pW[0], pW[2]), pos: pW, dims,
        box: [bb.originX, bb.originY, bb.width, bb.height] });
    }
  } catch (e) { if (e instanceof Cancelled) throw e; /* détection facultative */ }

  // Masque d'aperçu (sol en vert, obstacles en rouge)
  const mask = new ImageData(w, hh);
  for (let k = 0; k < N; k++) {
    const o = k * 4;
    if (cls[k] === 1) { mask.data[o] = 23; mask.data[o + 1] = 194; mask.data[o + 2] = 107; mask.data[o + 3] = 95; }
    else if (cls[k] === 2) { mask.data[o] = 229; mask.data[o + 1] = 56; mask.data[o + 2] = 59; mask.data[o + 3] = 85; }
  }
  return { occluder, objs, mask, grid: { occ, dist, G, CELL, EXT }, stats: { a, b, floorFrac, ms: Math.round(performance.now() - t0), msDepth: Math.round(tDepth), w, h: hh } };
}

// ---------- Géométrie du produit au sol ----------
const cellAt = (R, x, z) => { const g = R.grid; const i = Math.floor((x + g.EXT) / g.CELL), j = Math.floor((z + g.EXT) / g.CELL);
  return (i < 0 || j < 0 || i >= g.G || j >= g.G) ? -1 : j * g.G + i; };
const toWorld = (cx, cz, yaw, lx, lz) => [cx + lx * Math.cos(yaw) + lz * Math.sin(yaw), cz - lx * Math.sin(yaw) + lz * Math.cos(yaw)];

/** Contrôle d'emprise : nb de cellules obstacle / inconnues sous le produit (+ marge), dégagement minimal. */
export function footprint(R, cx, cz, yaw, bb, margin = 0) {
  const g = R.grid; let obst = 0, unknown = 0, total = 0, minClear = 99; const hits = [];
  for (let lx = bb.min.x - margin; lx <= bb.max.x + margin + 1e-6; lx += g.CELL) for (let lz = bb.min.z - margin; lz <= bb.max.z + margin + 1e-6; lz += g.CELL) {
    const [x, z] = toWorld(cx, cz, yaw, lx, lz); const c = cellAt(R, x, z); total++;
    if (c < 0 || g.occ[c] === 0) { unknown++; continue; }
    if (g.occ[c] === 2) { obst++; if (hits.length < 40) hits.push([x, z]); }
    minClear = Math.min(minClear, g.dist[c]);
  }
  return { obst, unknown, total, minClear, hits };
}

/** Recherche de la meilleure zone libre (face à l'utilisateur ou tourné de 90°). */
export function autoPlace(R, bb, fwd, minR = 1.8) {
  const g = R.grid; let best = null;
  const fl = Math.hypot(fwd[0], fwd[1]) || 1, fx = fwd[0] / fl, fz = fwd[1] / fl;
  for (let j = 0; j < g.G; j += 2) for (let i = 0; i < g.G; i += 2) {
    const c = j * g.G + i; if (g.occ[c] !== 1 || g.dist[c] < 0.25) continue;
    const x = (i + 0.5) * g.CELL - g.EXT, z = (j + 0.5) * g.CELL - g.EXT, r = Math.hypot(x, z);
    if (r < minR || r > 8) continue;
    const cosA = (x * fx + z * fz) / r; if (cosA < 0.75) continue;      // dans le champ analysé
    const face = Math.atan2(-x, -z) + Math.PI;
    for (const yaw of [face, face + Math.PI / 2]) {
      const f = footprint(R, x, z, yaw, bb, 0.1);
      if (f.obst > 0) continue;
      const known = 1 - f.unknown / f.total; if (known < 0.9) continue;
      const score = Math.min(f.minClear, 1.2) * 2 + known - Math.abs(r - (minR + 0.6)) * 0.12 - (1 - cosA) * 2 + (yaw === face ? 0.05 : 0);
      if (!best || score > best.score) best = { x, z, yaw, score, clear: f.minClear };
    }
  }
  return best;
}

/** Dégagement de chaque côté du produit jusqu'au premier obstacle (ou zone non analysée). */
export function clearances(R, cx, cz, yaw, bb) {
  const g = R.grid, out = {};
  // pour chaque côté : 5 lignes parallèles partant du bord du produit, vers l'extérieur
  const lines = {
    gauche:   t => [[bb.min.x, bb.min.z + (bb.max.z - bb.min.z) * t], [-1, 0]],
    droite:   t => [[bb.max.x, bb.min.z + (bb.max.z - bb.min.z) * t], [1, 0]],
    devant:   t => [[bb.min.x + (bb.max.x - bb.min.x) * t, bb.max.z], [0, 1]],
    derriere: t => [[bb.min.x + (bb.max.x - bb.min.x) * t, bb.min.z], [0, -1]]
  };
  for (const [name, f] of Object.entries(lines)) {
    let bestD = 4, known = true;
    for (let t = 0; t <= 1.0001; t += 0.25) {
      const [[lx, lz], [ux, uz]] = f(t);
      for (let dd = 0.025; dd <= bestD; dd += 0.025) {
        const [x, z] = toWorld(cx, cz, yaw, lx + ux * dd, lz + uz * dd); const c = cellAt(R, x, z);
        if (c < 0 || g.occ[c] === 0) { bestD = dd; known = false; break; }
        if (g.occ[c] === 2) { bestD = dd; known = true; break; }
      }
    }
    out[name] = { d: bestD, known };
  }
  return out;
}

/** Objet détecté le plus proche d'un point du sol (pour nommer un chevauchement). */
export function nearestObject(R, x, z) {
  let best = null;
  for (const o of R.objs) { const dd = Math.hypot(o.pos[0] - x, o.pos[2] - z); if (!best || dd < best.dd) best = { o, dd }; }
  return best && best.dd < 1.5 ? best.o : null;
}
