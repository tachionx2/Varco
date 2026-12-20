/* Varco — YouTube senza spot. Gira nel contesto della pagina, a inizio caricamento.
   1) Toglie gli spot dai dati del player prima che il player li legga (nessuno spot caricato).
   2) Se uno spot passa comunque, lo salta in silenzio (muto, avanti veloce, "Salta").
   Le funzioni sostituite si presentano come native, così la pagina non nota differenze. */
(function () {
  "use strict";
  if (window.__varcoYT) return;
  Object.defineProperty(window, "__varcoYT", { value: true, enumerable: false });

  const AD_KEYS = ["adPlacements", "adSlots", "playerAds"];
  const native = new WeakMap();
  const fnToString = Function.prototype.toString;

  function disguise(fake, real) {
    native.set(fake, fnToString.call(real));
    try { Object.defineProperty(fake, "name", { value: real.name }); } catch (_) {}
    try { Object.defineProperty(fake, "length", { value: real.length }); } catch (_) {}
    return fake;
  }
  const toStringProxy = function toString() {
    if (native.has(this)) return native.get(this);
    return fnToString.call(this);
  };
  native.set(toStringProxy, fnToString.call(fnToString));
  Function.prototype.toString = toStringProxy;

  function prune(o) {
    if (!o || typeof o !== "object") return o;
    try {
      let hit = false;
      for (const target of [o, o.playerResponse, o.response && o.response.playerResponse]) {
        if (!target || typeof target !== "object") continue;
        for (const k of AD_KEYS) if (k in target) { delete target[k]; hit = true; }
      }
      // risposta "next/player" in array (app mobile web)
      if (!hit && Array.isArray(o)) for (const x of o) if (x && typeof x === "object" && x.playerResponse) prune(x);
    } catch (_) {}
    return o;
  }

  // JSON.parse
  const realParse = JSON.parse;
  JSON.parse = disguise(function parse(text, reviver) {
    const r = realParse.call(this, text, reviver);
    if (typeof text === "string" && text.length > 200 && /"(adPlacements|adSlots|playerAds)"/.test(text)) prune(r);
    return r;
  }, realParse);

  // Response.prototype.json (richieste /youtubei/v1/player)
  const realJson = Response.prototype.json;
  Response.prototype.json = disguise(function json() {
    return realJson.call(this).then(prune);
  }, realJson);

  // Dati incorporati nella pagina
  for (const name of ["ytInitialPlayerResponse"]) {
    let value;
    try {
      Object.defineProperty(window, name, {
        configurable: true,
        get() { return value; },
        set(v) { value = prune(v); },
      });
    } catch (_) {}
  }

  // ---- rete di sicurezza: salta gli spot che arrivano comunque ----
  let wasMuted = null, wasRate = 1;
  function handle() {
    const player = document.querySelector("#movie_player, .html5-video-player");
    if (!player) return;
    const video = player.querySelector("video");
    const ad = player.classList.contains("ad-showing") || player.classList.contains("ad-interrupting");
    if (ad) {
      const skip = player.querySelector(".ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-slot button");
      if (skip) skip.click();
      if (!video) return;
      if (wasMuted === null) { wasMuted = video.muted; wasRate = video.playbackRate === 16 ? 1 : video.playbackRate; }
      video.muted = true;
      if (isFinite(video.duration) && video.duration > 0 && video.currentTime < video.duration - 0.3) {
        try { video.currentTime = video.duration - 0.1; } catch (_) {}
      }
      try { video.playbackRate = 16; } catch (_) {}
    } else if (wasMuted !== null && video) {
      video.muted = wasMuted;
      if (video.playbackRate === 16) video.playbackRate = wasRate;
      wasMuted = null;
    }
  }

  let scheduled = false;
  const mo = new MutationObserver(() => {
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(() => { scheduled = false; handle(); });
  });
  function start() {
    mo.observe(document.documentElement, { subtree: true, attributes: true, attributeFilter: ["class"], childList: true });
    handle();
  }
  if (document.documentElement) start();
  else document.addEventListener("readystatechange", start, { once: true });
})();
