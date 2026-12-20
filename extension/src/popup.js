/* Varco — popup */
/* global Varco */
(function () {
  "use strict";
  const api = globalThis.browser || globalThis.chrome;
  const V = Varco;
  const $ = (id) => document.getElementById(id);

  let S = null;          // impostazioni correnti
  let site = "";         // sito della scheda attiva ("" se non è una pagina web)
  let tabId = null;
  let ipSeq = 0;
  let tickTimer = null;

  // ---------- dati ----------
  async function load() {
    S = Object.assign({}, V.DEFAULTS, await api.storage.local.get(null));
    return S;
  }
  const save = (patch) => api.storage.local.set(patch);
  const current = () => S.servers.find((x) => x.id === S.selectedId) || null;
  const isPaused = () => S.connected && S.pausedUntil > Date.now();

  function stateOf() {
    if (!S.connected) return "off";
    if (isPaused()) return "paused";
    if (S.status && S.status.error) return "error";
    return "on";
  }

  // ---------- disegno ----------
  function render() {
    const st = stateOf();
    document.body.dataset.state = st;
    const srv = current();

    $("state-label").textContent = { off: "Non protetto", on: "Protetto", paused: "In pausa", error: "Problema di connessione" }[st];
    $("power").disabled = !srv;
    $("power").title = srv ? (S.connected ? "Disconnetti" : "Connetti") : "Aggiungi prima un server";

    // posizione
    if (srv) {
      $("loc-flag").textContent = srv.builtin === "tor" ? "🧅" : V.flag(srv.country);
      $("loc-name").textContent = srv.name;
      $("loc-sub").textContent = [srv.city, srv.builtin === "tor" ? "Rete Tor" : V.countryName(srv.country)].filter(Boolean).join(" · ");
    } else {
      $("loc-flag").textContent = "＋";
      $("loc-name").textContent = S.servers.length ? "Scegli un server" : "Aggiungi il tuo primo server";
      $("loc-sub").textContent = S.servers.length ? `${S.servers.length} disponibili` : "Incolla il codice del tuo server";
    }

    // errore
    const err = st === "error" ? S.status.error : "";
    $("error-box").hidden = !err;
    $("error-text").textContent = err;

    // pausa
    $("pause-box").hidden = !S.connected;
    $("pause-active").hidden = !isPaused();
    $("pause-choose").hidden = isPaused();
    clearInterval(tickTimer);
    if (isPaused()) {
      const upd = () => {
        const left = S.pausedUntil - Date.now();
        if (left <= 0) { clearInterval(tickTimer); return; }
        $("pause-text").textContent = "Riprende tra " + V.formatRemaining(left);
      };
      upd();
      tickTimer = setInterval(upd, 15000);
    }

    // sito corrente
    $("site-box").hidden = !site;
    if (site) {
      $("site-name").textContent = site;
      $("site-ads").checked = S.adblock && !S.adAllow.includes(site);
      $("site-ads").disabled = !S.adblock;
      $("site-vpn").checked = !S.vpnBypass.includes(site);
      $("site-vpn").disabled = !S.connected;
    }
  }

  // ---------- controllo indirizzo IP ----------
  async function fetchJson(url, ms) {
    const ctl = new AbortController();
    const t = setTimeout(() => ctl.abort(), ms);
    try {
      const r = await fetch(url, { cache: "no-store", credentials: "omit", signal: ctl.signal });
      if (!r.ok) throw new Error("HTTP " + r.status);
      return await r.json();
    } finally { clearTimeout(t); }
  }

  async function checkIp() {
    const seq = ++ipSeq;
    const line = $("ip-line");
    if (isPaused()) { line.textContent = "La VPN riprenderà da sola"; return; }
    line.textContent = S.connected ? "Verifico la connessione…" : "Controllo il tuo indirizzo…";
    let info = null;
    for (const [url, map] of [
      ["https://ipinfo.io/json", (j) => ({ ip: j.ip, cc: j.country, city: j.city })],
      ["https://api.country.is/", (j) => ({ ip: j.ip, cc: j.country, city: "" })],
    ]) {
      try { info = map(await fetchJson(url, 8000)); if (info.ip) break; } catch (_) { info = null; }
    }
    if (seq !== ipSeq) return;
    if (!info || !info.ip) {
      line.textContent = S.connected ? "" : "Non riesco a leggere il tuo indirizzo";
      if (S.connected && !isPaused()) {
        await save({ status: { error: "Il server non risponde. Controlla che sia acceso e raggiungibile.", at: Date.now() } });
      }
      return;
    }
    line.textContent = `${V.flag(info.cc)} ${[info.city, V.countryName(info.cc)].filter(Boolean).join(", ")} · ${info.ip}`;
    line.title = S.connected ? "Indirizzo visto dai siti (tramite la VPN)" : "Il tuo indirizzo reale, visibile ai siti";
    if (S.connected && S.status && S.status.error) await save({ status: {} });
  }

  // ---------- azioni ----------
  async function toggle() {
    if (!current()) return show("list");
    document.body.dataset.state = "busy";
    await save({ connected: !S.connected, pausedUntil: 0 });
  }

  async function pause(minutes) {
    if (!minutes || minutes <= 0) return;
    await save({ pausedUntil: Date.now() + minutes * 60000 });
  }

  async function select(id) {
    await save({ selectedId: id, connected: true, pausedUntil: 0 });
    show("main");
  }

  async function reloadTab() { if (tabId != null) try { await api.tabs.reload(tabId); } catch (_) {} }

  // Salva, aspetta che il background abbia applicato la modifica, poi ricarica la scheda.
  function saveThenReload(patch, appliedKey) {
    return new Promise((resolve) => {
      let done = false;
      const finish = () => { if (done) return; done = true; api.storage.onChanged.removeListener(l); reloadTab().then(resolve); };
      const l = (c, area) => { if (area === "local" && c[appliedKey]) finish(); };
      api.storage.onChanged.addListener(l);
      setTimeout(finish, 3000);
      save(patch);
    });
  }

  // ---------- elenco server ----------
  function renderList() {
    const q = $("search").value.trim().toLowerCase();
    const box = $("server-list");
    box.textContent = "";
    if (!S.servers.length) {
      const e = document.createElement("div");
      e.className = "empty";
      e.textContent = "Nessun server. Tocca + per aggiungerne uno.";
      box.appendChild(e);
      return;
    }
    const groups = new Map();
    for (const s of S.servers) {
      const key = s.builtin === "tor" ? "~TOR" : (s.country || "ZZ");
      const label = s.builtin === "tor" ? "Tor" : V.countryName(s.country);
      const hay = `${s.name} ${s.city} ${label} ${s.country}`.toLowerCase();
      if (q && !hay.includes(q)) continue;
      if (!groups.has(key)) groups.set(key, { label, flag: s.builtin === "tor" ? "🧅" : V.flag(s.country), items: [] });
      groups.get(key).items.push(s);
    }
    const keys = [...groups.keys()].sort((a, b) => groups.get(a).label.localeCompare(groups.get(b).label, "it"));
    if (!keys.length) {
      const e = document.createElement("div");
      e.className = "empty";
      e.textContent = "Nessun risultato";
      box.appendChild(e);
    }
    for (const k of keys) {
      const g = groups.get(k);
      const h = document.createElement("div");
      h.className = "group";
      h.textContent = `${g.flag}  ${g.label}`;
      box.appendChild(h);
      for (const s of g.items) {
        const b = document.createElement("button");
        b.className = "srv" + (s.id === S.selectedId ? " sel" : "");
        const n = document.createElement("span");
        n.className = "n";
        const t = document.createElement("b");
        t.textContent = s.name;
        const sm = document.createElement("small");
        sm.textContent = s.city || s.host;
        n.append(t, sm);
        const tag = document.createElement("span");
        tag.className = "tag";
        tag.textContent = s.type === "socks5" ? "SOCKS" : s.type.toUpperCase();
        b.append(n, tag);
        b.addEventListener("click", () => select(s.id));
        box.appendChild(b);
      }
    }
  }

  function show(v) {
    for (const id of ["main", "list", "add"]) $("view-" + id).hidden = id !== v;
    if (v === "list") { renderList(); $("search").focus(); }
    if (v === "add") { $("add-msg").textContent = ""; $("code").focus(); }
  }

  async function addFromCode() {
    const { servers, errors } = V.parseImportCodes($("code").value);
    const msg = $("add-msg");
    if (!servers.length) { msg.className = "msg bad"; msg.textContent = errors[0]; return; }
    const list = S.servers.slice();
    for (const s of servers) {
      const dup = list.findIndex((x) => x.host === s.host && x.port === s.port && x.user === s.user);
      if (dup >= 0) list[dup] = Object.assign(s, { id: list[dup].id });
      else list.push(s);
    }
    await save({ servers: list, selectedId: S.selectedId || servers[0].id });
    $("code").value = "";
    msg.className = "msg ok";
    msg.textContent = servers.length === 1 ? "Server aggiunto." : `${servers.length} server aggiunti.`;
    setTimeout(() => show(S.servers.length ? "main" : "list"), 700);
  }

  // ---------- eventi ----------
  function wire() {
    $("power").addEventListener("click", toggle);
    $("location").addEventListener("click", () => show(S.servers.length ? "list" : "add"));
    $("open-options").addEventListener("click", () => api.runtime.openOptionsPage());
    $("list-back").addEventListener("click", () => show("main"));
    $("list-add").addEventListener("click", () => show("add"));
    $("add-back").addEventListener("click", () => show(S.servers.length ? "list" : "main"));
    $("add-go").addEventListener("click", addFromCode);
    $("add-more").addEventListener("click", () => api.runtime.openOptionsPage());
    $("search").addEventListener("input", renderList);
    $("retry").addEventListener("click", async () => { await save({ status: {} }); checkIp(); });
    $("err-disconnect").addEventListener("click", () => save({ connected: false, pausedUntil: 0 }));
    $("resume").addEventListener("click", () => save({ pausedUntil: 0 }));
    document.querySelectorAll(".chip[data-min]").forEach((c) => c.addEventListener("click", () => pause(Number(c.dataset.min))));
    $("pause-custom-toggle").addEventListener("click", () => { $("pause-custom").hidden = !$("pause-custom").hidden; });
    $("pause-go").addEventListener("click", () => {
      const n = Math.min(999, Math.max(1, Math.round(Number($("pause-num").value) || 0)));
      pause(n * Number($("pause-unit").value));
    });
    $("site-ads").addEventListener("change", async () => {
      await saveThenReload({ adAllow: V.toggleIn(S.adAllow, site) }, "adApplied");
    });
    $("site-vpn").addEventListener("change", async () => {
      await saveThenReload({ vpnBypass: V.toggleIn(S.vpnBypass, site) }, "applied");
    });

    api.storage.onChanged.addListener(async (changes, area) => {
      if (area !== "local") return;
      await load();
      render();
      if (!$("view-list").hidden) renderList();
      // Il background ha finito di applicare: verifico il nuovo indirizzo.
      if (changes.applied) checkIp();
    });
  }

  async function init() {
    await load();
    try {
      const [tab] = await api.tabs.query({ active: true, currentWindow: true });
      if (tab && tab.url && /^https?:/.test(tab.url)) {
        site = V.siteOf(new URL(tab.url).hostname);
        tabId = tab.id;
      }
    } catch (_) {}
    wire();
    render();
    checkIp();
  }
  init();
})();
