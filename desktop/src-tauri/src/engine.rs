//! Motore VPN: usa WireGuard ufficiale del sistema operativo.
//! - Linux: wg-quick tramite l'aiutante /usr/lib/varco/varco-wg (installato dal pacchetto, senza password)
//! - macOS: wg-quick di Homebrew tramite l'aiutante installato al primo uso (una sola richiesta di password)
//! - Windows: servizio tunnel di WireGuard per Windows (Varco gira già come amministratore)
//! OpenVPN (profili .ovpn, server gratuiti VPN Gate): programma openvpn ufficiale, avviato
//! dallo stesso aiutante (Linux/macOS) o direttamente da Varco (Windows).

use std::io::Write;
use std::process::{Command, Stdio};

#[allow(dead_code)]
pub const TUNNEL: &str = "varco";

fn run(cmd: &mut Command, input: Option<&str>) -> Result<String, String> {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // nessuna finestra nera
    }
    cmd.stdin(if input.is_some() { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut child = cmd.spawn().map_err(|e| format!("Impossibile avviare {:?}: {}", cmd.get_program(), e))?;
    if let Some(text) = input {
        child.stdin.take().unwrap().write_all(text.as_bytes()).map_err(|e| e.to_string())?;
    }
    let out = child.wait_with_output().map_err(|e| e.to_string())?;
    let stdout = String::from_utf8_lossy(&out.stdout).to_string();
    if out.status.success() {
        Ok(stdout)
    } else {
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        let lines: Vec<&str> = err.lines().map(str::trim).filter(|l| !l.is_empty()).collect();
        let tail = lines[lines.len().saturating_sub(3)..].join(" — ");
        Err(if tail.is_empty() { format!("errore (codice {:?})", out.status.code()) } else { tail })
    }
}

// =============================================================== Linux
#[cfg(target_os = "linux")]
mod imp {
    use super::*;
    pub const HELPER: &str = "/usr/lib/varco/varco-wg";

    fn helper(args: &[&str], input: Option<&str>) -> Result<String, String> {
        if !std::path::Path::new(HELPER).exists() {
            return Err("Componente di sistema mancante: reinstalla il pacchetto Varco (.deb o .rpm).".into());
        }
        // Prima senza password (regola installata dal pacchetto), poi con la finestra di sistema.
        let mut a = vec!["-n", HELPER];
        a.extend_from_slice(args);
        match run(Command::new("sudo").args(&a), input) {
            Ok(o) => Ok(o),
            Err(e) if e.contains("password") || e.contains("sudo") => run(Command::new("pkexec").arg(HELPER).args(args), input),
            Err(e) => Err(e),
        }
    }

    pub fn check() -> Result<(), String> {
        if which("wg-quick").is_none() {
            return Err("Manca WireGuard: installa il pacchetto \"wireguard-tools\" (es. sudo apt install wireguard-tools).".into());
        }
        Ok(())
    }
    pub fn check_ovpn() -> Result<(), String> {
        if which("openvpn").is_none() {
            return Err("Manca OpenVPN: installa il pacchetto \"openvpn\" (es. sudo apt install openvpn).".into());
        }
        Ok(())
    }
    pub fn up(conf: &str) -> Result<(), String> { helper(&["up"], Some(conf)).map(|_| ()) }
    pub fn up_ovpn(conf: &str) -> Result<(), String> { helper(&["ovpn-up"], Some(conf)).map(|_| ()).map_err(super::ovpn_error) }
    pub fn down() -> Result<(), String> { helper(&["down"], None).map(|_| ()) }
    pub fn is_up() -> bool { ["/sys/class/net/varco", "/sys/class/net/vovpn"].iter().any(|p| std::path::Path::new(p).exists()) }

    fn which(bin: &str) -> Option<std::path::PathBuf> {
        ["/usr/bin", "/usr/sbin", "/bin", "/sbin", "/usr/local/bin"].iter()
            .map(|d| std::path::Path::new(d).join(bin)).find(|p| p.exists())
    }
}

// =============================================================== macOS
#[cfg(target_os = "macos")]
mod imp {
    use super::*;
    const HELPER: &str = "/Library/Application Support/Varco/varco-wg";
    const SUDOERS: &str = "/etc/sudoers.d/varco";

    fn brew_wg_quick() -> Option<&'static str> {
        ["/opt/homebrew/bin/wg-quick", "/usr/local/bin/wg-quick"].into_iter().find(|p| std::path::Path::new(p).exists())
    }

    pub fn check() -> Result<(), String> {
        if brew_wg_quick().is_none() {
            return Err("Manca WireGuard: apri il Terminale e scrivi  brew install wireguard-tools  (serve Homebrew, brew.sh).".into());
        }
        Ok(())
    }

    /// Installa una volta l'aiutante e la regola che lo rende utilizzabile senza password.
    fn ensure_helper() -> Result<(), String> {
        let script = include_str!("../scripts/varco-wg-macos");
        let current = std::fs::read_to_string(HELPER).unwrap_or_default();
        if current == script && std::path::Path::new(SUDOERS).exists() {
            return Ok(());
        }
        // File preparati nella cartella temporanea personale (non condivisa con altri utenti)
        let dir = std::env::temp_dir().join(format!("varco-setup-{}", std::process::id()));
        std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
        let h = dir.join("varco-wg");
        let r = dir.join("sudoers");
        std::fs::write(&h, script).map_err(|e| e.to_string())?;
        std::fs::write(&r, "%admin ALL=(root) NOPASSWD: /Library/Application\\ Support/Varco/varco-wg\n").map_err(|e| e.to_string())?;
        let sh = format!(
            "mkdir -p '/Library/Application Support/Varco' && install -m 0755 -o root -g wheel '{h}' '{helper}' && visudo -cf '{r}' && install -m 0440 -o root -g wheel '{r}' '{sudoers}'",
            h = h.display(), helper = HELPER, r = r.display(), sudoers = SUDOERS
        );
        let apple = format!(
            "do shell script \"{}\" with administrator privileges with prompt \"Varco installa il suo componente VPN (una sola volta).\"",
            sh.replace('\\', "\\\\").replace('"', "\\\"")
        );
        let res = run(Command::new("osascript").args(["-e", &apple]), None).map(|_| ());
        let _ = std::fs::remove_dir_all(&dir);
        res
    }

    fn helper(args: &[&str], input: Option<&str>) -> Result<String, String> {
        ensure_helper()?;
        let mut a = vec!["-n", HELPER];
        a.extend_from_slice(args);
        run(Command::new("sudo").args(&a), input)
    }

    pub fn check_ovpn() -> Result<(), String> {
        if !["/opt/homebrew/sbin/openvpn", "/usr/local/sbin/openvpn"].iter().any(|p| std::path::Path::new(p).exists()) {
            return Err("Manca OpenVPN: apri il Terminale e scrivi  brew install openvpn  (serve Homebrew, brew.sh).".into());
        }
        Ok(())
    }
    pub fn up(conf: &str) -> Result<(), String> { helper(&["up"], Some(conf)).map(|_| ()) }
    pub fn up_ovpn(conf: &str) -> Result<(), String> { helper(&["ovpn-up"], Some(conf)).map(|_| ()).map_err(super::ovpn_error) }
    pub fn down() -> Result<(), String> { helper(&["down"], None).map(|_| ()) }
    pub fn is_up() -> bool {
        std::path::Path::new("/var/run/wireguard/varco.name").exists() || std::path::Path::new("/var/run/varco/ovpn.up").exists()
    }
}

// =============================================================== Windows
#[cfg(windows)]
mod imp {
    use super::*;
    use std::path::PathBuf;

    pub fn wireguard_exe() -> Option<PathBuf> {
        let pf = std::env::var("ProgramFiles").unwrap_or_else(|_| r"C:\Program Files".into());
        let p = PathBuf::from(pf).join("WireGuard").join("wireguard.exe");
        p.exists().then_some(p)
    }

    pub fn check() -> Result<(), String> {
        if wireguard_exe().is_none() {
            return Err("WINDOWS_NEEDS_WIREGUARD".into());
        }
        Ok(())
    }

    /// La cartella con profili e password è leggibile solo dagli amministratori e dal sistema.
    fn harden(d: &std::path::Path) {
        let _ = run(Command::new("icacls").arg(d).args(["/inheritance:r", "/grant:r", "*S-1-5-32-544:(OI)(CI)F", "/grant:r", "*S-1-5-18:(OI)(CI)F"]), None);
    }

    fn conf_path() -> PathBuf {
        let base = std::env::var("ProgramData").unwrap_or_else(|_| r"C:\ProgramData".into());
        PathBuf::from(base).join("Varco").join(format!("{}.conf", TUNNEL))
    }

    pub fn up(conf: &str) -> Result<(), String> {
        let exe = wireguard_exe().ok_or("WireGuard per Windows non è installato")?;
        ovpn_stop();
        let _ = down();
        let p = conf_path();
        std::fs::create_dir_all(p.parent().unwrap()).map_err(|e| e.to_string())?;
        harden(p.parent().unwrap());
        std::fs::write(&p, conf).map_err(|e| format!("Non posso scrivere il profilo: {}", e))?;
        run(Command::new(&exe).arg("/installtunnelservice").arg(&p), None)?;
        // il servizio parte in pochi secondi
        for _ in 0..40 {
            if is_up() { return Ok(()); }
            std::thread::sleep(std::time::Duration::from_millis(250));
        }
        Err("Il servizio WireGuard non è partito".into())
    }

    pub fn down() -> Result<(), String> {
        let Some(exe) = wireguard_exe() else { return Ok(()) };
        if service_state().is_none() { return Ok(()); }
        run(Command::new(&exe).args(["/uninstalltunnelservice", TUNNEL]), None)?;
        for _ in 0..40 {
            if service_state().is_none() { break; }
            std::thread::sleep(std::time::Duration::from_millis(250));
        }
        let _ = std::fs::remove_file(conf_path());
        Ok(())
    }

    fn service_state() -> Option<String> {
        run(Command::new("sc").args(["query", &format!("WireGuardTunnel${}", TUNNEL)]), None).ok()
    }

    pub fn is_up() -> bool { service_state().map_or(false, |s| s.contains("RUNNING")) || ovpn_alive() }

    // ---------------------------------------------------------- OpenVPN per Windows
    fn openvpn_exe() -> Option<PathBuf> {
        let pf = std::env::var("ProgramFiles").unwrap_or_else(|_| r"C:\Program Files".into());
        let p = PathBuf::from(pf).join("OpenVPN").join("bin").join("openvpn.exe");
        p.exists().then_some(p)
    }

    pub fn check_ovpn() -> Result<(), String> {
        if openvpn_exe().is_none() { return Err("WINDOWS_NEEDS_OPENVPN".into()); }
        Ok(())
    }

    fn dir() -> PathBuf {
        let base = std::env::var("ProgramData").unwrap_or_else(|_| r"C:\ProgramData".into());
        PathBuf::from(base).join("Varco")
    }

    const MGMT_PORT: u16 = 47731;

    fn pid() -> Option<u32> { std::fs::read_to_string(dir().join("ovpn.pid")).ok()?.trim().parse().ok() }

    fn ovpn_alive() -> bool {
        let Some(p) = pid() else { return false };
        run(Command::new("tasklist").args(["/FI", &format!("PID eq {}", p), "/NH", "/FO", "CSV"]), None)
            .map_or(false, |o| o.to_lowercase().contains("openvpn.exe"))
    }

    fn ovpn_stop() {
        if !ovpn_alive() { let _ = std::fs::remove_file(dir().join("ovpn.pid")); return; }
        // chiusura pulita dall'interfaccia di gestione locale (ripristina percorsi e DNS)
        if let Ok(mut s) = std::net::TcpStream::connect_timeout(&([127, 0, 0, 1], MGMT_PORT).into(), std::time::Duration::from_secs(2)) {
            let pw = std::fs::read_to_string(dir().join("mgmt.pw")).unwrap_or_default();
            let _ = s.write_all(format!("{}\nsignal SIGTERM\n", pw.lines().next().unwrap_or("")).as_bytes());
        }
        for _ in 0..40 {
            if !ovpn_alive() { break; }
            std::thread::sleep(std::time::Duration::from_millis(250));
        }
        if let Some(p) = pid() { if ovpn_alive() { let _ = run(Command::new("taskkill").args(["/F", "/PID", &p.to_string()]), None); } }
        let _ = std::fs::remove_file(dir().join("ovpn.pid"));
        let _ = std::fs::remove_file(dir().join("ovpn.conf"));
    }

    pub fn up_ovpn(conf: &str) -> Result<(), String> {
        let exe = openvpn_exe().ok_or("OpenVPN per Windows non è installato")?;
        ovpn_stop();
        let _ = down();
        let d = dir();
        std::fs::create_dir_all(&d).map_err(|e| e.to_string())?;
        harden(&d);
        let pw = format!("{:x}{:x}", crate::core::now_ms(), std::process::id());
        std::fs::write(d.join("mgmt.pw"), &pw).map_err(|e| e.to_string())?;
        std::fs::write(d.join("ovpn.conf"), conf).map_err(|e| format!("Non posso scrivere il profilo: {}", e))?;
        let log = d.join("ovpn.log");
        let _ = std::fs::write(&log, "");
        let mut cmd = Command::new(&exe);
        cmd.arg("--config").arg(d.join("ovpn.conf")).arg("--log").arg(&log)
            .args(["--management", "127.0.0.1", &MGMT_PORT.to_string()]).arg(d.join("mgmt.pw"))
            .args(["--block-outside-dns", "--dev", "tun"])
            .stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let mut child = cmd.spawn().map_err(|e| format!("Impossibile avviare OpenVPN: {}", e))?;
        let _ = std::fs::write(d.join("ovpn.pid"), child.id().to_string());
        for _ in 0..240 {
            std::thread::sleep(std::time::Duration::from_millis(250));
            let t = std::fs::read_to_string(&log).unwrap_or_default();
            if t.contains("Initialization Sequence Completed") { return Ok(()); }
            if t.contains("AUTH_FAILED") { ovpn_stop(); return Err(super::ovpn_error("AUTH_FAILED".into())); }
            if let Ok(Some(_)) = child.try_wait() {
                let _ = std::fs::remove_file(d.join("ovpn.pid"));
                let last: Vec<&str> = t.lines().filter(|l| !l.trim().is_empty()).collect();
                return Err(super::ovpn_error(last[last.len().saturating_sub(2)..].join(" — ")));
            }
        }
        ovpn_stop();
        Err(super::ovpn_error("TIMEOUT".into()))
    }

    pub fn down_ovpn() { ovpn_stop() }
}

/// Messaggi comprensibili per gli errori tipici di OpenVPN.
#[allow(dead_code)]
fn ovpn_error(e: String) -> String {
    if e.contains("AUTH_FAILED") { "Nome utente o password sbagliati".into() }
    else if e.contains("TIMEOUT") { "Il server non risponde (forse è spento o pieno)".into() }
    else if e.contains("Cannot resolve") || e.contains("RESOLVE") { "Indirizzo del server non trovato".into() }
    else { e }
}

#[cfg(windows)]
pub fn down() -> Result<(), String> { imp::down_ovpn(); imp::down() }
#[cfg(not(windows))]
pub use imp::down;
pub use imp::{check, check_ovpn, is_up, up, up_ovpn};
