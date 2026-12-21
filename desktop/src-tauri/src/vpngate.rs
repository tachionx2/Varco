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

/// Elenco aggiornato (cache di 30 minuti nella cartella dati).
pub fn list(cache_dir: &Path, force: bool) -> Result<Vec<Gate>, String> {
    let f = cache_dir.join("vpngate.csv");
    let fresh = std::fs::metadata(&f).and_then(|m| m.modified()).ok()
        .and_then(|t| SystemTime::now().duration_since(t).ok()).map_or(false, |d| d < Duration::from_secs(1800));
    let text = if fresh && !force {
        std::fs::read_to_string(&f).map_err(|e| e.to_string())?
    } else {
        match download() {
            Ok(t) => { let _ = std::fs::create_dir_all(cache_dir); let _ = std::fs::write(&f, &t); t }
            Err(e) => std::fs::read_to_string(&f).map_err(|_| format!("Elenco VPN Gate non raggiungibile: {}", e))?,
        }
    };
    Ok(parse(&text))
}

fn download() -> Result<String, String> {
    let a = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(10)).timeout(Duration::from_secs(40)).user_agent("Varco").build();
    let get = |u: &str| -> Result<String, String> {
        let t = a.get(u).call().map_err(|e| e.to_string())?.into_string().map_err(|e| e.to_string())?;
        if !t.contains("*vpn_servers") { return Err("risposta inattesa".into()); }
        Ok(t)
    };
    // Il sito di VPN Gate a volte rifiuta la cifratura moderna usata da Varco: in quel caso uso l'indirizzo
    // semplice. I server dell'elenco sono comunque di volontari non verificati, e Varco toglie sempre
    // dai profili ogni comando pericoloso.
    get(URL).or_else(|e| get(URL_PLAIN).map_err(|_| e))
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
            country: cc, sessions: p[7].trim().parse().unwrap_or(0), config: cfg,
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
    }
}
