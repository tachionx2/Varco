/* Varco — funzioni pure condivise (background, popup, opzioni, test). Nessuna dipendenza. */
(function (g) {
  "use strict";

  const DEFAULTS = Object.freeze({
    servers: [],
    selectedId: null,
    connected: false,
    pausedUntil: 0,
    adblock: true,
    youtube: true,
    webrtc: true,
    adAllow: [],    // siti dove la pubblicità è permessa (whitelist ad-block)
    vpnBypass: [],  // siti che NON passano dalla VPN
  });

  const TYPES = ["https", "http", "socks5"];

  // Suffissi pubblici a due livelli più comuni (per riconoscere "bbc.co.uk" come un sito unico).
  const MULTI = new Set(("co.uk org.uk ac.uk gov.uk ltd.uk me.uk com.au net.au org.au edu.au co.jp ne.jp or.jp ac.jp " +
    "com.br com.mx com.ar co.nz co.in co.za com.tr com.cn com.hk com.sg com.tw co.kr co.il com.ua com.pl " +
    "com.es com.pt com.gr co.at or.at co.id com.my com.ph com.vn com.sa com.eg").split(" "));

  function isIp(h) {
    return /^\d{1,3}(\.\d{1,3}){3}$/.test(h) || h.includes(":");
  }

  /** "www.m.youtube.com" -> "youtube.com"; "news.bbc.co.uk" -> "bbc.co.uk"; IP invariato. */
  function siteOf(host) {
    if (!host) return "";
    host = String(host).toLowerCase().replace(/^\[|\]$/g, "").replace(/\.$/, "");
    if (isIp(host) || !host.includes(".")) return host;
    const p = host.split(".");
    const last2 = p.slice(-2).join(".");
    if (p.length >= 3 && MULTI.has(last2)) return p.slice(-3).join(".");
    return last2;
  }

  /** Normalizza un dominio digitato dall'utente ("https://www.Sito.it/x" -> "sito.it"). */
  function cleanDomain(input) {
    let s = String(input || "").trim().toLowerCase();
    if (!s) return "";
    s = s.replace(/^[a-z]+:\/\//, "").replace(/[/?#].*$/, "").replace(/:\d+$/, "").replace(/^\*\./, "").replace(/^www\./, "");
    if (!/^[a-z0-9.-]+$/.test(s) && !isIp(s)) return "";
    return s;
  }

  /**
   * Decide se un host deve andare DIRETTO (non tramite VPN).
   * ATTENZIONE: viene anche serializzata dentro lo script PAC di Chrome, quindi deve
   * restare autosufficiente (niente variabili esterne, solo JS ES5).
   */
  function shouldBypass(host, list) {
    host = String(host).toLowerCase();
    if (host.charAt(0) === "[") host = host.slice(1, -1);
    if (host.indexOf(".") === -1 && host.indexOf(":") === -1) return true; // nome locale (es. "intranet")
    if (host === "localhost" || /\.(localhost|local|lan|internal|intranet|home\.arpa)$/.test(host)) return true;
    if (/^(127\.|10\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)/.test(host)) return true;
    if (/^(::1$|f[cd][0-9a-f]{2}:|fe80:)/.test(host)) return true;
    for (var i = 0; i < list.length; i++) {
      var d = list[i];
      if (host === d || host.slice(-(d.length + 1)) === "." + d) return true;
    }
    return false;
  }

  function pacToken(s) {
    const hp = s.host.includes(":") && !s.host.startsWith("[") ? `[${s.host}]:${s.port}` : `${s.host}:${s.port}`;
    if (s.type === "https") return `HTTPS ${hp}`;
    if (s.type === "http") return `PROXY ${hp}`;
    return `SOCKS5 ${hp}`;
  }

  /**
   * Script PAC per Chrome/Edge. Nessun "DIRECT" di riserva: se il server cade,
   * la navigazione si ferma invece di uscire in chiaro (kill switch).
   */
  function buildPac(server, bypass) {
    return "var BYPASS = " + JSON.stringify(bypass || []) + ";\n" +
      "var shouldBypass = " + shouldBypass.toString() + ";\n" +
      "function FindProxyForURL(url, host) {\n" +
      "  if (shouldBypass(host, BYPASS)) return 'DIRECT';\n" +
      "  return " + JSON.stringify(pacToken(server)) + ";\n}";
  }

  function validateServer(s) {
    const errs = [];
    if (!s || typeof s !== "object") return ["Dati server mancanti"];
    if (!TYPES.includes(s.type)) errs.push("Tipo non valido (https, http o socks5)");
    if (!s.host || !/^[a-z0-9.:\-\[\]]+$/i.test(s.host)) errs.push("Indirizzo non valido");
    const port = Number(s.port);
    if (!Number.isInteger(port) || port < 1 || port > 65535) errs.push("Porta non valida");
    if (s.country && !/^[A-Z]{2}$/.test(s.country)) errs.push("Paese non valido (codice a 2 lettere, es. IT)");
    return errs;
  }

  function normalizeServer(s) {
    return {
      id: s.id || ("s" + Date.now().toString(36) + Math.random().toString(36).slice(2, 7)),
      name: String(s.name || s.host || "Server").trim().slice(0, 60),
      country: String(s.country || "").toUpperCase().slice(0, 2),
      city: String(s.city || "").trim().slice(0, 60),
      type: s.type,
      host: String(s.host).trim().toLowerCase(),
      port: Number(s.port),
      user: String(s.user || ""),
      pass: String(s.pass || ""),
      builtin: s.builtin || undefined,
    };
  }

  function b64urlEncode(str) {
    const bytes = new TextEncoder().encode(str);
    let bin = "";
    bytes.forEach((b) => (bin += String.fromCharCode(b)));
    return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  }
  function b64urlDecode(s) {
    s = s.replace(/-/g, "+").replace(/_/g, "/");
    while (s.length % 4) s += "=";
    const bin = atob(s);
    return new TextDecoder().decode(Uint8Array.from(bin, (c) => c.charCodeAt(0)));
  }

  /** Codice di collegamento stampato dallo script server: "varco1:<base64url(JSON)>". */
  function makeImportCode(s) {
    const o = { n: s.name, c: s.country, ci: s.city, t: s.type, h: s.host, p: s.port, u: s.user, pw: s.pass };
    return "varco1:" + b64urlEncode(JSON.stringify(o));
  }

  /** Accetta uno o più codici (uno per riga). Restituisce {servers, errors}. */
  function parseImportCodes(text) {
    const servers = [], errors = [];
    const codes = String(text || "").match(/varco1:[A-Za-z0-9_-]+/g) || [];
    if (!codes.length) return { servers, errors: ["Nessun codice Varco trovato. Deve iniziare con varco1:"] };
    for (const code of codes) {
      try {
        const o = JSON.parse(b64urlDecode(code.slice(7)));
        const s = { name: o.n, country: o.c, city: o.ci, type: o.t, host: o.h, port: o.p, user: o.u, pass: o.pw };
        const e = validateServer(s);
        if (e.length) errors.push(e.join(", "));
        else servers.push(normalizeServer(s));
      } catch (_) {
        errors.push("Codice danneggiato o incompleto");
      }
    }
    return { servers, errors };
  }

  function flag(cc) {
    if (!/^[A-Z]{2}$/.test(cc || "")) return "🌐";
    return String.fromCodePoint(...[...cc].map((c) => 0x1f1e6 + c.charCodeAt(0) - 65));
  }

  let _dn = null;
  function countryName(cc) {
    if (!/^[A-Z]{2}$/.test(cc || "")) return "Altro";
    try {
      _dn = _dn || new Intl.DisplayNames(["it"], { type: "region" });
      return _dn.of(cc) || cc;
    } catch (_) {
      return cc;
    }
  }

  function toggleIn(list, item) {
    const i = list.indexOf(item);
    return i === -1 ? [...list, item].sort() : list.filter((x) => x !== item);
  }

  function formatRemaining(ms) {
    const m = Math.max(0, Math.ceil(ms / 60000));
    if (m >= 60) {
      const h = Math.floor(m / 60), r = m % 60;
      return r ? `${h} h ${r} min` : `${h} h`;
    }
    return `${m} min`;
  }

  function badgeRemaining(ms) {
    const m = Math.max(1, Math.ceil(ms / 60000));
    return m >= 60 ? Math.ceil(m / 60) + "h" : m + "m";
  }

  g.Varco = {
    DEFAULTS, TYPES, siteOf, cleanDomain, shouldBypass, buildPac, pacToken, validateServer, normalizeServer,
    makeImportCode, parseImportCodes, flag, countryName, toggleIn, formatRemaining, badgeRemaining, isIp,
    b64urlEncode, b64urlDecode,
  };
})(typeof globalThis !== "undefined" ? globalThis : self);
