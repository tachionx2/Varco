// Converte le liste EasyList / EasyPrivacy (solo regole di dominio, le più sicure)
// in un ruleset declarativeNetRequest compatto per Chrome, Edge e Firefox.
// Uso: node tools/build-rules.mjs
import { readFileSync, writeFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const sources = ["vendor/easylist_adservers.txt", "vendor/ep_general.txt"];

// Domini che non vanno MAI bloccati: servono al funzionamento di siti comuni.
const NEVER_BLOCK = new Set([
  "google.com", "youtube.com", "googlevideo.com", "ytimg.com", "gstatic.com",
  "googleapis.com", "apple.com", "microsoft.com", "facebook.com", "fbcdn.net",
  "rai.it", "raiplay.it", "mediaset.it", "mediasetinfinity.it", "cloudflare.com",
  "akamaihd.net", "amazonaws.com", "cloudfront.net", "ipinfo.io", "api.country.is", "ipify.org",
]);

const ALL = /^\|\|([a-z0-9][a-z0-9.-]*\.[a-z]{2,})\^(\$(document|third-party))?$/;

const blockAll = new Set();
const blockThird = new Set();
for (const s of sources) {
  const p = join(root, s);
  if (!existsSync(p)) throw new Error(`Manca ${s}: scarica prima le liste (vedi README)`);
  for (const raw of readFileSync(p, "utf8").split(/\r?\n/)) {
    const m = ALL.exec(raw.trim());
    if (!m) continue;
    const d = m[1].replace(/\.$/, "");
    if (NEVER_BLOCK.has(d)) continue;
    (m[3] === "third-party" ? blockThird : blockAll).add(d);
  }
}

// Reti pubblicitarie principali che EasyList blocca con regole più generali (non di solo dominio).
for (const d of ["googlesyndication.com", "googleadservices.com", "adservice.google.com", "criteo.com", "criteo.net",
  "2mdn.net", "google-analytics.com", "adform.net", "yieldmo.com", "media.net"]) blockAll.add(d);
for (const d of ["taboola.com", "outbrain.com"]) blockThird.add(d);

// requestDomains copre già i sottodomini: tolgo i figli di domini già presenti.
function prune(set) {
  return [...set].filter((d) => {
    const parts = d.split(".");
    for (let i = 1; i < parts.length - 1; i++) if (set.has(parts.slice(i).join("."))) return false;
    return true;
  }).sort();
}
const all = prune(blockAll);
const third = prune(new Set([...blockThird].filter((d) => !blockAll.has(d))));

const rules = [];
let id = 1;
const CHUNK = 2000;
for (let i = 0; i < all.length; i += CHUNK)
  rules.push({ id: id++, priority: 1, action: { type: "block" }, condition: { requestDomains: all.slice(i, i + CHUNK) } });
for (let i = 0; i < third.length; i += CHUNK)
  rules.push({ id: id++, priority: 1, action: { type: "block" }, condition: { requestDomains: third.slice(i, i + CHUNK), domainType: "thirdParty" } });

// Endpoint pubblicitari di YouTube (stesso dominio dei video, quindi regole per URL).
for (const f of ["||youtube.com/pagead/", "||youtube.com/api/stats/ads", "||youtube.com/ptracking",
  "||youtube.com/get_midroll_", "||youtube.com/pcs/activeview", "||googlevideo.com/initplayback?*&oad="]) {
  rules.push({ id: id++, priority: 1, action: { type: "block" }, condition: { urlFilter: f } });
}

writeFileSync(join(root, "extension/src/rules/ads.json"), JSON.stringify(rules));
console.log(`ads.json: ${rules.length} regole, ${all.length + third.length} domini`);
