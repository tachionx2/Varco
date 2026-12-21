//! "Server a ore" con Vultr: un server tuo nel paese scelto, creato e cancellato da Varco.

use base64::Engine;
use serde::Serialize;
use serde_json::{json, Value};
use std::time::Duration;

#[derive(Clone, Debug, Serialize)]
pub struct Region {
    pub id: String,
    pub city: String,
    pub country: String,
    pub plan: String,
    pub monthly: f64,
    /// Vultr fattura a ore fino a 672 ore al mese
    pub hourly: f64,
}

pub struct Start {
    pub id: String,
    pub server_pub: String,
    pub client_priv: String,
}

pub struct Vultr {
    key: String,
    base: String,
    agent: ureq::Agent,
}

fn b64() -> base64::engine::GeneralPurpose { base64::engine::general_purpose::STANDARD }

/// Coppia di chiavi WireGuard (privata, pubblica) in base64.
pub fn keypair() -> (String, String) {
    let secret = x25519_dalek::StaticSecret::random_from_rng(rand_core::OsRng);
    let public = x25519_dalek::PublicKey::from(&secret);
    (b64().encode(secret.to_bytes()), b64().encode(public.as_bytes()))
}

impl Vultr {
    pub fn new(key: &str, base: &str) -> Vultr {
        Vultr {
            key: key.to_string(),
            base: base.trim_end_matches('/').to_string(),
            agent: ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(15)).timeout(Duration::from_secs(40)).user_agent("Varco").build(),
        }
    }

    fn call(&self, method: &str, path: &str, body: Option<Value>) -> Result<Value, String> {
        let req = self.agent.request(method, &format!("{}{}", self.base, path)).set("Authorization", &format!("Bearer {}", self.key));
        let res = match body { Some(b) => req.send_json(b), None => req.call() };
        match res {
            Ok(r) => {
                let t = r.into_string().unwrap_or_default();
                Ok(if t.trim().is_empty() { json!({}) } else { serde_json::from_str(&t).unwrap_or(json!({})) })
            }
            Err(ureq::Error::Status(401, _)) | Err(ureq::Error::Status(403, _)) => Err(
                "Vultr ha rifiutato la chiave API. Controlla la chiave e in Vultr (Account → API) consenti l'accesso da tutti gli indirizzi IPv4.".into()),
            Err(ureq::Error::Status(code, r)) => {
                let msg = r.into_json::<Value>().ok().and_then(|v| v["error"].as_str().map(str::to_string)).unwrap_or_default();
                Err(format!("Vultr: {}", if msg.is_empty() { format!("errore {}", code) } else { msg }))
            }
            Err(e) => Err(format!("Vultr non raggiungibile: {}", e)),
        }
    }

    /// Città disponibili, ciascuna con il piano più economico che ha un indirizzo IPv4.
    pub fn regions(&self) -> Result<Vec<Region>, String> {
        let regions = self.call("GET", "/v2/regions?per_page=500", None)?;
        let plans = self.call("GET", "/v2/plans?type=vc2&per_page=500", None)?;
        let mut cheapest: std::collections::HashMap<String, (String, f64)> = Default::default();
        for p in plans["plans"].as_array().cloned().unwrap_or_default() {
            let id = p["id"].as_str().unwrap_or("").to_string();
            if id.ends_with("-v6") || id.is_empty() { continue; }
            let cost = p["monthly_cost"].as_f64().unwrap_or(f64::MAX);
            for l in p["locations"].as_array().cloned().unwrap_or_default() {
                let r = l.as_str().unwrap_or("").to_string();
                if cheapest.get(&r).map_or(true, |c| c.1 > cost) { cheapest.insert(r, (id.clone(), cost)); }
            }
        }
        let mut out: Vec<Region> = regions["regions"].as_array().cloned().unwrap_or_default().iter().filter_map(|r| {
            let id = r["id"].as_str()?.to_string();
            let (plan, monthly) = cheapest.get(&id)?.clone();
            Some(Region { city: r["city"].as_str().unwrap_or("").into(), country: r["country"].as_str().unwrap_or("").to_uppercase(), id, plan, monthly, hourly: monthly / 672.0 })
        }).collect();
        out.sort_by(|a, b| (a.country.clone(), a.city.clone()).cmp(&(b.country.clone(), b.city.clone())));
        Ok(out)
    }

    fn ubuntu(&self) -> Result<i64, String> {
        let os = self.call("GET", "/v2/os?per_page=500", None)?;
        os["os"].as_array().cloned().unwrap_or_default().iter()
            .filter(|o| { let n = o["name"].as_str().unwrap_or(""); n.starts_with("Ubuntu") && n.contains("LTS") && n.contains("x64") })
            .max_by_key(|o| o["name"].as_str().unwrap_or("").to_string())
            .and_then(|o| o["id"].as_i64()).ok_or_else(|| "Vultr: immagine Ubuntu non trovata".to_string())
    }

    pub fn create(&self, r: &Region) -> Result<Start, String> {
        let (spriv, spub) = keypair();
        let (cpriv, cpub) = keypair();
        let body = json!({
            "region": r.id, "plan": r.plan, "os_id": self.ubuntu()?,
            "label": format!("varco-{}-{}", r.country.to_lowercase(), r.id), "hostname": "varco",
            "tags": ["varco"], "backups": "disabled", "enable_ipv6": false,
            "user_data": b64().encode(boot_script(&spriv, &cpub)),
        });
        let v = self.call("POST", "/v2/instances", Some(body))?;
        let id = v["instance"]["id"].as_str().ok_or("Vultr: risposta senza id")?.to_string();
        Ok(Start { id, server_pub: spub, client_priv: cpriv })
    }

    pub fn ip(&self, id: &str) -> Result<Option<String>, String> {
        let v = self.call("GET", &format!("/v2/instances/{}", id), None)?;
        let ip = v["instance"]["main_ip"].as_str().unwrap_or("");
        Ok((v["instance"]["status"].as_str() == Some("active") && !ip.is_empty() && ip != "0.0.0.0").then(|| ip.to_string()))
    }

    pub fn delete(&self, id: &str) -> Result<(), String> { self.call("DELETE", &format!("/v2/instances/{}", id), None).map(|_| ()) }

    pub fn running(&self) -> Result<Vec<(String, String)>, String> {
        let v = self.call("GET", "/v2/instances?tag=varco&per_page=500", None)?;
        Ok(v["instances"].as_array().cloned().unwrap_or_default().iter()
            .filter_map(|i| Some((i["id"].as_str()?.to_string(), i["label"].as_str().unwrap_or("").to_string()))).collect())
    }
}

/// true quando il server ha finito di configurarsi (porta di "pronto").
pub fn ready(ip: &str) -> bool {
    let addr = format!("{}:7999", ip);
    addr.parse::<std::net::SocketAddr>().ok()
        .map_or(false, |a| std::net::TcpStream::connect_timeout(&a, Duration::from_secs(3)).is_ok())
}

pub fn profile(s: &Start, ip: &str, r: &Region, dns: &str) -> String {
    let meta = json!({"n": format!("{} (a ore)", r.city), "c": r.country, "ci": r.city});
    format!("# Varco: {}\n[Interface]\nPrivateKey = {}\nAddress = 10.66.66.2/32\nDNS = {}\n\n[Peer]\nPublicKey = {}\nEndpoint = {}:51820\nAllowedIPs = 0.0.0.0/0, ::/0\nPersistentKeepalive = 25\n",
        meta, s.client_priv, dns, s.server_pub, ip)
}

/// Configurazione automatica del server al primo avvio (cloud-init). Identica a quella dell'app Android.
pub fn boot_script(server_priv: &str, client_pub: &str) -> String {
    format!(r#"#!/bin/bash
# Varco: server WireGuard a ore (creato dall'app, cancellato quando ti scolleghi)
export DEBIAN_FRONTEND=noninteractive
systemctl stop unattended-upgrades apt-daily.timer apt-daily-upgrade.timer 2>/dev/null || true
for i in $(seq 1 60); do apt-get update -qq && apt-get install -y -qq iproute2 wireguard-tools iptables python3-minimal >/dev/null && break; sleep 3; done
IF=$(ip -4 route show default | awk '{{print $5; exit}}')
umask 077; mkdir -p /etc/wireguard
cat > /etc/wireguard/wg0.conf <<EOF
[Interface]
Address = 10.66.66.1/24
ListenPort = 51820
PrivateKey = {server_priv}
PostUp = iptables -t nat -A POSTROUTING -s 10.66.66.0/24 -o $IF -j MASQUERADE; iptables -I FORWARD -i wg0 -j ACCEPT; iptables -I FORWARD -o wg0 -j ACCEPT; iptables -I INPUT -p udp --dport 51820 -j ACCEPT
PostDown = iptables -t nat -D POSTROUTING -s 10.66.66.0/24 -o $IF -j MASQUERADE; iptables -D FORWARD -i wg0 -j ACCEPT; iptables -D FORWARD -o wg0 -j ACCEPT; iptables -D INPUT -p udp --dport 51820 -j ACCEPT

[Peer]
PublicKey = {client_pub}
AllowedIPs = 10.66.66.2/32
EOF
sysctl -q -w net.ipv4.ip_forward=1
if command -v ufw >/dev/null && ufw status | grep -q active; then ufw allow 51820/udp; ufw route allow in on wg0 out on $IF; fi
systemctl enable --now wg-quick@wg0 2>/dev/null || wg-quick up wg0
# segnale "pronto" per l'app: una porta TCP che accetta e chiude subito (nessun dato)
iptables -I INPUT -p tcp --dport 7999 -j ACCEPT
if command -v ufw >/dev/null && ufw status | grep -q active; then ufw allow 7999/tcp; fi
nohup python3 -c "import socket;s=socket.socket();s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);s.bind(('0.0.0.0',7999));s.listen(8)
while True: s.accept()[0].close()" >/dev/null 2>&1 &
"#)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn chiavi_valide() {
        let (a, b) = keypair();
        assert_eq!(b64().decode(&a).unwrap().len(), 32);
        assert_eq!(b64().decode(&b).unwrap().len(), 32);
        assert_ne!(a, b);
    }
    #[test]
    fn script_completo() {
        let s = boot_script("PRIV", "PUB");
        assert!(s.contains("PrivateKey = PRIV") && s.contains("PublicKey = PUB"));
        assert!(s.contains("print $5; exit"));
        assert!(s.contains("7999"));
    }
}
