// Crea le versioni pronte da caricare: dist/chrome (Chrome + Edge) e dist/firefox, più gli zip.
// Uso: node extension/build.mjs
import { cpSync, rmSync, mkdirSync, writeFileSync, readFileSync, existsSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const src = join(here, "src");
const dist = join(here, "dist");
const pkg = JSON.parse(readFileSync(join(here, "version.json"), "utf8"));

if (!existsSync(join(src, "rules/ads.json"))) throw new Error("Manca rules/ads.json: esegui prima node tools/build-rules.mjs");

const base = {
  manifest_version: 3,
  name: "Varco VPN",
  short_name: "Varco",
  version: pkg.version,
  description: "VPN per il browser con i tuoi server, Tor e blocco della pubblicità (anche su YouTube).",
  icons: { 48: "icons/app-48.png", 96: "icons/app-96.png", 128: "icons/app-128.png" },
  action: { default_popup: "popup.html", default_title: "Varco", default_icon: { 16: "icons/off-16.png", 32: "icons/off-32.png" } },
  options_ui: { page: "options.html", open_in_tab: true },
  permissions: ["proxy", "storage", "alarms", "declarativeNetRequest", "scripting", "tabs", "privacy", "webRequest"],
  host_permissions: ["<all_urls>"],
  declarative_net_request: { rule_resources: [{ id: "ads", enabled: true, path: "rules/ads.json" }] },
};

const targets = {
  chrome: Object.assign({}, base, {
    minimum_chrome_version: "111",
    permissions: [...base.permissions, "webRequestAuthProvider"],
    background: { service_worker: "background.js" },
  }),
  firefox: Object.assign({}, base, {
    background: { scripts: ["lib/core.js", "background.js"] },
    browser_specific_settings: { gecko: { id: "varco@nanophab.com", strict_min_version: "140.0", data_collection_permissions: { required: ["none"] } }, gecko_android: { strict_min_version: "142.0" } },
  }),
};

rmSync(dist, { recursive: true, force: true });
for (const [name, manifest] of Object.entries(targets)) {
  const out = join(dist, name);
  mkdirSync(out, { recursive: true });
  cpSync(src, out, { recursive: true });
  writeFileSync(join(out, "manifest.json"), JSON.stringify(manifest, null, 2));
  try {
    execFileSync("zip", ["-qr", join(dist, `varco-${name}-${pkg.version}.zip`), "."], { cwd: out });
  } catch (e) {
    console.warn("zip non disponibile, salto l'archivio", e.message);
  }
  console.log(`dist/${name} pronto`);
}
