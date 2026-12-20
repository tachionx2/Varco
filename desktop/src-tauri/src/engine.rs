//! Motore VPN: usa WireGuard ufficiale del sistema operativo.
//! - Linux: wg-quick tramite l'aiutante /usr/lib/varco/varco-wg (installato dal pacchetto, senza password)
//! - macOS: wg-quick di Homebrew tramite l'aiutante installato al primo uso (una sola richiesta di password)
//! - Windows: servizio tunnel di WireGuard per Windows (Varco gira già come amministratore)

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
    pub fn up(conf: &str) -> Result<(), String> { helper(&["up"], Some(conf)).map(|_| ()) }
    pub fn down() -> Result<(), String> { helper(&["down"], None).map(|_| ()) }
    pub fn is_up() -> bool { std::path::Path::new("/sys/class/net/varco").exists() }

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

    pub fn up(conf: &str) -> Result<(), String> { helper(&["up"], Some(conf)).map(|_| ()) }
    pub fn down() -> Result<(), String> { helper(&["down"], None).map(|_| ()) }
    pub fn is_up() -> bool { std::path::Path::new("/var/run/wireguard/varco.name").exists() }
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

    fn conf_path() -> PathBuf {
        let base = std::env::var("ProgramData").unwrap_or_else(|_| r"C:\ProgramData".into());
        PathBuf::from(base).join("Varco").join(format!("{}.conf", TUNNEL))
    }

    pub fn up(conf: &str) -> Result<(), String> {
        let exe = wireguard_exe().ok_or("WireGuard per Windows non è installato")?;
        let _ = down();
        let p = conf_path();
        std::fs::create_dir_all(p.parent().unwrap()).map_err(|e| e.to_string())?;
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

    pub fn is_up() -> bool { service_state().map_or(false, |s| s.contains("RUNNING")) }
}

pub use imp::{check, down, is_up, up};
