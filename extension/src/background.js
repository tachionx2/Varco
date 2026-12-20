/* Varco — service worker (Chrome/Edge) / background script (Firefox). */
/* global Varco */
if (typeof importScripts === "function" && typeof Varco === "undefined") importScripts("lib/core.js");

const api = globalThis.browser || globalThis.chrome;
const IS_FIREFOX = typeof globalThis.browser !== "undefined" && !!api.proxy && typeof api.proxy.onRequest !== "undefined";
const V = Varco;

// ---------- stato ----------
let cache = null; // impostazioni in memoria (ricaricate a ogni risveglio)

async function load() {
  const got = await api.storage.local.get(null);
  cache = Object.assign({}, V.DEFAULTS, got);
  return cache;
}
async function settings() {
  return cache || load();
}
async function setStatus(status) {
  await api.storage.local.set({ status: Object.assign({ at: Date.now() }, status) });
}

function activeServer(s) {
  if (!s.connected) return null;
  if (s.pausedUntil && s.pausedUntil > Date.now()) return null;
  return s.servers.find((x) => x.id === s.selectedId) || null;
}

// ---------- proxy ----------
async function applyProxy(s) {
  const srv = activeServer(s);
  if (IS_FIREFOX) {
    // Firefox usa proxy.onRequest (sotto), qui gestiamo solo WebRTC.
  } else {
    if (srv) {
      await api.proxy.settings.set({ value: { mode: "pac_script", pacScript: { data: V.buildPac(srv, s.vpnBypass), mandatory: true } }, scope: "regular" });
      const lv = await api.proxy.settings.get({});
      if (lv.levelOfControl !== "controlled_by_this_extension") {
        await setStatus({ error: "Un'altra estensione sta controllando il proxy. Disattivala per usare Varco." });
      }
    } else {
      await api.proxy.settings.clear({ scope: "regular" });
    }
  }
  await applyWebrtc(!!srv && s.webrtc);
}

async function applyWebrtc(protect) {
  try {
    const p = api.privacy && api.privacy.network && api.privacy.network.webRTCIPHandlingPolicy;
    if (!p) return;
    if (protect) await p.set({ value: "disable_non_proxied_udp" });
    else await p.clear({});
  } catch (_) { /* non disponibile: ignoro */ }
}

// Firefox: ogni richiesta chiede a noi dove andare.
if (IS_FIREFOX) {
  api.proxy.onRequest.addListener(async (details) => {
    const s = await settings();
    const srv = activeServer(s);
    if (!srv) return { type: "direct" };
    let host = "";
    try { host = new URL(details.url).hostname; } catch (_) { return { type: "direct" }; }
    if (V.shouldBypass(host, s.vpnBypass)) return { type: "direct" };
    const info = { type: srv.type === "socks5" ? "socks" : srv.type, host: srv.host.replace(/^\[|\]$/g, ""), port: srv.port, failoverTimeout: 5 };
    if (srv.type === "socks5") {
      info.proxyDNS = true;
      if (srv.user) { info.username = srv.user; info.password = srv.pass; }
    } else if (srv.user) {
      info.proxyAuthorizationHeader = "Basic " + btoa(unescape(encodeURIComponent(srv.user + ":" + srv.pass)));
    }
    return info; // nessun "direct" di riserva: kill switch
  }, { urls: ["<all_urls>"] });
  api.proxy.onError.addListener((e) => setStatus({ error: "Server non raggiungibile: " + (e && e.message ? e.message : "errore di rete") }));
} else {
  // Chrome/Edge: credenziali del proxy.
  const tries = new Map();
  api.webRequest.onAuthRequired.addListener((details, callback) => {
    if (!details.isProxy) return callback({});
    settings().then((s) => {
      const srv = activeServer(s);
      const n = (tries.get(details.requestId) || 0) + 1;
      tries.set(details.requestId, n);
      if (tries.size > 500) tries.clear();
      if (!srv || !srv.user || n > 1) {
        if (srv && n > 1) setStatus({ error: "Il server ha rifiutato nome utente o password." });
        return callback({ cancel: true });
      }
      callback({ authCredentials: { username: srv.user, password: srv.pass } });
    });
  }, { urls: ["<all_urls>"] }, ["asyncBlocking"]);
  api.webRequest.onCompleted.addListener((d) => tries.delete(d.requestId), { urls: ["<all_urls>"] });
  api.webRequest.onErrorOccurred.addListener((d) => tries.delete(d.requestId), { urls: ["<all_urls>"] });
  api.proxy.onProxyError.addListener((e) => {
    if (e && e.fatal !== false) setStatus({ error: "Server non raggiungibile (" + (e.error || "errore") + ")" });
  });
}

// Una pagina caricata correttamente tramite la VPN cancella un errore precedente.
api.webRequest.onCompleted.addListener(async (d) => {
  if (d.type !== "main_frame" || d.statusCode >= 400) return;
  const s = await settings();
  if (!activeServer(s)) return;
  let host = "";
  try { host = new URL(d.url).hostname; } catch (_) { return; }
  if (V.shouldBypass(host, s.vpnBypass)) return;
  const st = (await api.storage.local.get("status")).status || {};
  if (st.error) await api.storage.local.set({ status: {} });
}, { urls: ["<all_urls>"], types: ["main_frame"] });

// ---------- blocco pubblicità ----------
const ALLOW_RULE_ID = 1;

async function applyAdblock(s) {
  // 1) Liste di blocco di rete
  try {
    const enabled = await api.declarativeNetRequest.getEnabledRulesets();
    const on = enabled.includes("ads");
    if (s.adblock && !on) await api.declarativeNetRequest.updateEnabledRulesets({ enableRulesetIds: ["ads"] });
    if (!s.adblock && on) await api.declarativeNetRequest.updateEnabledRulesets({ disableRulesetIds: ["ads"] });
  } catch (e) { console.warn("ruleset", e); }

  // 2) Siti dove la pubblicità è permessa
  const old = await api.declarativeNetRequest.getDynamicRules();
  const addRules = s.adAllow.length ? [{
    id: ALLOW_RULE_ID, priority: 1000, action: { type: "allowAllRequests" },
    condition: { requestDomains: s.adAllow, resourceTypes: ["main_frame", "sub_frame"] },
  }] : [];
  await api.declarativeNetRequest.updateDynamicRules({ removeRuleIds: old.map((r) => r.id), addRules });

  // 3) Script nelle pagine (nascondere riquadri pubblicitari, YouTube)
  await registerScripts(s);
}

function excludeFor(list) {
  const out = [];
  for (const d of list) out.push(`*://${d}/*`, `*://*.${d}/*`);
  return out;
}

async function registerScripts(s) {
  const reg = await api.scripting.getRegisteredContentScripts();
  const ours = reg.map((r) => r.id).filter((id) => id.startsWith("varco-"));
  if (ours.length) await api.scripting.unregisterContentScripts({ ids: ours });
  if (!s.adblock) return;

  const exclude = excludeFor(s.adAllow);
  const list = [{
    id: "varco-cosmetic", matches: ["<all_urls>"], css: ["content/cosmetic.css"],
    runAt: "document_start", allFrames: true,
  }];
  if (s.youtube && !V.shouldBypass("youtube.com", s.adAllow)) {
    list.push({ id: "varco-yt-css", matches: ["*://*.youtube.com/*"], css: ["content/youtube.css"], runAt: "document_start" });
    list.push({ id: "varco-yt", matches: ["*://*.youtube.com/*"], js: ["content/youtube.js"], runAt: "document_start", world: "MAIN" });
  }
  for (const c of list) if (exclude.length) c.excludeMatches = exclude;
  try {
    await api.scripting.registerContentScripts(list);
  } catch (e) {
    // Browser senza supporto "world: MAIN": ripiego sullo script isolato (salta comunque gli spot).
    console.warn("register MAIN fallito, ripiego", e);
    for (const c of list) delete c.world;
    await api.scripting.registerContentScripts(list);
  }
}

// ---------- icona e badge ----------
async function applyBadge(s) {
  const st = (await api.storage.local.get("status")).status || {};
  const paused = s.connected && s.pausedUntil > Date.now();
  const on = !!activeServer(s);
  let state = on ? "on" : paused ? "paused" : "off";
  let text = "";
  if (paused) text = V.badgeRemaining(s.pausedUntil - Date.now());
  if (on && st.error) { state = "error"; text = "!"; }
  const action = api.action || api.browserAction;
  await action.setIcon({ path: { 16: `icons/${state}-16.png`, 32: `icons/${state}-32.png` } });
  await action.setBadgeText({ text });
  await action.setBadgeBackgroundColor({ color: state === "error" ? "#d93025" : "#8a6d00" });
  const title = on ? `Varco: protetto (${(s.servers.find((x) => x.id === s.selectedId) || {}).name || ""})` :
    paused ? `Varco: in pausa, riprende tra ${V.formatRemaining(s.pausedUntil - Date.now())}` : "Varco: non protetto";
  await action.setTitle({ title });
}

// ---------- pausa ----------
async function applyAlarms(s) {
  await api.alarms.clear("resume");
  await api.alarms.clear("tick");
  if (s.connected && s.pausedUntil > Date.now()) {
    api.alarms.create("resume", { when: s.pausedUntil });
    api.alarms.create("tick", { periodInMinutes: 1 });
  }
}

api.alarms.onAlarm.addListener(async (a) => {
  const s = await load();
  if (a.name === "resume") {
    await api.storage.local.set({ pausedUntil: 0 }); // onChanged riapplica tutto
  } else if (a.name === "tick") {
    if (!(s.pausedUntil > Date.now())) await api.storage.local.set({ pausedUntil: 0 });
    else await applyBadge(s);
  }
});

// ---------- orchestrazione ----------
let queue = Promise.resolve();
function applyAll(reason) {
  queue = queue.then(async () => {
    const s = await load();
    if (s.pausedUntil && s.pausedUntil <= Date.now()) {
      await api.storage.local.set({ pausedUntil: 0 });
      s.pausedUntil = 0;
    }
    await applyProxy(s);
    await applyAlarms(s);
    await applyBadge(s);
    await api.storage.local.set({ applied: Date.now() });
  }).catch((e) => console.error("applyAll", reason, e));
  return queue;
}
let adQueue = Promise.resolve();
function applyAds() {
  adQueue = adQueue.then(async () => {
    await applyAdblock(await load());
    await api.storage.local.set({ adApplied: Date.now() });
  }).catch((e) => console.error("adblock", e));
  return adQueue;
}

const PROXY_KEYS = ["servers", "selectedId", "connected", "pausedUntil", "vpnBypass", "webrtc"];
const AD_KEYS = ["adblock", "youtube", "adAllow"];

api.storage.onChanged.addListener((changes, area) => {
  if (area !== "local") return;
  cache = null;
  const keys = Object.keys(changes);
  if (keys.some((k) => PROXY_KEYS.includes(k))) {
    // Nuova connessione o cambio server: azzero l'errore precedente.
    if (keys.some((k) => ["selectedId", "connected", "pausedUntil", "servers"].includes(k))) api.storage.local.set({ status: {} });
    applyAll("change");
  } else if (keys.includes("status")) {
    load().then(applyBadge);
  }
  if (keys.some((k) => AD_KEYS.includes(k))) applyAds();
});

api.runtime.onInstalled.addListener(async (d) => {
  if (d.reason === "install") {
    await api.storage.local.set(Object.assign({}, V.DEFAULTS, await api.storage.local.get(null)));
    api.runtime.openOptionsPage && api.runtime.openOptionsPage();
  }
  applyAll("installed");
  applyAds();
});
api.runtime.onStartup.addListener(() => { applyAll("startup"); applyAds(); });

// Risveglio generico del service worker
applyAll("wake");
