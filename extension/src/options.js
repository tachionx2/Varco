/* Varco — pagina impostazioni */
/* global Varco */
(function () {
  "use strict";
  const api = globalThis.browser || globalThis.chrome;
  const V = Varco;
  const $ = (id) => document.getElementById(id);
  const IS_FIREFOX = typeof globalThis.browser !== "undefined";
  let S = null;

  const ISO = ("AD AE AF AG AL AM AO AR AT AU AZ BA BB BD BE BF BG BH BI BJ BN BO BR BS BT BW BY BZ CA CD CF CG CH CI CL CM CN CO CR CU CV CY CZ " +
    "DE DJ DK DM DO DZ EC EE EG ER ES ET FI FJ FM FR GA GB GD GE GH GM GN GQ GR GT GW GY HK HN HR HT HU ID IE IL IN IQ IR IS IT JM JO JP KE KG KH " +
    "KI KM KN KP KR KW KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MG MH MK ML MM MN MO MR MT MU MV MW MX MY MZ NA NE NG NI NL NO NP NR NZ OM " +
    "PA PE PG PH PK PL PS PT PW PY QA RO RS RU RW SA SB SC SD SE SG SI SK SL SM SN SO SR SS ST SV SY SZ TD TG TH TJ TL TM TN TO TR TT TV TW TZ UA " +
    "UG US UY UZ VA VC VE VN VU WS XK YE ZA ZM ZW").split(" ");

  async function load() { S = Object.assign({}, V.DEFAULTS, await api.storage.local.get(null)); }
  const save = (p) => api.storage.local.set(p);
  function msg(id, text, ok) { const m = $(id); m.className = "msg " + (ok ? "ok" : "bad"); m.textContent = text; if (ok) setTimeout(() => { if (m.textContent === text) m.textContent = ""; }, 3000); }

  // ---------- server ----------
  function renderServers() {
    const box = $("servers");
    box.textContent = "";
    if (!S.servers.length) {
      const e = document.createElement("div"); e.className = "empty"; e.textContent = "Ancora nessun server.";
      box.appendChild(e); return;
    }
    for (const s of S.servers) {
      const row = document.createElement("div");
      row.className = "srv-item" + (s.id === S.selectedId ? " sel" : "");
      const f = document.createElement("span"); f.className = "flag"; f.textContent = s.builtin === "tor" ? "🧅" : V.flag(s.country);
      const n = document.createElement("span"); n.className = "n";
      const b = document.createElement("b"); b.textContent = s.name;
      const sm = document.createElement("small");
      sm.textContent = `${[s.city, s.builtin === "tor" ? "Tor" : V.countryName(s.country)].filter(Boolean).join(", ")} · ${s.type.toUpperCase()} ${s.host}:${s.port}${s.user ? " · con password" : ""}`;
      n.append(b, sm);
      const edit = document.createElement("button"); edit.className = "btn small ghost"; edit.textContent = "Modifica";
      edit.addEventListener("click", () => fillForm(s));
      const del = document.createElement("button"); del.className = "btn small danger"; del.textContent = "Elimina";
      del.addEventListener("click", async () => {
        if (!confirm(`Eliminare il server "${s.name}"?`)) return;
        const patch = { servers: S.servers.filter((x) => x.id !== s.id) };
        if (S.selectedId === s.id) Object.assign(patch, { selectedId: patch.servers[0] ? patch.servers[0].id : null, connected: false });
        await save(patch);
      });
      row.append(f, n, edit, del);
      box.appendChild(row);
    }
  }

  async function upsert(list) {
    const servers = S.servers.slice();
    for (const s of list) {
      const i = servers.findIndex((x) => x.id === s.id || (x.host === s.host && x.port === s.port && x.user === s.user));
      if (i >= 0) servers[i] = Object.assign({}, s, { id: servers[i].id });
      else servers.push(s);
    }
    await save({ servers, selectedId: S.selectedId && servers.some((x) => x.id === S.selectedId) ? S.selectedId : servers[0].id });
  }

  function fillForm(s) {
    const f = $("manual");
    $("manual-box").open = true;
    for (const k of ["id", "name", "country", "city", "type", "host", "port", "user", "pass"]) f.elements[k].value = s[k] != null ? s[k] : "";
    f.scrollIntoView({ behavior: "smooth", block: "center" });
    f.elements.name.focus();
  }

  function wireServers() {
    const sel = $("country");
    const opts = ISO.map((c) => [c, V.countryName(c)]).sort((a, b) => a[1].localeCompare(b[1], "it"));
    sel.appendChild(new Option("—", ""));
    for (const [c, name] of opts) sel.appendChild(new Option(`${V.flag(c)}  ${name}`, c));

    $("add-code").addEventListener("click", async () => {
      const { servers, errors } = V.parseImportCodes($("code").value);
      if (!servers.length) return msg("code-msg", errors[0], false);
      await upsert(servers);
      $("code").value = "";
      msg("code-msg", (servers.length === 1 ? "Server aggiunto" : `${servers.length} server aggiunti`) + (errors.length ? ` (${errors.length} codici non validi)` : ""), true);
    });

    $("manual").addEventListener("submit", async (e) => {
      e.preventDefault();
      const f = e.target.elements;
      const s = { id: f.id.value || undefined, name: f.name.value, country: f.country.value, city: f.city.value, type: f.type.value,
        host: f.host.value.trim(), port: Number(f.port.value), user: f.user.value, pass: f.pass.value };
      const errs = V.validateServer(s);
      if (!IS_FIREFOX && s.type === "socks5" && s.user) errs.push("Chrome/Edge non supportano la password su SOCKS5: usa HTTPS");
      if (errs.length) return msg("manual-msg", errs.join(". "), false);
      const old = S.servers.find((x) => x.id === s.id);
      await upsert([V.normalizeServer(Object.assign({}, old || {}, s))]);
      e.target.reset();
      f.id.value = "";
      msg("manual-msg", "Salvato", true);
    });
    $("manual-cancel").addEventListener("click", () => { $("manual").reset(); $("manual").elements.id.value = ""; });

    const tor = (port) => upsert([V.normalizeServer({ id: "tor-" + port, builtin: "tor", name: port === 9150 ? "Tor (Tor Browser)" : "Tor (servizio)", type: "socks5", host: "127.0.0.1", port })]);
    $("tor-browser").addEventListener("click", () => tor(9150));
    $("tor-service").addEventListener("click", () => tor(9050));
  }

  // ---------- elenchi di siti ----------
  function renderSites(key) {
    const box = $(key);
    box.textContent = "";
    if (!S[key].length) { const e = document.createElement("span"); e.className = "muted small"; e.textContent = "Nessuno"; box.appendChild(e); }
    for (const d of S[key]) {
      const p = document.createElement("span"); p.className = "pill"; p.textContent = d;
      const x = document.createElement("button"); x.title = "Rimuovi"; x.textContent = "×";
      x.addEventListener("click", () => save({ [key]: S[key].filter((y) => y !== d) }));
      p.appendChild(x); box.appendChild(p);
    }
  }
  function wireSites(key) {
    $(key + "-add").addEventListener("submit", async (e) => {
      e.preventDefault();
      const input = e.target.querySelector("input");
      const d = V.cleanDomain(input.value);
      if (!d) { input.focus(); return; }
      if (!S[key].includes(d)) await save({ [key]: [...S[key], d].sort() });
      input.value = "";
    });
  }

  // ---------- interruttori ----------
  function renderSwitches() { for (const k of ["adblock", "youtube", "webrtc"]) $(k).checked = !!S[k]; $("youtube").disabled = !S.adblock; }
  function wireSwitches() { for (const k of ["adblock", "youtube", "webrtc"]) $(k).addEventListener("change", (e) => save({ [k]: e.target.checked })); }

  // ---------- backup ----------
  function wireBackup() {
    $("export").addEventListener("click", () => {
      const keys = ["servers", "selectedId", "adblock", "youtube", "webrtc", "adAllow", "vpnBypass"];
      const data = { varco: 1, exported: new Date().toISOString() };
      for (const k of keys) data[k] = S[k];
      const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: "application/json" }));
      const a = document.createElement("a"); a.href = url; a.download = "varco-impostazioni.json"; a.click();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
    });
    $("import").addEventListener("change", async (e) => {
      const file = e.target.files[0];
      e.target.value = "";
      if (!file) return;
      try {
        const d = JSON.parse(await file.text());
        if (d.varco !== 1) throw new Error();
        const servers = (d.servers || []).filter((s) => !V.validateServer(s).length).map(V.normalizeServer);
        const clean = (l) => (Array.isArray(l) ? l.map(V.cleanDomain).filter(Boolean) : []);
        await save({
          servers, selectedId: servers.some((s) => s.id === d.selectedId) ? d.selectedId : (servers[0] ? servers[0].id : null),
          adblock: d.adblock !== false, youtube: d.youtube !== false, webrtc: d.webrtc !== false,
          adAllow: clean(d.adAllow), vpnBypass: clean(d.vpnBypass), connected: false, pausedUntil: 0,
        });
        msg("backup-msg", `Importato: ${servers.length} server`, true);
      } catch (_) { msg("backup-msg", "File non valido", false); }
    });
  }

  function renderAll() { renderServers(); renderSites("adAllow"); renderSites("vpnBypass"); renderSwitches(); }

  (async function init() {
    await load();
    wireServers(); wireSites("adAllow"); wireSites("vpnBypass"); wireSwitches(); wireBackup();
    renderAll();
    $("version").textContent = "Versione " + api.runtime.getManifest().version;
    api.storage.onChanged.addListener(async (c, area) => { if (area === "local" && !c.applied) { await load(); renderAll(); } });
  })();
})();
