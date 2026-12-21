//! Profili OpenVPN (.ovpn): riconoscimento e preparazione sicura per il motore.

/// Direttive che eseguono programmi, scrivono file o interferiscono con Varco: sempre rimosse.
const REMOVED: [&str; 38] = [
    "up", "down", "route-up", "route-pre-down", "ipchange", "tls-verify", "auth-user-pass-verify",
    "client-connect", "client-disconnect", "learn-address", "plugin", "daemon", "log", "log-append",
    "management", "management-hold", "management-query-passwords", "management-client", "management-signal",
    "user", "group", "chroot", "writepid", "status", "dev-node", "script-security", "auth-user-pass",
    "askpass", "syslog", "cd", "machine-readable-output", "verb", "service", "tmp-dir", "config", "dev", "dev-type", "setenv",
];

fn has_line(text: &str, re: &str) -> bool {
    text.lines().any(|l| {
        let l = l.trim_start();
        l.split_whitespace().next().map_or(false, |k| k.trim_start_matches("--") == re)
    })
}

pub fn is_openvpn(text: &str) -> bool {
    has_line(text, "remote") && (has_line(text, "client") || has_line(text, "tls-client") || has_line(text, "pull"))
}

/// Il profilo chiede nome utente e password che non contiene già.
pub fn needs_auth(text: &str) -> bool {
    has_line(text, "auth-user-pass") && !text.lines().any(|l| l.trim().eq_ignore_ascii_case("<auth-user-pass>"))
}

pub fn remote_host(text: &str) -> Option<String> {
    text.lines().find_map(|l| {
        let mut it = l.split_whitespace();
        (it.next()? == "remote").then(|| it.next().map(str::to_string)).flatten()
    })
}

/// Profilo pronto: niente comandi esterni, credenziali incorporate, DNS anti-pubblicità se richiesto.
pub fn prepare(text: &str, user: &str, pass: &str, forced_dns: Option<&[&str]>) -> String {
    let mut out = String::new();
    let mut inline: Option<String> = None;
    let mut cipher: Option<String> = None;
    let mut has_fallback = false;
    let mut skip_auth = false;
    let mut embedded: Vec<String> = vec![];
    for raw in text.replace("\r\n", "\n").lines() {
        let line = raw.trim();
        if skip_auth {
            // credenziali incorporate nel file originale: sostituite da quelle di Varco
            if line.eq_ignore_ascii_case("</auth-user-pass>") { skip_auth = false; } else { embedded.push(raw.to_string()); }
            continue;
        }
        if let Some(tag) = &inline {
            out.push_str(raw);
            out.push('\n');
            if line.eq_ignore_ascii_case(&format!("</{}>", tag)) { inline = None; }
            continue;
        }
        if line.starts_with('<') && line.ends_with('>') && !line.starts_with("</") {
            let tag = line.trim_matches(|c| c == '<' || c == '>').to_lowercase();
            if tag == "auth-user-pass" {
                skip_auth = true;
                continue;
            }
            inline = Some(tag);
            out.push_str(raw);
            out.push('\n');
            continue;
        }
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') { continue; }
        let key = line.split_whitespace().next().unwrap_or("").trim_start_matches("--").to_lowercase();
        if REMOVED.contains(&key.as_str()) { continue; }
        if key == "cipher" { cipher = line.split_whitespace().nth(1).map(str::to_string); }
        if key == "data-ciphers-fallback" { has_fallback = true; }
        out.push_str(line);
        out.push('\n');
    }
    if !user.is_empty() {
        out.push_str(&format!("<auth-user-pass>\n{}\n{}\n</auth-user-pass>\n", user, pass));
    } else if embedded.len() >= 2 {
        // nessuna credenziale in Varco: restano quelle già scritte nel profilo
        out.push_str(&format!("<auth-user-pass>\n{}\n{}\n</auth-user-pass>\n", embedded[0], embedded[1]));
    }
    if let (Some(c), false) = (cipher, has_fallback) { out.push_str(&format!("data-ciphers-fallback {}\n", c)); }
    if let Some(dns) = forced_dns {
        out.push_str("pull-filter ignore \"dhcp-option DNS\"\n");
        for d in dns { out.push_str(&format!("dhcp-option DNS {}\n", d)); }
    }
    out.push_str("verb 3\nconnect-retry-max 3\nresolv-retry 20\nauth-nocache\n");
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    const P: &str = "client\ndev tun\nproto udp\nremote vpn.uni.it 1194\nauth-user-pass\ncipher AES-128-CBC\nup /tmp/x.sh\nscript-security 2\n<ca>\nAAA\n</ca>\n";

    #[test]
    fn riconosce_e_ripulisce() {
        assert!(is_openvpn(P));
        assert!(needs_auth(P));
        assert_eq!(remote_host(P).as_deref(), Some("vpn.uni.it"));
        let o = prepare(P, "mario", "pa ss\"x", None);
        assert!(!o.contains("up /tmp"), "comandi rimossi");
        assert!(!o.contains("script-security"));
        assert!(!o.contains("dev tun"), "il dispositivo lo sceglie Varco");
        assert!(o.contains("<auth-user-pass>\nmario\npa ss\"x\n</auth-user-pass>"));
        assert!(o.contains("<ca>\nAAA\n</ca>"));
        assert!(o.contains("data-ciphers-fallback AES-128-CBC"));
    }

    #[test]
    fn dns_anti_pubblicita() {
        let o = prepare(P, "", "", Some(&["94.140.14.14"]));
        assert!(o.contains("pull-filter ignore \"dhcp-option DNS\""));
        assert!(o.contains("dhcp-option DNS 94.140.14.14"));
    }

    #[test]
    fn credenziali_incorporate_sostituite() {
        let p = format!("{}<auth-user-pass>\nvecchio\nvecchia\n</auth-user-pass>\n", P);
        let o = prepare(&p, "nuovo", "nuova", None);
        assert!(!o.contains("vecchio"));
        assert_eq!(o.matches("<auth-user-pass>").count(), 1);
        // senza credenziali in Varco restano quelle del file
        let k = prepare(&p, "", "", None);
        assert!(k.contains("<auth-user-pass>\nvecchio\nvecchia\n</auth-user-pass>"));
        assert!(!needs_auth(&p));
    }

    #[test]
    fn non_openvpn() {
        assert!(!is_openvpn("[Interface]\nPrivateKey = x\n[Peer]\nEndpoint = a:1\n"));
    }
}
