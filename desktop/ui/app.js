/* Varco desktop — interfaccia */
(function () {
  "use strict";
  const T = window.__TAURI__;
  const invoke = (cmd, args) => T.core.invoke(cmd, args || {});
  const $ = (id) => document.getElementById(id);
  let S = null;
  let tick = null;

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
    if (p === "WINDOWS_NEEDS_WIREGUARD") {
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
        : [srv.city, countryName(srv.country)].filter(Boolean).join(" · ");
    } else {
      $("loc-flag").textContent = "＋";
      $("loc-name").textContent = "Aggiungi il tuo primo server";
      $("loc-sub").textContent = "Usa il profilo creato dallo script del server";
    }

    // indirizzo
    let ip = "";
    if (st === "paused") ip = "La VPN riprenderà da sola";
    else if (S.checking) ip = st === "off" ? "Controllo il tuo indirizzo…" : "Verifico la connessione…";
    else if (S.ip) ip = `${flag(S.ip.country)} ${[S.ip.city, countryName(S.ip.country)].filter(Boolean).join(", ")} · ${S.ip.ip}`;
    else if (st === "off") ip = "Il tuo indirizzo reale è visibile ai siti";
    $("ip-line").textContent = ip || "\u00a0";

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
    if (!$("view-list").hidden) renderList();
  }

  function renderList() {
    const q = $("search").value.trim().toLowerCase();
    const box = $("server-list");
    box.textContent = "";
    if (!S.servers.length) {
      const e = document.createElement("div"); e.className = "empty"; e.textContent = "Nessun server. Clicca + per aggiungerne uno.";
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
        const sm = document.createElement("small"); sm.textContent = s.city || s.host;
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
          n.append(iName, row);
          [iName, iCc, ok].forEach((x) => x.addEventListener("click", (ev) => ev.stopPropagation()));
          const save = () => invoke("rename_server", { id: s.id, name: iName.value, country: iCc.value.toUpperCase() });
          ok.addEventListener("click", save);
          [iName, iCc].forEach((x) => x.addEventListener("keydown", (ev) => { ev.stopPropagation(); if (ev.key === "Enter") save(); }));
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
    if (v === "list") { renderList(); $("search").focus(); }
    if (v === "add") { $("add-msg").textContent = ""; $("code").focus(); }
  }

  async function addText(text, name) {
    const msg = $("add-msg");
    try {
      const n = await invoke("add_server", { text, name: name || `Server ${S.servers.length + 1}` });
      msg.className = "msg ok"; msg.textContent = `Server "${n}" aggiunto.`;
      $("code").value = "";
      setTimeout(() => show("main"), 700);
    } catch (e) {
      msg.className = "msg bad"; msg.textContent = String(e);
    }
  }

  async function readFile(f) {
    if (!f) return;
    if (f.size > 65536) { $("add-msg").className = "msg bad"; $("add-msg").textContent = "File troppo grande per un profilo WireGuard"; return; }
    addText(await f.text(), f.name.replace(/\.conf$/i, ""));
  }

  // ---------- eventi ----------
  function wire() {
    $("power").addEventListener("click", () => {
      if (!current()) return show("add");
      document.body.dataset.state = "busy";
      invoke(S.status === "off" || S.status === "paused" ? "connect" : "disconnect");
    });
    $("location").addEventListener("click", () => show(S.servers.length ? "list" : "add"));
    $("list-back").addEventListener("click", () => show("main"));
    $("list-add").addEventListener("click", () => show("add"));
    $("add-back").addEventListener("click", () => show(S.servers.length ? "list" : "main"));
    $("add-go").addEventListener("click", () => addText($("code").value));
    $("search").addEventListener("input", renderList);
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
