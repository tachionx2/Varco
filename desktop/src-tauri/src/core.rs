//! Dati e regole comuni: server, impostazioni salvate, costruzione del profilo WireGuard.

use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

/// DNS gratuiti di AdGuard: bloccano pubblicità e tracciamento.
pub const ADBLOCK_DNS: &str = "94.140.14.14, 94.140.15.15";
pub const DEFAULT_DNS: &str = "1.1.1.1, 9.9.9.9";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Default)]
#[serde(default)]
pub struct Server {
    pub id: String,
    pub name: String,
    pub country: String,
    pub city: String,
    pub config: String,
    /// Profilo "Tor sopra la VPN" creato da install.sh
    pub tor: bool,
    /// "wg" (WireGuard) oppure "ovpn" (OpenVPN)
    pub kind: String,
    /// Solo OpenVPN, facoltativi
    pub user: String,
    pub pass: String,
    /// "vpngate" (gratuiti), "cloud" (a ore) oppure vuoto
    pub source: String,
    /// id del server a ore presso Vultr
    pub cloud_id: String,
}

impl Server {
    pub fn is_ovpn(&self) -> bool { self.kind == "ovpn" }
    pub fn needs_auth(&self) -> bool { self.is_ovpn() && crate::ovpn::needs_auth(&self.config) }
    /// Indirizzo del pannello del proprio server dentro il tunnel (es. 10.67.67.2 -> 10.67.67.1)
    pub fn panel_gateway(&self) -> Option<String> {
        self.config.lines().find(|l| key_of(l).as_deref() == Some("address")).and_then(|l| {
            let v = l.split_once('=')?.1.trim();
            let ip = v.split([',', '/']).next()?.trim();
            let p: Vec<&str> = ip.split('.').collect();
            (p.len() == 4).then(|| format!("{}.{}.{}.1", p[0], p[1], p[2]))
        })
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub servers: Vec<Server>,
    pub selected: Option<String>,
    pub adblock: bool,
    pub want_connected: bool,
    pub paused_until: u64, // millisecondi epoch, 0 = nessuna pausa
    /// chiave API Vultr per i "server a ore" (facoltativa)
    pub vultr_key: String,
    /// server a ore appena chiesto a Vultr e non ancora in elenco: se Varco si chiude a metà, al prossimo avvio lo cancella
    pub pending_cloud: String,
}

impl Default for Settings {
    fn default() -> Self {
        Settings { servers: vec![], selected: None, adblock: true, want_connected: false, paused_until: 0, vultr_key: String::new(), pending_cloud: String::new() }
    }
}

impl Settings {
    pub fn load(path: &Path) -> Settings {
        std::fs::read_to_string(path).ok().and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default()
    }

    pub fn save(&self, path: &Path) -> std::io::Result<()> {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        let tmp = path.with_extension("tmp");
        std::fs::write(&tmp, serde_json::to_vec_pretty(self).unwrap())?;
        restrict(&tmp);
        std::fs::rename(&tmp, path)
    }

    pub fn selected_server(&self) -> Option<&Server> {
        self.servers.iter().find(|s| Some(&s.id) == self.selected.as_ref()).or_else(|| self.servers.first())
    }

    /// Aggiunge o aggiorna (stesso profilo = stesso server). Restituisce quanti sono nuovi.
    pub fn upsert(&mut self, list: Vec<Server>) -> usize {
        let mut added = 0;
        for s in list {
            if let Some(old) = self.servers.iter_mut().find(|x| x.config.trim() == s.config.trim()) {
                let id = old.id.clone();
                *old = Server { id, ..s };
            } else {
                self.servers.push(s);
                added += 1;
            }
        }
        if self.selected.as_ref().map_or(true, |id| !self.servers.iter().any(|s| &s.id == id)) {
            self.selected = self.servers.first().map(|s| s.id.clone());
        }
        added
    }
}

#[cfg(unix)]
fn restrict(p: &Path) {
    use std::os::unix::fs::PermissionsExt;
    let _ = std::fs::set_permissions(p, std::fs::Permissions::from_mode(0o600));
}
#[cfg(not(unix))]
fn restrict(_p: &Path) {}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn new_id() -> String {
    format!("s{:x}{:04x}", now_ms(), std::process::id() as u16 ^ (now_ms() as u16).rotate_left(7))
}

/// Legge un profilo WireGuard. Riconosce la riga "# Varco: {...}" di install.sh (nome, paese, città).
pub fn parse_server(text: &str, fallback_name: &str) -> Result<Server, String> {
    let clean = text.replace("\r\n", "\n").trim().to_string();
    if crate::ovpn::is_openvpn(&clean) {
        if clean.len() > 64_000 { return Err("Profilo OpenVPN troppo grande".into()); }
        return Ok(Server { id: new_id(), name: fallback_name.chars().take(60).collect(), config: clean, kind: "ovpn".into(), ..Default::default() });
    }
    let lower = clean.to_lowercase();
    if !lower.contains("[interface]") || !lower.contains("[peer]") {
        return Err("Non è un profilo valido: serve un profilo WireGuard (.conf) o OpenVPN (.ovpn).".into());
    }
    let has = |k: &str| clean.lines().any(|l| key_of(l).as_deref() == Some(k));
    for k in ["privatekey", "address", "publickey", "endpoint", "allowedips"] {
        if !has(k) {
            return Err(format!("Profilo WireGuard incompleto: manca \"{}\".", k));
        }
    }
    let (mut name, mut country, mut city, mut tor) = (fallback_name.to_string(), String::new(), String::new(), false);
    for l in clean.lines() {
        if let Some(rest) = l.trim().strip_prefix("#").map(str::trim).and_then(|r| r.strip_prefix("Varco:")) {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(rest.trim()) {
                if let Some(n) = v["n"].as_str().filter(|s| !s.trim().is_empty()) { name = n.trim().to_string(); }
                if let Some(c) = v["c"].as_str() {
                    let c = c.to_uppercase();
                    if c.len() == 2 && c.chars().all(|x| x.is_ascii_uppercase()) { country = c; }
                }
                if let Some(c) = v["ci"].as_str() { city = c.trim().to_string(); }
                tor = v["tor"].as_bool().unwrap_or(false);
            }
        }
    }
    Ok(Server { id: new_id(), name: name.chars().take(60).collect(), country, city: city.chars().take(60).collect(), config: clean, tor, kind: "wg".into(), ..Default::default() })
}

pub fn key_of(line: &str) -> Option<String> {
    let l = line.trim();
    if l.starts_with('#') || l.starts_with('[') { return None; }
    l.split_once('=').map(|(k, _)| k.trim().to_lowercase())
}

/// Chiavi che eseguono comandi o cambiano il comportamento in modo pericoloso: mai accettate.
const FORBIDDEN: [&str; 7] = ["preup", "postup", "predown", "postdown", "saveconfig", "table", "fwmark"];

/// Profilo pronto per il motore: DNS scelto da Varco, nessun comando esterno, solo righe WireGuard.
pub fn build_config(server: &Server, adblock: bool) -> String {
    let original_dns = server.config.lines()
        .find(|l| key_of(l).as_deref() == Some("dns"))
        .and_then(|l| l.split_once('=').map(|(_, v)| v.trim().to_string()))
        .filter(|v| !v.is_empty());
    // Il DNS anti-pubblicità vale quando tutto il traffico passa dalla VPN. Con le VPN "parziali"
    // (lavoro, università: solo la rete interna) resta il loro DNS, che serve per i nomi interni.
    let full = is_full_tunnel(&server.config);
    let dns = if adblock && full { Some(ADBLOCK_DNS.to_string()) }
        else if full { Some(original_dns.unwrap_or_else(|| DEFAULT_DNS.into())) }
        else { original_dns };
    let mut out = String::new();
    let mut in_iface = false;
    for raw in server.config.lines() {
        let l = raw.trim();
        if l.is_empty() || l.starts_with('#') { continue; }
        if l.starts_with('[') {
            in_iface = l.eq_ignore_ascii_case("[interface]");
            out.push_str(l);
            out.push('\n');
            if in_iface { if let Some(d) = &dns { out.push_str(&format!("DNS = {}\n", d)); } }
            continue;
        }
        match key_of(l) {
            Some(k) if FORBIDDEN.contains(&k.as_str()) => continue,
            Some(k) if in_iface && k == "dns" => continue,
            _ => {}
        }
        out.push_str(l);
        out.push('\n');
    }
    out
}

pub fn endpoint_host(cfg: &str) -> Option<String> {
    if crate::ovpn::is_openvpn(cfg) { return crate::ovpn::remote_host(cfg); }
    cfg.lines().find(|l| key_of(l).as_deref() == Some("endpoint")).and_then(|l| {
        let v = l.split_once('=')?.1.trim();
        let host = v.rsplit_once(':')?.0.trim_matches(|c| c == '[' || c == ']');
        Some(host.to_string())
    })
}

/// Tutto il traffico passa dal tunnel (AllowedIPs comprende 0.0.0.0/0, ::/0 o le due metà /1).
pub fn is_full_tunnel(config: &str) -> bool {
    config.lines().filter(|l| key_of(l).as_deref() == Some("allowedips"))
        .flat_map(|l| l.split_once('=').map(|x| x.1).unwrap_or("").split(',').map(|v| v.trim().to_string()).collect::<Vec<_>>())
        .any(|v| v == "0.0.0.0/0" || v == "::/0" || v == "0.0.0.0/1" || v == "128.0.0.0/1")
}

pub fn data_file(dir: &Path) -> PathBuf { dir.join("varco.json") }

#[cfg(test)]
mod tests {
    use super::*;

    const CONF: &str = "# Varco: {\"n\":\"Milano 1\",\"c\":\"it\",\"ci\":\"Milano\"}\n[Interface]\nPrivateKey = aaa=\nAddress = 10.66.66.2/32\nDNS = 1.1.1.1\nPostUp = rm -rf /\n\n[Peer]\nPublicKey = bbb=\nEndpoint = 1.2.3.4:51820\nAllowedIPs = 0.0.0.0/0, ::/0\n";

    #[test]
    fn legge_nome_paese_citta() {
        let s = parse_server(CONF, "x").unwrap();
        assert_eq!((s.name.as_str(), s.country.as_str(), s.city.as_str()), ("Milano 1", "IT", "Milano"));
        assert_eq!(endpoint_host(&s.config).as_deref(), Some("1.2.3.4"));
    }

    #[test]
    fn rifiuta_testo_non_valido() {
        assert!(parse_server("ciao", "x").is_err());
        assert!(parse_server("[Interface]\nAddress = 1\n[Peer]\nPublicKey = a", "x").is_err());
    }

    #[test]
    fn profilo_sicuro_e_dns_corretto() {
        let s = parse_server(CONF, "x").unwrap();
        let on = build_config(&s, true);
        assert!(!on.to_lowercase().contains("postup"), "comandi esterni rimossi");
        assert!(on.contains(&format!("DNS = {}", ADBLOCK_DNS)));
        assert_eq!(on.matches("DNS =").count(), 1);
        assert!(!on.contains('#'));
        let off = build_config(&s, false);
        assert!(off.contains("DNS = 1.1.1.1\n"));
        // VPN parziale (lavoro/università): resta il suo DNS anche con il blocco pubblicità acceso
        let mut w = s.clone();
        w.config = CONF.replace("0.0.0.0/0, ::/0", "10.20.0.0/16").replace("DNS = 1.1.1.1", "DNS = 10.20.0.53");
        assert!(build_config(&w, true).contains("DNS = 10.20.0.53\n"));
        w.config = w.config.replace("DNS = 10.20.0.53\n", "");
        assert!(!build_config(&w, true).contains("DNS ="));
    }

    #[test]
    fn upsert_non_duplica() {
        let mut st = Settings::default();
        let a = parse_server(CONF, "x").unwrap();
        assert_eq!(st.upsert(vec![a.clone()]), 1);
        assert_eq!(st.upsert(vec![parse_server(CONF, "y").unwrap()]), 0);
        assert_eq!(st.servers.len(), 1);
        assert_eq!(st.selected.as_deref(), Some(a.id.as_str()));
    }

    #[test]
    fn profilo_tor() {
        let c = CONF.replace("{\"n\":\"Milano 1\",\"c\":\"it\",\"ci\":\"Milano\"}", "{\"n\":\"Milano · Tor\",\"c\":\"DE\",\"ci\":\"Uscita Tor: DE\",\"tor\":true}");
        let s = parse_server(&c, "x").unwrap();
        assert!(s.tor);
        assert_eq!(s.country, "DE");
        assert!(!parse_server(CONF, "x").unwrap().tor);
    }

    #[test]
    fn ipv6_endpoint() {
        let c = CONF.replace("1.2.3.4:51820", "[2001:db8::1]:51820");
        assert_eq!(endpoint_host(&c).as_deref(), Some("2001:db8::1"));
    }
}
