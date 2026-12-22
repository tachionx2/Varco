//! Profili OpenVPN (.ovpn): riconoscimento e preparazione sicura per il motore.

/// Direttive che eseguono programmi, caricano codice, scrivono file o interferiscono con Varco: sempre rimosse.
const REMOVED: [&str; 52] = [
    "up", "down", "route-up", "route-pre-down", "ipchange", "tls-verify", "auth-user-pass-verify",
    "client-connect", "client-disconnect", "learn-address", "plugin", "daemon", "log", "log-append",
    "user", "group", "chroot", "writepid", "status", "dev-node", "script-security", "auth-user-pass",
    "askpass", "syslog", "cd", "machine-readable-output", "verb", "service", "tmp-dir", "config", "dev", "dev-type", "setenv",
    "iproute", "pkcs11-providers", "pkcs11-id-management", "providers", "engine", "replay-persist", "dns-updown",
    "tls-export-cert", "up-restart", "mode", "server", "server-bridge", "tls-server", "client-config-dir",
    "ifconfig-pool-persist", "tls-crypt-v2-verify", "setcon", "echo", "connect-retry-max",
];

/// Per i profili di sconosciuti (server gratuiti): passano solo le direttive di questo elenco.
const STRICT_OK: [&str; 36] = [
    "client", "tls-client", "pull", "proto", "remote", "resolv-retry", "nobind", "persist-key", "persist-tun",
    "cipher", "auth", "data-ciphers", "data-ciphers-fallback", "remote-cert-tls", "ns-cert-type", "comp-lzo",
    "compress", "key-direction", "tls-version-min", "tls-cipher", "float", "redirect-gateway", "remote-random",
    "explicit-exit-notify", "tun-mtu", "mssfix", "fragment", "sndbuf", "rcvbuf", "keepalive", "ping",
    "ping-restart", "reneg-sec", "route-delay", "verify-x509-name", "allow-compression",
];
const INLINE_OK: [&str; 14] = [
    "ca", "cert", "key", "dh", "extra-certs", "pkcs12", "secret", "tls-auth", "tls-crypt", "tls-crypt-v2",
    "crl-verify", "http-proxy-user-pass", "connection", "peer-fingerprint",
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
/// `strict`: profilo di sconosciuti (server gratuiti), passano solo le direttive conosciute e innocue.
pub fn prepare(text: &str, user: &str, pass: &str, forced_dns: Option<&[&str]>, strict: bool) -> String {
    let mut out = String::new();
    let mut inline: Option<String> = None;
    let mut cipher: Option<String> = None;
    let mut has_fallback = false;
    let mut skip_auth = false;
    let mut embedded: Vec<String> = vec![];
    let text = text.replace("\r\n", "\n").replace(['\u{feff}', '\0'], "");
    for raw in text.lines() {
        let line = raw.trim();
        if skip_auth {
            // credenziali incorporate nel file originale: sostituite da quelle di Varco
            if line.to_lowercase().starts_with("</auth-user-pass>") { skip_auth = false; } else { embedded.push(raw.to_string()); }
            continue;
        }
        if let Some(tag) = &inline {
            // OpenVPN chiude il blocco su qualunque riga che INIZIA con la chiusura: faccio lo stesso,
            // così nessuna riga può essere "dati" per Varco e "direttiva" per OpenVPN.
            if line.to_lowercase().starts_with(&format!("</{}>", tag)) {
                out.push_str(&format!("</{}>\n", tag));
                inline = None;
            } else {
                // dentro <connection> ci sono direttive: stesse regole delle altre righe
                if tag == "connection" && !line_ok(line, strict, true) { continue; }
                out.push_str(raw);
                out.push('\n');
            }
            continue;
        }
        if line.starts_with('<') {
            let tag = line.trim_start_matches('<').trim_end_matches('>').to_lowercase();
            let well_formed = line.ends_with('>') && !line.starts_with("</") && !tag.is_empty()
                && tag.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
            if !well_formed { continue; }
            if tag == "auth-user-pass" { skip_auth = true; continue; }
            if !INLINE_OK.contains(&tag.as_str()) { continue; }
            out.push_str(&format!("<{}>\n", tag));
            inline = Some(tag);
            continue;
        }
        if !line_ok(line, strict, false) { continue; }
        let key = key_of(line);
        if key == "cipher" { cipher = line.split_whitespace().nth(1).map(str::to_string); }
        if key == "data-ciphers-fallback" { has_fallback = true; }
        out.push_str(line);
        out.push('\n');
    }
    if let Some(tag) = inline { out.push_str(&format!("</{}>\n", tag)); }
    let one_line = |v: &str| v.replace(['\r', '\n'], "");
    if !user.is_empty() {
        out.push_str(&format!("<auth-user-pass>\n{}\n{}\n</auth-user-pass>\n", one_line(user), one_line(pass)));
    } else if embedded.len() >= 2 && !strict {
        // nessuna credenziale in Varco: restano quelle già scritte nel profilo
        out.push_str(&format!("<auth-user-pass>\n{}\n{}\n</auth-user-pass>\n", embedded[0], embedded[1]));
    }
    if let (Some(c), false) = (cipher, has_fallback) { out.push_str(&format!("data-ciphers-fallback {}\n", c)); }
    if let Some(dns) = forced_dns {
        out.push_str("pull-filter ignore \"dhcp-option DNS\"\n");
        for d in dns { out.push_str(&format!("dhcp-option DNS {}\n", d)); }
    }
    // Un server spento va riconosciuto in fretta (10 s a tentativo, 2 tentativi) per passare al successivo.
    out.push_str("verb 3\nserver-poll-timeout 10\nconnect-retry 2\nconnect-retry-max 2\nresolv-retry 20\nauth-nocache\n");
    out
}

fn key_of(line: &str) -> String {
    line.split_whitespace().next().unwrap_or("").trim_start_matches("--").to_lowercase()
}

/// La riga è una direttiva accettabile? Il nome deve essere scritto in chiaro (OpenVPN accetta anche
/// nomi tra virgolette o con barre rovesciate: qui sono rifiutati, così non possono aggirare i controlli).
fn line_ok(line: &str, strict: bool, in_connection: bool) -> bool {
    if line.is_empty() || line.starts_with('#') || line.starts_with(';') { return false; }
    let key = key_of(line);
    if key.is_empty() || !key.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-') { return false; }
    if key.starts_with("management") || REMOVED.contains(&key.as_str()) { return false; }
    if strict && !STRICT_OK.contains(&key.as_str()) { return false; }
    let _ = in_connection;
    true
}

/// Protocollo e porta del primo server del profilo (per provare se risponde prima di collegarsi).
pub fn remote_endpoint(text: &str) -> Option<(bool, u16)> {
    let mut proto_tcp = false;
    let mut port = None;
    for l in text.lines() {
        let mut it = l.split_whitespace();
        match it.next() {
            Some("proto") => proto_tcp = it.next().map_or(false, |p| p.to_lowercase().starts_with("tcp")),
            Some("remote") if port.is_none() => {
                let _host = it.next();
                port = it.next().and_then(|p| p.parse().ok());
                if let Some(p) = it.next() { proto_tcp = p.to_lowercase().starts_with("tcp"); }
            }
            _ => {}
        }
    }
    Some((proto_tcp, port.unwrap_or(1194)))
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
        let o = prepare(P, "mario", "pa ss\"x", None, false);
        assert!(!o.contains("up /tmp"), "comandi rimossi");
        assert!(!o.contains("script-security"));
        assert!(!o.contains("dev tun"), "il dispositivo lo sceglie Varco");
        assert!(o.contains("<auth-user-pass>\nmario\npa ss\"x\n</auth-user-pass>"));
        assert!(o.contains("<ca>\nAAA\n</ca>"));
        assert!(o.contains("data-ciphers-fallback AES-128-CBC"));
    }

    #[test]
    fn dns_anti_pubblicita() {
        let o = prepare(P, "", "", Some(&["94.140.14.14"]), false);
        assert!(o.contains("pull-filter ignore \"dhcp-option DNS\""));
        assert!(o.contains("dhcp-option DNS 94.140.14.14"));
    }

    #[test]
    fn credenziali_incorporate_sostituite() {
        let p = format!("{}<auth-user-pass>\nvecchio\nvecchia\n</auth-user-pass>\n", P);
        let o = prepare(&p, "nuovo", "nuova", None, false);
        assert!(!o.contains("vecchio"));
        assert_eq!(o.matches("<auth-user-pass>").count(), 1);
        // senza credenziali in Varco restano quelle del file
        let k = prepare(&p, "", "", None, false);
        assert!(k.contains("<auth-user-pass>\nvecchio\nvecchia\n</auth-user-pass>"));
        assert!(!needs_auth(&p));
    }

    #[test]
    fn trucchi_per_eseguire_comandi_bloccati() {
        // nomi tra virgolette o con barra rovesciata, blocchi chiusi "a metà", marcatore iniziale, blocchi sconosciuti
        let evil = "\u{feff}up /tmp/a\nclient\nremote 1.2.3.4 443 tcp\n\"up\" /tmp/b\n\\up /tmp/c\n'plugin' /tmp/d.so\n<ca>\nAAA\n</ca>junk\nup /tmp/e\n</ca>\n<ca> x>\nipchange /tmp/f\n<boh>\nroute-up /tmp/g\n</boh>\niproute /tmp/h\nproviders /tmp/i\nmanagement-external-key x\n<connection>\nremote 5.6.7.8 1194\nup /tmp/l\n</connection>\n";
        for strict in [false, true] {
            let o = prepare(evil, "", "", None, strict);
            assert!(!o.contains("/tmp/"), "passato qualcosa ({}): {}", strict, o);
            assert!(o.contains("remote 1.2.3.4 443 tcp") && o.contains("<ca>\nAAA\n</ca>\n"));
        }
        // nome utente su più righe: non può aggiungere direttive
        let o = prepare(P, "a\n</auth-user-pass>\nup /tmp/z", "p", None, false);
        assert!(!o.contains("\nup /tmp/z"));
        // modalità rigida: direttive sconosciute scartate, quelle di VPN Gate restano
        let g = "dev tun\nproto udp\nremote 9.9.9.9 1195\ncipher AES-128-CBC\nauth SHA1\nresolv-retry infinite\nnobind\npersist-key\npersist-tun\nclient\nverb 3\nroute-noexec\n<ca>\nX\n</ca>\n";
        let o = prepare(g, "vpn", "vpn", None, true);
        for k in ["proto udp", "remote 9.9.9.9 1195", "cipher AES-128-CBC", "auth SHA1", "nobind", "client", "<ca>\nX\n</ca>"] { assert!(o.contains(k), "manca {}", k); }
        assert!(!o.contains("route-noexec"));
        assert_eq!(remote_endpoint(g), Some((false, 1195)));
        assert_eq!(remote_endpoint(evil), Some((true, 443)));
    }

    #[test]
    fn non_openvpn() {
        assert!(!is_openvpn("[Interface]\nPrivateKey = x\n[Peer]\nEndpoint = a:1\n"));
    }
}
