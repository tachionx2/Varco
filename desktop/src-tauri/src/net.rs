//! Controllo dell'indirizzo con cui i siti ci vedono.

use serde::Serialize;
use std::time::Duration;

#[derive(Clone, Debug, Serialize)]
pub struct IpInfo {
    pub ip: String,
    pub country: String,
    pub city: String,
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(4))
        .timeout(Duration::from_secs(6))
        .user_agent("Varco")
        .build()
}

fn json(a: &ureq::Agent, url: &str) -> Option<serde_json::Value> {
    a.get(url).call().ok()?.into_json().ok()
}

/// Indirizzo visto dai siti, con un tempo massimo garantito (12 s): se la rete è bloccata
/// (server spento) la risoluzione DNS può restare appesa a lungo e l'utente non deve aspettare.
pub fn my_ip() -> Option<IpInfo> {
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || { let _ = tx.send(lookup()); });
    rx.recv_timeout(Duration::from_secs(12)).ok().flatten()
}

/// Prova tre servizi diversi: basta che ne risponda uno.
fn lookup() -> Option<IpInfo> {
    let a = agent();
    if let Some(v) = json(&a, "https://ipinfo.io/json") {
        if let Some(ip) = v["ip"].as_str() {
            return Some(IpInfo { ip: ip.into(), country: v["country"].as_str().unwrap_or("").into(), city: v["city"].as_str().unwrap_or("").into() });
        }
    }
    if let Some(t) = a.get("https://www.cloudflare.com/cdn-cgi/trace").call().ok().and_then(|r| r.into_string().ok()) {
        let get = |k: &str| t.lines().find_map(|l| l.strip_prefix(&format!("{}=", k))).map(str::to_string);
        if let Some(ip) = get("ip") {
            return Some(IpInfo { ip, country: get("loc").unwrap_or_default(), city: String::new() });
        }
    }
    let v = json(&a, "https://api.country.is/")?;
    Some(IpInfo { ip: v["ip"].as_str()?.into(), country: v["country"].as_str().unwrap_or("").into(), city: String::new() })
}

/// Paese e città di un server (per i profili che non li indicano).
pub fn locate(host: &str) -> Option<(String, String)> {
    use std::net::ToSocketAddrs;
    let ip = (host, 0).to_socket_addrs().ok()?.next()?.ip().to_string();
    let v = json(&agent(), &format!("https://ipinfo.io/{}/json", ip))?;
    let cc = v["country"].as_str()?.to_uppercase();
    (cc.len() == 2).then(|| (cc, v["city"].as_str().unwrap_or("").to_string()))
}

/// Pannello del proprio server, raggiungibile solo dentro il tunnel (porta 8077).
pub fn panel(gateway: &str, path: &str, post: bool) -> Result<serde_json::Value, String> {
    let a = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(8)).timeout(Duration::from_secs(60)).user_agent("Varco").build();
    let url = format!("http://{}:8077{}", gateway, path);
    let res = if post { a.post(&url).send_string("") } else { a.get(&url).call() };
    match res {
        Ok(r) => r.into_json().map_err(|e| e.to_string()),
        Err(ureq::Error::Status(_, r)) => Err(r.into_json::<serde_json::Value>().ok()
            .and_then(|v| v["error"].as_str().map(str::to_string)).unwrap_or_else(|| "errore del server".into())),
        Err(e) => Err(e.to_string()),
    }
}
