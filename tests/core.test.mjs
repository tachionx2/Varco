// Test delle funzioni pure: node --test tests/
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const code = readFileSync(new URL("../extension/src/lib/core.js", import.meta.url), "utf8");
const ctx = { TextEncoder, TextDecoder, btoa, atob, Intl, Date, Math, JSON };
ctx.globalThis = ctx;
vm.runInNewContext(code, ctx);
const V = ctx.Varco;

test("siteOf", () => {
  assert.equal(V.siteOf("www.m.youtube.com"), "youtube.com");
  assert.equal(V.siteOf("news.bbc.co.uk"), "bbc.co.uk");
  assert.equal(V.siteOf("raiplay.it"), "raiplay.it");
  assert.equal(V.siteOf("192.168.1.10"), "192.168.1.10");
  assert.equal(V.siteOf("intranet"), "intranet");
});

test("cleanDomain", () => {
  assert.equal(V.cleanDomain("https://www.Sito.it/pagina?x=1"), "sito.it");
  assert.equal(V.cleanDomain("*.example.com:8443"), "example.com");
  assert.equal(V.cleanDomain("non valido!"), "");
});

test("shouldBypass", () => {
  const b = (h, l = []) => V.shouldBypass(h, l);
  for (const h of ["localhost", "intranet", "nas.local", "10.0.0.5", "192.168.1.1", "172.20.3.4", "[::1]", "printer.lan", "100.100.1.1"]) assert.ok(b(h), h);
  for (const h of ["google.com", "172.32.0.1", "8.8.8.8", "raiplay.it", "11.0.0.1"]) assert.ok(!b(h), h);
  assert.ok(b("online.banca.it", ["banca.it"]));
  assert.ok(!b("nonbanca.it", ["banca.it"]));
});

test("PAC: kill switch e bypass", () => {
  const pac = V.buildPac({ type: "https", host: "vpn.example.com", port: 443 }, ["banca.it"]);
  const sb = { isPlainHostName: () => false };
  vm.runInNewContext(pac, sb);
  assert.equal(sb.FindProxyForURL("https://x.com/", "x.com"), "HTTPS vpn.example.com:443");
  assert.equal(sb.FindProxyForURL("https://banca.it/", "www.banca.it"), "DIRECT");
  assert.equal(sb.FindProxyForURL("http://10.1.1.1/", "10.1.1.1"), "DIRECT");
  assert.ok(!pac.includes("; DIRECT"), "nessun ripiego in chiaro");
  const s5 = { }; vm.runInNewContext(V.buildPac({ type: "socks5", host: "127.0.0.1", port: 9150 }, []), s5);
  assert.equal(s5.FindProxyForURL("https://a.b/", "a.b"), "SOCKS5 127.0.0.1:9150");
});

test("codice di importazione andata e ritorno (anche caratteri speciali)", () => {
  const s = { name: "Milano 1", country: "IT", city: "Milano", type: "https", host: "1-2-3-4.sslip.io", port: 443, user: "u", pass: "pà$s:w/+=" };
  const code = V.makeImportCode(s);
  assert.match(code, /^varco1:[A-Za-z0-9_-]+$/);
  const { servers, errors } = V.parseImportCodes("testo prima " + code + "\n" + code);
  assert.equal(errors.length, 0);
  assert.equal(servers.length, 2);
  assert.equal(servers[0].pass, s.pass);
  assert.equal(servers[0].country, "IT");
  assert.ok(V.parseImportCodes("varco1:!!!").errors.length);
  assert.ok(V.parseImportCodes("ciao").errors.length);
});

test("validazione server", () => {
  assert.deepEqual([...V.validateServer({ type: "https", host: "a.b", port: 443 })], []);
  assert.ok(V.validateServer({ type: "ftp", host: "a.b", port: 443 }).length);
  assert.ok(V.validateServer({ type: "https", host: "a b", port: 443 }).length);
  assert.ok(V.validateServer({ type: "https", host: "a.b", port: 70000 }).length);
});

test("formattazione tempi e bandiere", () => {
  assert.equal(V.formatRemaining(90 * 60000), "1 h 30 min");
  assert.equal(V.formatRemaining(14.2 * 60000), "15 min");
  assert.equal(V.badgeRemaining(125 * 60000), "3h");
  assert.equal(V.flag("IT"), "🇮🇹");
  assert.equal(V.countryName("IT"), "Italia");
});

test("regole pubblicità valide", () => {
  const rules = JSON.parse(readFileSync(new URL("../extension/src/rules/ads.json", import.meta.url), "utf8"));
  const ids = new Set();
  for (const r of rules) {
    assert.ok(!ids.has(r.id)); ids.add(r.id);
    assert.equal(r.action.type, "block");
    const c = r.condition;
    assert.ok(c.requestDomains || c.urlFilter);
    if (c.requestDomains) for (const d of c.requestDomains) assert.match(d, /^[a-z0-9.-]+$/);
  }
  const all = rules.flatMap((r) => r.condition.requestDomains || []);
  for (const ad of ["g.doubleclick.net", "pagead2.googlesyndication.com", "adnxs.com"]) assert.ok(all.some((d) => ad === d || ad.endsWith("." + d)), ad);
  for (const safe of ["youtube.com", "google.com", "raiplay.it", "ipinfo.io"]) assert.ok(!all.includes(safe), safe);
  assert.ok(rules.length < 300, "poche regole statiche");
});
