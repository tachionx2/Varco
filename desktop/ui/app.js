/* Varco desktop — interfaccia */
(function () {
  "use strict";
  const T = window.__TAURI__;
  const invoke = (cmd, args) => T.core.invoke(cmd, args || {});
  const $ = (id) => document.getElementById(id);
  let S = null;
  let tick = null;
  let tab = "mine";
  let gates = null, gatesErr = "", openCc = null;
  let regions = null, regionsErr = "", orphans = [], armed = null;
  let torFor = null;

  // ---------- utilità ----------
  function flag(cc) {
    if (!/^[A-Z]{2}$/.test(cc || "")) return "🌐";
    return String.fromCodePoint(...[...cc].map((c) => 0x1f1e6 + c.charCodeAt(0) - 65));
  }
  let dn = null;
  function countryName(cc) {
    if (!/^[A-Z]{2}$/.test(cc || "")) return "Altro";
    try { dn = dn || new Intl.DisplayNames(["it"], { type: "region" }); return dn.of(cc) || cc; } catch (_) { return cc; }
  }
  function remaining(ms) {
    const m = Math.max(0, Math.ceil(ms / 60000));
    if (m >= 60) { const h = Math.floor(m / 60), r = m % 60; return r ? `${h} h ${r} min` : `${h} h`; }
    return `${m} min`;
  }
  const current = () => (S.servers || []).find((s) => s.id === S.selected) || null;

  // ---------- disegno ----------
  function render() {
    if (!S) return;
    const st = S.status;
    document.body.dataset.state = st === "connecting" ? "busy" : st;
    $("state-label").textContent = { off: "Non protetto", connecting: "Connessione…", on: "Protetto", paused: "In pausa", error: "Problema di connessione" }[st];

    // motore mancante
    const p = S.engine_problem;
    $("engine-box").hidden = !p;
    if (p === "WINDOWS_NEEDS_OPENVPN") {
      $("engine-text").textContent = "Questo server usa OpenVPN: installa una volta OpenVPN per Windows (gratuito, ufficiale: scegli l'installatore \"Windows 64-bit MSI\"), poi riapri Varco.";
      $("engine-btn").hidden = false;
      $("engine-btn").textContent = "Scarica OpenVPN";
      $("engine-btn").dataset.link = "openvpn-windows";
    } else if (p === "WINDOWS_NEEDS_WIREGUARD") {
      $("engine-text").textContent = "Per funzionare, Varco usa WireGuard per Windows (gratuito, ufficiale). Installalo una volta, poi riapri Varco.";
      $("engine-btn").hidden = false;
      $("engine-btn").textContent = "Scarica WireGuard";
      $("engine-btn").dataset.link = "wireguard-windows";
    } else if (p) {
      $("engine-text").textContent = p;
      $("engine-btn").hidden = S.os !== "macos";
      $("engine-btn").textContent = "Apri brew.sh";
      $("engine-btn").dataset.link = "homebrew";
    }

    const srv = current();
    $("power").disabled = !srv || !!p;
    if (srv) {
      $("loc-flag").textContent = srv.tor ? "🧅" : flag(srv.country);
      $("loc-name").textContent = srv.name;
      $("loc-sub").textContent = srv.tor ? ["Tor sopra la VPN", srv.city].filter(Boolean).join(" · ")
        : srv.source === "vpngate" ? `Gratuito (VPN Gate) · ${countryName(srv.country)}`
        : srv.source === "cloud" ? `Server a ore · ${countryName(srv.country)} · si cancella quando ti scolleghi`
        : [srv.city, countryName(srv.country)].filter(Boolean).join(" · ");
    } else {
      $("loc-flag").textContent = "＋";
      $("loc-name").textContent = "Scegli un server";
      $("loc-sub").textContent = "Gratuiti nel mondo, a ore nella città che vuoi, o il tuo";
    }

    // indirizzo
    let ip = "";
    if (st === "paused") ip = "La VPN riprenderà da sola";
    else if (S.checking) ip = st === "off" ? "Controllo il tuo indirizzo…" : "Verifico la connessione…";
    else if (S.ip) ip = `${flag(S.ip.country)} ${[S.ip.city, countryName(S.ip.country)].filter(Boolean).join(", ")} · ${S.ip.ip}`;
    else if (st === "off") ip = "Il tuo indirizzo reale è visibile ai siti";
    $("ip-line").textContent = ip || "\u00a0";
    $("progress").hidden = !S.progress;
    $("progress").textContent = S.progress || "";

    // Tor sopra la VPN: paese di uscita scelto dall'app
    const torOk = !!srv && srv.tor && srv.panel && st === "on";
    $("tor-box").hidden = !torOk;
    if (torOk && torFor !== srv.id) { torFor = srv.id; loadTor(); }
    if (!torOk) torFor = null;

    // errore
    const showErr = !!S.error && st !== "connecting";
    $("error-box").hidden = !showErr;
    $("error-text").textContent = S.error || "";
    $("err-off").hidden = st === "off";

    // pausa
    $("pause-box").hidden = !(st === "on" || st === "paused" || st === "error");
    $("pause-active").hidden = st !== "paused";
    $("pause-choose").hidden = st === "paused";
    clearInterval(tick);
    if (st === "paused") {
      const upd = () => { $("pause-text").textContent = "Riprende tra " + remaining(S.paused_until - Date.now()); };
      upd();
      tick = setInterval(upd, 15000);
    }
    $("adblock").checked = !!S.adblock;
    if (!$("view-list").hidden) renderTab();
  }

  async function loadTor() {
    const sel = $("tor-cc"), msg = $("tor-msg");
    msg.className = "msg"; msg.textContent = "Leggo i paesi disponibili…";
    try {
      const t = await invoke("tor_info");
      const cs = Object.entries(t.countries || {}).sort((a, b) => countryName(a[0]).localeCompare(countryName(b[0]), "it"));
      sel.length = 1;
      for (const [cc, n] of cs) { const o = document.createElement("option"); o.value = cc; o.textContent = `${flag(cc)} ${countryName(cc)} (${n} nodi)`; sel.appendChild(o); }
      sel.value = t.exit || "";
      msg.textContent = cs.length ? "" : "Elenco dei paesi non disponibile ora: puoi comunque scegliere Automatico.";
    } catch (e) {
      msg.className = "msg bad"; msg.textContent = String(e);
    }
  }

  function renderTab() {
    document.querySelectorAll(".tab").forEach((t) => t.classList.toggle("sel", t.dataset.tab === tab));
    $("server-list").hidden = tab !== "mine";
    $("free-list").hidden = tab !== "free";
    $("cloud-list").hidden = tab !== "cloud";
    $("search").hidden = tab === "cloud";
    if (tab === "mine") renderList();
    else if (tab === "free") renderFree();
    else renderCloud();
  }

  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };

  // ---------- server gratuiti (VPN Gate) ----------
  async function loadGates(force) {
    gatesErr = ""; if (force) gates = null; renderFree();
    try { gates = await invoke("gate_list", { force: !!force }); } catch (e) { gatesErr = String(e); gates = []; }
    renderFree();
  }

  function renderFree() {
    const box = $("free-list"); box.textContent = "";
    box.appendChild(el("div", "info", "Server gratuiti offerti da volontari di tutto il mondo (rete VPN Gate, Università di Tsukuba). Sono gratis e cambiano spesso: se uno non risponde Varco ne prova da solo un altro dello stesso paese. Vanno bene per navigare e per vedere i prezzi da un altro paese; per lo streaming conviene un server a ore."));
    if (gates === null) { box.appendChild(el("div", "empty", "Carico l'elenco…")); return; }
    if (gatesErr) { box.appendChild(el("div", "msg bad", gatesErr)); }
    const q = $("search").value.trim().toLowerCase();
    const by = new Map();
    for (const g of gates) { if (!by.has(g.country)) by.set(g.country, []); by.get(g.country).push(g); }
    const ccs = [...by.keys()].filter((cc) => !q || `${countryName(cc)} ${cc}`.toLowerCase().includes(q))
      .sort((a, b) => countryName(a).localeCompare(countryName(b), "it"));
    if (!ccs.length && !gatesErr) box.appendChild(el("div", "empty", q ? "Nessun paese trovato." : "Nessun server disponibile ora."));
    for (const cc of ccs) {
      const list = by.get(cc);
      const h = el("div", "srv"); h.tabIndex = 0;
      const n = el("span", "n"); n.append(el("b", null, `${flag(cc)}  ${countryName(cc)}`), el("small", null, `${list.length} server · tocca per il più veloce`));
      const more = el("button", "del", openCc === cc ? "▴" : "▾"); more.title = "Mostra tutti";
      more.addEventListener("click", (e) => { e.stopPropagation(); openCc = openCc === cc ? null : cc; renderFree(); });
      h.append(n, more);
      const go = (ip) => { invoke("gate_connect", { ip }); show("main"); };
      h.addEventListener("click", () => go(list[0].ip));
      h.addEventListener("keydown", (e) => { if (e.key === "Enter") go(list[0].ip); });
      box.appendChild(h);
      if (openCc === cc) {
        for (const g of list.slice(0, 15)) {
          const r = el("div", "srv"); r.style.marginLeft = "18px"; r.tabIndex = 0;
          const t = el("span", "n"); t.append(el("b", null, g.host), el("small", null, `${Math.round(g.mbps)} Mbit/s · ${g.ping} ms · ${g.sessions} utenti`));
          r.append(t);
          r.addEventListener("click", () => go(g.ip));
          box.appendChild(r);
        }
      }
    }
    const rf = el("button", "btn small ghost", "Aggiorna elenco"); rf.style.marginTop = "10px";
    rf.addEventListener("click", () => loadGates(true));
    box.appendChild(rf);
  }

  // ---------- server a ore (Vultr) ----------
  const cents = (usd) => (usd * 100).toLocaleString("it-IT", { maximumFractionDigits: 2, minimumFractionDigits: 1 });

  async function loadRegions() {
    regionsErr = ""; regions = null; renderCloud();
    try {
      regions = await invoke("cloud_regions");
      orphans = await invoke("cloud_orphans").catch(() => []);
    } catch (e) { regionsErr = String(e); regions = []; }
    renderCloud();
  }

  function renderCloud() {
    const box = $("cloud-list"); box.textContent = "";
    const intro = el("div", "info");
    intro.innerHTML = "Un <b>server tutto tuo</b> nella città che scegli, creato da Varco presso Vultr e <b>cancellato da solo quando ti scolleghi</b>. " +
      "Paghi a Vultr solo il tempo in cui è acceso: circa <b>0,7 centesimi di dollaro l'ora</b> (2 ore di film ≈ 1,5 centesimi). Nessun abbonamento, nessun costo da Varco. " +
      "Funziona anche in Italia (Milano). L'indirizzo è da data center: la maggior parte dei siti funziona, alcuni servizi di streaming possono riconoscerlo.";
    box.appendChild(intro);
    if (!S.has_vultr_key) {
      const steps = el("div", "info");
      steps.innerHTML = "<b>Una sola volta:</b> 1) crea un account gratuito su Vultr e aggiungi un metodo di pagamento; 2) in Vultr apri Account → API, attiva l'API e consenti l'accesso da tutti gli indirizzi IPv4; 3) copia la chiave e incollala qui.";
      const l1 = el("button", "btn small ghost", "Apri Vultr"); l1.addEventListener("click", () => invoke("open_link", { which: "vultr" }));
      const l2 = el("button", "btn small ghost", "Apri la pagina API"); l2.addEventListener("click", () => invoke("open_link", { which: "vultr-api" }));
      const row = el("div", "row gap"); row.append(l1, l2);
      const key = el("input"); key.type = "password"; key.placeholder = "Chiave API di Vultr"; key.style.width = "100%"; key.style.marginTop = "10px"; key.autocomplete = "off";
      const msg = el("div", "msg");
      const save = el("button", "btn wide", "Salva chiave"); save.style.marginTop = "8px";
      save.addEventListener("click", async () => {
        msg.className = "msg"; msg.textContent = "Controllo la chiave…";
        try { regions = await invoke("set_vultr_key", { key: key.value }); msg.textContent = ""; renderCloud(); }
        catch (e) { msg.className = "msg bad"; msg.textContent = String(e); }
      });
      box.append(steps, row, key, save, msg);
      return;
    }
    if (regions === null) { box.appendChild(el("div", "empty", "Carico le città…")); return; }
    if (regionsErr) box.appendChild(el("div", "msg bad", regionsErr));
    for (const [id, label] of orphans) {
      const w = el("div", "notice error");
      w.append(el("div", null, `Un server a ore (${label}) è ancora acceso e costa: cancellalo.`));
      const b = el("button", "btn small", "Cancella ora");
      b.addEventListener("click", async () => { b.disabled = true; try { await invoke("cloud_delete", { id }); orphans = orphans.filter((o) => o[0] !== id); } catch (e) { w.append(el("div", null, String(e))); } renderCloud(); });
      w.append(b); box.appendChild(w);
    }
    const sorted = [...regions].sort((a, b) => (a.country === "IT" ? "0" : "1").concat(countryName(a.country), a.city).localeCompare((b.country === "IT" ? "0" : "1").concat(countryName(b.country), b.city), "it"));
    for (const r of sorted) {
      const b = el("div", "srv"); b.tabIndex = 0;
      const n = el("span", "n"); n.append(el("b", null, `${flag(r.country)}  ${r.city}`), el("small", null, countryName(r.country)));
      const c = el("span", "meta cost", armed === r.id ? `Crea: ${cents(r.hourly)} ¢/ora` : `${cents(r.hourly)} ¢/ora`);
      if (armed === r.id) { c.style.color = "var(--accent)"; c.style.fontWeight = "600"; }
      b.append(n, c);
      const pick = () => {
        if (armed !== r.id) { armed = r.id; renderCloud(); setTimeout(() => { if (armed === r.id) { armed = null; if (tab === "cloud") renderCloud(); } }, 5000); return; }
        armed = null; invoke("start_cloud", { region: r.id }); show("main");
      };
      b.addEventListener("click", pick);
      b.addEventListener("keydown", (e) => { if (e.key === "Enter") pick(); });
      box.appendChild(b);
    }
    box.appendChild(el("div", "info", "Tocca una città, poi tocca di nuovo per confermare. Il costo indicato è quello di Vultr (fatturato a ore, prezzi in dollari)."));
    const rm = el("button", "btn small ghost", "Rimuovi la chiave Vultr");
    rm.addEventListener("click", async () => { await invoke("set_vultr_key", { key: "" }); regions = null; renderCloud(); });
    box.appendChild(rm);
  }

  function renderList() {
    const q = $("search").value.trim().toLowerCase();
    const box = $("server-list");
    box.textContent = "";
    if (!S.servers.length) {
      const e = document.createElement("div"); e.className = "empty"; e.textContent = "Nessun server tuo. Clicca + per aggiungerne uno, oppure scegli tra i Gratuiti o A ore.";
      box.appendChild(e); return;
    }
    const groups = new Map();
    for (const s of S.servers) {
      const label = s.tor ? "Tor (anonimato)" : countryName(s.country);
      if (q && !`${s.name} ${s.city} ${label} ${s.country}`.toLowerCase().includes(q)) continue;
      const k = s.tor ? "~TOR" : (s.country || "ZZ");
      if (!groups.has(k)) groups.set(k, { label, items: [] });
      groups.get(k).items.push(s);
    }
    const order = (k) => (k === "~TOR" ? "0" : "1") + groups.get(k).label;
    for (const k of [...groups.keys()].sort((a, b) => order(a).localeCompare(order(b), "it"))) {
      const g = groups.get(k);
      const h = document.createElement("div"); h.className = "group"; h.textContent = `${k === "~TOR" ? "🧅" : flag(k)}  ${g.label}`;
      box.appendChild(h);
      for (const s of g.items) {
        const b = document.createElement("div");
        b.className = "srv" + (s.id === S.selected ? " sel" : "");
        b.tabIndex = 0;
        const n = document.createElement("span"); n.className = "n";
        const t = document.createElement("b"); t.textContent = s.name;
        const sm = document.createElement("small");
        sm.textContent = [s.source === "vpngate" ? "Gratuito" : s.source === "cloud" ? "A ore" : s.kind === "ovpn" ? "OpenVPN" : "", s.city || s.host,
          s.needs_auth && !s.user ? "⚠ servono nome utente e password" : ""].filter(Boolean).join(" · ");
        n.append(t, sm);
        const ren = document.createElement("button"); ren.className = "del"; ren.title = "Rinomina"; ren.textContent = "✎";
        ren.addEventListener("click", (e) => {
          e.stopPropagation();
          // modifica in riga: nome e paese
          n.textContent = "";
          const iName = document.createElement("input"); iName.type = "text"; iName.value = s.name; iName.style.width = "100%";
          const iCc = document.createElement("input"); iCc.type = "text"; iCc.value = s.country; iCc.maxLength = 2; iCc.placeholder = "IT"; iCc.style.width = "52px";
          const ok = document.createElement("button"); ok.className = "btn small"; ok.textContent = "Salva";
          const row = document.createElement("span"); row.className = "row gap"; row.style.marginTop = "6px"; row.append(iCc, ok);
          n.append(iName);
          const extra = [];
          let iUser = null, iPass = null;
          if (s.kind === "ovpn") {
            iUser = document.createElement("input"); iUser.type = "text"; iUser.placeholder = "Nome utente (se richiesto)"; iUser.value = s.user || ""; iUser.style.width = "100%"; iUser.autocomplete = "off";
            iPass = document.createElement("input"); iPass.type = "password"; iPass.placeholder = s.has_pass ? "Password salvata (scrivi per cambiarla)" : "Password"; iPass.style.width = "100%"; iPass.autocomplete = "off";
            n.append(iUser, iPass); extra.push(iUser, iPass);
          }
          n.append(row);
          [iName, iCc, ok, ...extra].forEach((x) => x.addEventListener("click", (ev) => ev.stopPropagation()));
          const save = async () => {
            if (iUser) await invoke("set_credentials", { id: s.id, user: iUser.value, pass: iPass.value ? iPass.value : null });
            invoke("rename_server", { id: s.id, name: iName.value, country: iCc.value.toUpperCase() });
          };
          ok.addEventListener("click", save);
          [iName, iCc, ...extra].forEach((x) => x.addEventListener("keydown", (ev) => { ev.stopPropagation(); if (ev.key === "Enter") save(); }));
          iName.focus();
        });
        const del = document.createElement("button"); del.className = "del"; del.title = "Elimina"; del.textContent = "✕";
        del.addEventListener("click", (e) => {
          e.stopPropagation();
          if (del.dataset.armed) return invoke("delete_server", { id: s.id });
          del.dataset.armed = "1"; del.textContent = "Elimina?"; del.style.color = "var(--err)";
          setTimeout(() => { if (del.isConnected) { delete del.dataset.armed; del.textContent = "✕"; del.style.color = ""; } }, 3000);
        });
        b.append(n, ren, del);
        const pick = () => { invoke("select_server", { id: s.id }); show("main"); };
        b.addEventListener("click", pick);
        b.addEventListener("keydown", (e) => { if (e.key === "Enter") pick(); });
        box.appendChild(b);
      }
    }
  }

  function show(v) {
    for (const id of ["main", "list", "add"]) $("view-" + id).hidden = id !== v;
    if (v === "list") {
      if (!S.servers.length && tab === "mine") tab = "free";
      if (tab === "free" && gates === null) loadGates(false);
      if (tab === "cloud" && S.has_vultr_key && regions === null) loadRegions();
      renderTab(); if (tab !== "cloud") $("search").focus(); }
    if (v === "add") { $("add-msg").textContent = ""; $("code").focus(); }
  }

  async function addText(text, name) {
    const msg = $("add-msg");
    try {
      const n = await invoke("add_server", { text, name: name || `Server ${S.servers.length + 1}` });
      $("code").value = "";
      if (/^\s*auth-user-pass\s*$/m.test(text) && !/<auth-user-pass>/i.test(text)) {
        msg.className = "msg ok"; msg.textContent = `Server "${n}" aggiunto. Questo server chiede nome utente e password: inseriscili con ✎ nell'elenco.`;
        tab = "mine"; setTimeout(() => show("list"), 1600);
      } else {
        msg.className = "msg ok"; msg.textContent = `Server "${n}" aggiunto.`;
        setTimeout(() => show("main"), 700);
      }
    } catch (e) {
      msg.className = "msg bad"; msg.textContent = String(e);
    }
  }

  async function readFile(f) {
    if (!f) return;
    if (f.size > 65536) { $("add-msg").className = "msg bad"; $("add-msg").textContent = "File troppo grande per un profilo VPN"; return; }
    addText(await f.text(), f.name.replace(/\.(conf|ovpn)$/i, ""));
  }

  // ---------- eventi ----------
  function wire() {
    $("power").addEventListener("click", () => {
      if (!current()) return show("list");
      document.body.dataset.state = "busy";
      invoke(S.status === "off" || S.status === "paused" ? "connect" : "disconnect");
    });
    $("location").addEventListener("click", () => show("list"));
    $("list-back").addEventListener("click", () => show("main"));
    $("list-add").addEventListener("click", () => show("add"));
    $("add-back").addEventListener("click", () => show("list"));
    $("add-go").addEventListener("click", () => addText($("code").value));
    $("search").addEventListener("input", () => renderTab());
    document.querySelectorAll(".tab").forEach((t) => t.addEventListener("click", () => {
      tab = t.dataset.tab;
      if (tab === "free" && gates === null) loadGates(false);
      if (tab === "cloud" && S.has_vultr_key && regions === null) loadRegions();
      renderTab();
    }));
    $("tor-go").addEventListener("click", async () => {
      const msg = $("tor-msg"); msg.className = "msg"; msg.textContent = "Cambio il paese di uscita…";
      $("tor-go").disabled = true;
      try { await invoke("set_tor_exit", { cc: $("tor-cc").value }); msg.className = "msg ok"; msg.textContent = "Fatto: controlla il nuovo indirizzo qui sopra."; }
      catch (e) { msg.className = "msg bad"; msg.textContent = String(e); }
      $("tor-go").disabled = false;
    });
    $("retry").addEventListener("click", () => invoke("connect"));
    $("err-off").addEventListener("click", () => invoke("disconnect"));
    $("resume").addEventListener("click", () => invoke("connect"));
    $("adblock").addEventListener("change", (e) => invoke("set_adblock", { on: e.target.checked }));
    $("engine-btn").addEventListener("click", (e) => invoke("open_link", { which: e.target.dataset.link }));
    $("verify").addEventListener("click", () => invoke("open_link", { which: "verify" }));
    document.querySelectorAll(".chip[data-min]").forEach((c) => c.addEventListener("click", () => invoke("pause", { minutes: Number(c.dataset.min) })));
    $("pause-custom-toggle").addEventListener("click", () => { $("pause-custom").hidden = !$("pause-custom").hidden; });
    $("pause-go").addEventListener("click", () => {
      const n = Math.min(999, Math.max(1, Math.round(Number($("pause-num").value) || 0)));
      invoke("pause", { minutes: n * Number($("pause-unit").value) });
    });
    $("file").addEventListener("change", (e) => { readFile(e.target.files[0]); e.target.value = ""; });
    const drop = $("drop");
    drop.addEventListener("dragover", (e) => { e.preventDefault(); drop.classList.add("over"); });
    drop.addEventListener("dragleave", () => drop.classList.remove("over"));
    drop.addEventListener("drop", (e) => { e.preventDefault(); drop.classList.remove("over"); readFile(e.dataTransfer.files[0]); });
    window.addEventListener("focus", () => invoke("refresh_ip"));
  }

  async function init() {
    wire();
    S = await invoke("get_state");
    render();
    await T.event.listen("state", (e) => { S = e.payload; render(); });
  }
  init();
})();
