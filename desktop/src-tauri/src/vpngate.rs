//! Server gratuiti della rete VPN Gate (Università di Tsukuba, server di volontari).

use crate::core::Server;
use base64::Engine;
use serde::Serialize;
use std::path::Path;
use std::time::{Duration, SystemTime};

#[derive(Clone, Debug, Serialize)]
pub struct Gate {
    pub host: String,
    pub ip: String,
    pub score: u64,
    pub ping: u32,
    pub mbps: f64,
    pub country: String,
    pub sessions: u32,
    /// il profilo usa TCP (si può provare se risponde prima di collegarsi)
    pub tcp: bool,
    pub port: u16,
    #[serde(skip)]
    pub config: String,
}

impl Gate {
    pub fn to_server(&self) -> Server {
        Server {
            id: format!("vg-{}", self.ip),
            name: format!("{} · {}", self.country, self.host.trim_end_matches(".opengw.net")),
            country: self.country.clone(),
            city: "Gratuito (VPN Gate)".into(),
            config: self.config.clone(),
            kind: "ovpn".into(),
            // i server VPN Gate accettano qualunque utente: "vpn"/"vpn" è quello indicato dal progetto
            user: "vpn".into(),
            pass: "vpn".into(),
            source: "vpngate".into(),
            ..Default::default()
        }
    }
}

const URL: &str = "https://www.vpngate.net/api/iphone/";
const URL_PLAIN: &str = "http://www.vpngate.net/api/iphone/";

const POOL_HOURS: u64 = 6;

fn now_s() -> u64 { SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).map_or(0, |d| d.as_secs()) }

/// Elenco aggiornato. Il sito ne dà circa cento alla volta, ogni volta diversi: Varco li accumula
/// (quelli visti nelle ultime ore restano in elenco), così ci sono più paesi e più server per paese.
pub fn list(cache_dir: &Path, force: bool) -> Result<Vec<Gate>, String> {
    let f = cache_dir.join("vpngate-pool.csv");
    let fresh = std::fs::metadata(&f).and_then(|m| m.modified()).ok()
        .and_then(|t| SystemTime::now().duration_since(t).ok()).map_or(false, |d| d < Duration::from_secs(1800));
    let old = std::fs::read_to_string(&f).unwrap_or_default();
    if fresh && !force {
        let l = parse_pool(&old);
        if !l.is_empty() { return Ok(l); }
    }
    match download() {
        Ok(t) => {
            let merged = merge_pool(&old, &t, now_s());
            let _ = std::fs::create_dir_all(cache_dir);
            let _ = std::fs::write(&f, &merged);
            Ok(parse_pool(&merged))
        }
        Err(e) => {
            let l = parse_pool(&old);
            if l.is_empty() { Err(format!("Elenco VPN Gate non raggiungibile: {}", e)) } else { Ok(l) }
        }
    }
}

/// Riserva: righe "secondi<TAB>riga del sito", una per indirizzo; le nuove sostituiscono le vecchie.
pub fn merge_pool(old: &str, fresh_csv: &str, now: u64) -> String {
    let ip_of = |line: &str| line.split(',').nth(1).map(|s| s.trim().to_string());
    let mut seen = std::collections::HashSet::new();
    let mut out = String::new();
    for l in fresh_csv.lines().filter(|l| !l.is_empty() && !l.starts_with('*') && !l.starts_with('#')) {
        if let Some(ip) = ip_of(l) { if seen.insert(ip) { out.push_str(&format!("{}\t{}\n", now, l)); } }
    }
    for l in old.lines() {
        let Some((ts, line)) = l.split_once('\t') else { continue };
        let Ok(ts) = ts.parse::<u64>() else { continue };
        if now.saturating_sub(ts) > POOL_HOURS * 3600 { continue; }
        if let Some(ip) = ip_of(line) { if seen.insert(ip) { out.push_str(l); out.push('\n'); } }
    }
    out
}

fn parse_pool(pool: &str) -> Vec<Gate> {
    let csv: String = pool.lines().filter_map(|l| l.split_once('\t').map(|x| x.1)).collect::<Vec<_>>().join("\n");
    parse(&csv)
}

/// Toglie dall'elenco i server che di sicuro non rispondono (prova veloce, in parallelo, solo per i profili TCP;
/// quelli UDP non si possono provare così e restano). L'ordine resta quello dato.
pub fn alive(list: &[Gate]) -> Vec<Gate> {
    let handles: Vec<_> = list.iter().cloned().map(|g| std::thread::spawn(move || {
        let ok = !g.tcp || format!("{}:{}", g.ip, g.port).parse::<std::net::SocketAddr>().ok()
            .map_or(true, |a| std::net::TcpStream::connect_timeout(&a, Duration::from_millis(2500)).is_ok());
        (g, ok)
    })).collect();
    handles.into_iter().filter_map(|h| h.join().ok()).filter(|x| x.1).map(|x| x.0).collect()
}

fn download() -> Result<String, String> {
    let a = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(10)).timeout(Duration::from_secs(40)).user_agent("Varco").build();
    let get = |u: &str| -> Result<String, String> {
        let t = a.get(u).call().map_err(|e| e.to_string())?.into_string().map_err(|e| e.to_string())?;
        if !t.contains("*vpn_servers") { return Err("risposta inattesa".into()); }
        Ok(t)
    };
    // Il sito di VPN Gate rifiuta la cifratura moderna usata da Varco: in quel caso chiedo l'elenco, sempre
    // in https, al programma di sistema "curl" (presente in Windows 10/11 e macOS, quasi sempre su Linux).
    // Solo se manca anche quello uso l'indirizzo semplice: i profili dell'elenco passano comunque
    // dalle regole rigide di Varco, che lasciano solo direttive innocue.
    get(URL).or_else(|e| system_curl().ok_or(e)).or_else(|e| {
        eprintln!("vpngate: https non riuscito ({}), uso l'indirizzo semplice", e);
        get(URL_PLAIN).map_err(|_| e)
    })
}

fn system_curl() -> Option<String> {
    let mut cmd = std::process::Command::new(if cfg!(windows) { "curl.exe" } else { "curl" });
    cmd.args(["-fsS", "--max-time", "40", "-A", "Varco", URL])
        .stdin(std::process::Stdio::null()).stderr(std::process::Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // nessuna finestra nera
    }
    let out = cmd.output().ok()?;
    let t = String::from_utf8_lossy(&out.stdout).to_string();
    (out.status.success() && t.contains("*vpn_servers")).then_some(t)
}

pub fn parse(text: &str) -> Vec<Gate> {
    let b64 = base64::engine::general_purpose::STANDARD;
    let mut out: Vec<Gate> = text.lines().filter(|l| !l.is_empty() && !l.starts_with('*') && !l.starts_with('#')).filter_map(|l| {
        let p: Vec<&str> = l.split(',').collect();
        if p.len() < 15 { return None; }
        let cfg = String::from_utf8(b64.decode(p[14].trim()).ok()?).ok()?;
        if !crate::ovpn::is_openvpn(&cfg) { return None; }
        let cc = p[6].trim().to_uppercase();
        if cc.len() != 2 { return None; }
        Some(Gate {
            host: p[0].trim().into(), ip: p[1].trim().into(), score: p[2].trim().parse().unwrap_or(0),
            ping: p[3].trim().parse().unwrap_or(0), mbps: p[4].trim().parse::<f64>().unwrap_or(0.0) / 1e6,
            country: cc, sessions: p[7].trim().parse().unwrap_or(0),
            tcp: crate::ovpn::remote_endpoint(&cfg).map_or(false, |e| e.0),
            port: crate::ovpn::remote_endpoint(&cfg).map_or(1194, |e| e.1),
            config: cfg,
        })
    }).collect();
    out.sort_by(|a, b| b.score.cmp(&a.score));
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn legge_elenco() {
        let cfg = base64::engine::general_purpose::STANDARD.encode("client\ndev tun\nproto udp\nremote 1.2.3.4 1194\n<ca>\nX\n</ca>\n");
        let csv = format!("*vpn_servers\n#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64\npublic-vpn-1,1.2.3.4,900,12,95000000,Japan,JP,40,1,1,1,2weeks,op,,{}\nrotto,5.6.7.8,1000,1,1,X,XX,1,1,1,1,a,b,,!!!\n*\n", cfg);
        let l = parse(&csv);
        assert_eq!(l.len(), 1);
        assert_eq!(l[0].country, "JP");
        assert!((l[0].mbps - 95.0).abs() < 0.01);
        let s = l[0].to_server();
        assert!(s.is_ovpn());
        assert_eq!(s.source, "vpngate");
        assert!(!l[0].tcp && l[0].port == 1194);
        // riserva: i nuovi sostituiscono i vecchi con lo stesso indirizzo, i vecchi recenti restano, quelli scaduti no
        let line = csv.lines().nth(2).unwrap();
        let other = line.replace("1.2.3.4", "4.3.2.1").replace("public-vpn-1", "public-vpn-2");
        let old = format!("{}\t{}\n{}\t{}\n{}\t{}\n", 20000, line, 20000, other, 10, line.replace("1.2.3.4", "8.8.4.4"));
        let m = merge_pool(&old, &csv, 30000);
        let got = parse_pool(&m);
        assert_eq!(got.len(), 2, "{}", m);
        assert!(m.starts_with("30000\t"));
        // prova di vita: una porta TCP chiusa viene scartata, UDP resta
        let mut dead = got[0].clone(); dead.tcp = true; dead.ip = "127.0.0.1".into(); dead.port = 9;
        let kept = alive(&[dead, got[1].clone()]);
        assert_eq!(kept.len(), 1);
    }
}
