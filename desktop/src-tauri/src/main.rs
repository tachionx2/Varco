// Varco per Windows, macOS e Linux.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod cloud;
mod core;
mod engine;
mod net;
mod ovpn;
mod vpngate;

use crate::core::{build_config, data_file, now_ms, parse_server, Settings};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Status { Off, Connecting, On, Paused, Error }

#[derive(Clone, Serialize)]
pub struct ServerView {
    id: String, name: String, country: String, city: String, host: String, tor: bool,
    kind: String, source: String, needs_auth: bool, user: String, has_pass: bool, panel: bool,
}

#[derive(Clone, Serialize)]
pub struct UiState {
    status: Status,
    error: Option<String>,
    ip: Option<net::IpInfo>,
    checking: bool,
    servers: Vec<ServerView>,
    selected: Option<String>,
    adblock: bool,
    paused_until: u64,
    engine_problem: Option<String>,
    os: &'static str,
    /// passo in corso per i server a ore o i tentativi sui server gratuiti
    progress: Option<String>,
    has_vultr_key: bool,
}

struct Inner {
    settings: Settings,
    path: PathBuf,
    status: Status,
    error: Option<String>,
    ip: Option<net::IpInfo>,
    checking: bool,
    verify_gen: u64,
    progress: Option<String>,
    gates: Vec<vpngate::Gate>,
    regions: Vec<cloud::Region>,
    dir: PathBuf,
}

#[derive(Clone)]
pub struct Ctrl(Arc<Mutex<Inner>>, Arc<Mutex<()>>);

type Notify = Box<dyn Fn(&UiState) + Send + Sync>;
static NOTIFY: OnceLock<Notify> = OnceLock::new();

impl Ctrl {
    pub fn new(dir: PathBuf) -> Ctrl {
        let path = data_file(&dir);
        let data_dir = dir.clone();
        let settings = Settings::load(&path);
        let status = if settings.want_connected && settings.paused_until > now_ms() {
            Status::Paused
        } else if engine::is_up() {
            Status::On
        } else {
            Status::Off
        };
        let c = Ctrl(
            Arc::new(Mutex::new(Inner {
                settings, path, status, error: None, ip: None, checking: false, verify_gen: 0,
                progress: None, gates: vec![], regions: vec![], dir: data_dir,
            })),
            Arc::new(Mutex::new(())),
        );
        c.start_ticker();
        c
    }

    fn with<R>(&self, f: impl FnOnce(&mut Inner) -> R) -> R {
        let mut g = self.0.lock().unwrap_or_else(|e| e.into_inner());
        f(&mut g)
    }

    fn save(&self) {
        self.with(|i| { let _ = i.settings.save(&i.path); });
    }

    pub fn state(&self) -> UiState {
        self.with(|i| UiState {
            status: i.status,
            error: i.error.clone(),
            ip: i.ip.clone(),
            checking: i.checking,
            servers: i.settings.servers.iter().map(|s| ServerView {
                id: s.id.clone(), name: s.name.clone(), country: s.country.clone(), city: s.city.clone(),
                host: crate::core::endpoint_host(&s.config).unwrap_or_default(),
                tor: s.tor,
                kind: if s.is_ovpn() { "ovpn".into() } else { "wg".into() },
                source: s.source.clone(),
                needs_auth: s.needs_auth(),
                user: s.user.clone(),
                has_pass: !s.pass.is_empty(),
                panel: !s.is_ovpn() && s.source.is_empty() && s.panel_gateway().is_some(),
            }).collect(),
            selected: i.settings.selected_server().map(|s| s.id.clone()),
            adblock: i.settings.adblock,
            paused_until: i.settings.paused_until,
            engine_problem: match i.settings.selected_server() {
                Some(s) if s.is_ovpn() => engine::check_ovpn().err(),
                _ => engine::check().err(),
            },
            os: std::env::consts::OS,
            progress: i.progress.clone(),
            has_vultr_key: !i.settings.vultr_key.is_empty(),
        })
    }

    fn notify(&self) {
        if let Some(n) = NOTIFY.get() { n(&self.state()); }
    }

    // ------------------------------------------------------------ azioni
    pub fn connect(&self) -> Result<(), String> {
        let _op = self.1.lock().unwrap_or_else(|e| e.into_inner());
        let (srv, adblock) = self.with(|i| (i.settings.selected_server().cloned(), i.settings.adblock));
        let Some(srv) = srv else { return Err("Aggiungi prima un server".into()) };
        if srv.is_ovpn() {
            engine::check_ovpn()?;
            if srv.needs_auth() && srv.user.is_empty() {
                let msg = "Questo server chiede nome utente e password: aprilo dall'elenco con ✎ e inseriscili.".to_string();
                self.with(|i| { i.error = Some(msg.clone()); i.status = Status::Off; });
                self.notify();
                return Err(msg);
            }
        } else {
            engine::check()?;
        }
        self.with(|i| {
            i.status = Status::Connecting;
            i.error = None;
            i.ip = None;
            i.settings.want_connected = true;
            i.settings.paused_until = 0;
        });
        self.save();
        self.notify();
        let res = if srv.is_ovpn() {
            let dns: Vec<&str> = core::ADBLOCK_DNS.split(',').map(str::trim).collect();
            // Server gratuiti: profilo di sconosciuti (regole rigide) e DNS anti-pubblicità.
            // VPN di lavoro/università: resta il loro DNS, che serve per i nomi interni.
            let free = srv.source == "vpngate";
            engine::up_ovpn(&ovpn::prepare(&srv.config, &srv.user, &srv.pass, (adblock && free).then_some(&dns[..]), free))
        } else {
            engine::up(&build_config(&srv, adblock))
        };
        match res {
            Ok(()) => {
                self.with(|i| i.status = Status::On);
                self.notify();
                self.verify();
                Ok(())
            }
            Err(e) => {
                // i server gratuiti rispondono "accesso rifiutato" quando sono pieni
                let e = if srv.source == "vpngate" && e.contains("password") { "questo server gratuito è pieno o limitato".to_string() } else { e };
                let msg = format!("Connessione non riuscita: {}", e);
                self.with(|i| { i.status = Status::Off; i.error = Some(msg.clone()); i.settings.want_connected = false; });
                self.save();
                self.notify();
                Err(msg)
            }
        }
    }

    pub fn disconnect(&self) -> Result<(), String> {
        let _op = self.1.lock().unwrap_or_else(|e| e.into_inner());
        let r = engine::down();
        self.with(|i| {
            i.settings.want_connected = false;
            i.settings.paused_until = 0;
            i.status = if engine::is_up() { Status::Error } else { Status::Off };
            i.error = r.as_ref().err().map(|e| format!("Non riesco a spegnere la VPN: {}", e));
            i.ip = None;
        });
        self.save();
        self.notify();
        self.cleanup_cloud(None);
        self.refresh_ip();
        r
    }

    pub fn pause(&self, minutes: u64) -> Result<(), String> {
        let _op = self.1.lock().unwrap_or_else(|e| e.into_inner());
        engine::down()?;
        self.with(|i| {
            i.settings.paused_until = now_ms() + minutes.clamp(1, 24 * 60) * 60_000;
            i.settings.want_connected = true;
            i.status = Status::Paused;
            i.error = None;
            i.ip = None;
        });
        self.save();
        self.notify();
        self.refresh_ip();
        Ok(())
    }

    /// Controlla ogni secondo: fine pausa e tunnel caduto dall'esterno.
    fn start_ticker(&self) {
        let c = self.clone();
        std::thread::spawn(move || for n in 0u64.. {
            std::thread::sleep(Duration::from_secs(1));
            let (paused_done, status) = c.with(|i| (i.status == Status::Paused && i.settings.paused_until <= now_ms(), i.status));
            if paused_done {
                let _ = c.connect();
            // il controllo del tunnel ogni 3 secondi basta (su Windows avvia un programma di sistema)
            } else if status == Status::On && n % 3 == 0 && !engine::is_up() {
                // spento da fuori (altra VPN, servizio fermato): lo segnalo invece di fingere di essere protetti
                c.with(|i| { i.status = Status::Error; i.error = Some("La VPN si è spenta. Tocca Riprova per riattivarla.".into()); i.ip = None; });
                c.notify();
            }
        });
    }

    /// Dopo la connessione verifico che internet passi davvero dal server.
    fn verify(&self) {
        let c = self.clone();
        let gen = self.with(|i| { i.verify_gen += 1; i.checking = true; i.verify_gen });
        std::thread::spawn(move || {
            let mut info = None;
            for wait in [800u64, 2000, 3000, 4000] {
                std::thread::sleep(Duration::from_millis(wait));
                if c.with(|i| i.verify_gen != gen) { return; }
                info = net::my_ip();
                if info.is_some() { break; }
            }
            c.with(|i| {
                if i.verify_gen != gen || !(i.status == Status::On || i.status == Status::Error) { return; }
                i.checking = false;
                match info {
                    Some(ip) => { i.ip = Some(ip); i.error = None; i.status = Status::On; }
                    None => {
                        i.ip = None;
                        i.status = Status::Error;
                        let ovpn = i.settings.selected_server().map_or(false, |s| s.is_ovpn());
                        i.error = Some(if ovpn { "Il server non lascia passare internet. Scegline un altro.".into() }
                            else { "Il server non risponde. Controlla che sia acceso e che la porta UDP 51820 sia aperta.".into() });
                    }
                }
            });
            c.notify();
        });
    }

    pub fn refresh_ip(&self) {
        if matches!(self.with(|i| i.status), Status::On | Status::Error) { return self.verify(); }
        let c = self.clone();
        let gen = self.with(|i| { i.verify_gen += 1; i.checking = true; i.verify_gen });
        self.notify();
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(400));
            let info = net::my_ip();
            c.with(|i| { if i.verify_gen == gen { i.ip = info; i.checking = false; } });
            c.notify();
        });
    }

    // ------------------------------------------------------------ server e impostazioni
    pub fn add_text(&self, text: &str, fallback: &str) -> Result<String, String> {
        let s = parse_server(text, fallback)?;
        let name = s.name.clone();
        let needs_geo = s.country.is_empty();
        let cfg = s.config.clone();
        // il server appena aggiunto diventa quello scelto (l'utente l'ha aggiunto per usarlo)
        self.with(|i| {
            i.settings.upsert(vec![s]);
            i.settings.selected = i.settings.servers.iter().find(|x| x.config.trim() == cfg.trim()).map(|x| x.id.clone());
        });
        self.save();
        self.notify();
        if needs_geo {
            let c = self.clone();
            std::thread::spawn(move || {
                let Some(host) = crate::core::endpoint_host(&cfg) else { return };
                if let Some((cc, city)) = net::locate(&host) {
                    c.with(|i| {
                        if let Some(sv) = i.settings.servers.iter_mut().find(|x| x.config == cfg) {
                            sv.country = cc;
                            if sv.city.is_empty() { sv.city = city; }
                        }
                    });
                    c.save();
                    c.notify();
                }
            });
        }
        Ok(name)
    }

    pub fn select(&self, id: &str) -> Result<(), String> {
        self.with(|i| i.settings.selected = Some(id.to_string()));
        self.save();
        self.notify();
        let r = self.connect();
        self.cleanup_cloud(Some(id));
        r
    }

    pub fn rename(&self, id: &str, name: &str, country: &str) {
        self.with(|i| if let Some(s) = i.settings.servers.iter_mut().find(|s| s.id == id) {
            if !name.trim().is_empty() { s.name = name.trim().chars().take(60).collect(); }
            let cc = country.trim().to_uppercase();
            if cc.is_empty() || (cc.len() == 2 && cc.chars().all(|c| c.is_ascii_uppercase())) { s.country = cc; }
        });
        self.save();
        self.notify();
    }

    pub fn delete(&self, id: &str) {
        let cloud_id = self.with(|i| i.settings.servers.iter().find(|s| s.id == id && s.source == "cloud").map(|s| s.cloud_id.clone()));
        let was_selected = self.with(|i| {
            let was = i.settings.selected_server().map_or(false, |s| s.id == id);
            i.settings.servers.retain(|s| s.id != id);
            if was { i.settings.selected = i.settings.servers.first().map(|s| s.id.clone()); }
            was
        });
        self.save();
        if was_selected && self.with(|i| i.status != Status::Off) { let _ = self.disconnect(); }
        if let Some(cid) = cloud_id.filter(|c| !c.is_empty()) { if let Some(v) = self.vultr() { let _ = v.delete(&cid); } }
        self.notify();
    }

    pub fn set_credentials(&self, id: &str, user: &str, pass: Option<&str>) {
        self.with(|i| if let Some(s) = i.settings.servers.iter_mut().find(|s| s.id == id) {
            s.user = user.trim().chars().filter(|c| !c.is_control()).take(200).collect();
            if let Some(p) = pass { s.pass = p.chars().filter(|c| !c.is_control()).take(200).collect(); }
            if s.user.is_empty() { s.pass.clear(); }
        });
        self.save();
        self.notify();
    }

    fn progress(&self, p: Option<String>) {
        self.with(|i| i.progress = p);
        self.notify();
    }

    // ------------------------------------------------------------ server gratuiti (VPN Gate)
    pub fn gate_list(&self, force: bool) -> Result<Vec<vpngate::Gate>, String> {
        let dir = self.with(|i| i.dir.clone());
        let l = vpngate::list(&dir, force)?;
        self.with(|i| i.gates = l.clone());
        Ok(l)
    }

    /// Collega a un server gratuito; se non risponde prova da solo altri due dello stesso paese.
    pub fn gate_connect(&self, ip: &str) -> Result<(), String> {
        let gates = self.with(|i| i.gates.clone());
        let Some(first) = gates.iter().find(|g| g.ip == ip).cloned() else { return Err("Server non più in elenco: aggiorna".into()) };
        // candidati: quello scelto e i migliori dello stesso paese; scarto subito quelli che non rispondono
        let mut cands = vec![first.clone()];
        cands.extend(gates.iter().filter(|g| g.country == first.country && g.ip != first.ip).take(7).cloned());
        self.with(|i| { i.status = Status::Connecting; i.error = None; });
        self.progress(Some("Cerco un server che risponde…".into()));
        let mut tries = vpngate::alive(&cands);
        if tries.is_empty() { tries = cands; }
        tries.truncate(4);
        self.progress(None);
        let mut last = String::new();
        for (n, g) in tries.iter().enumerate() {
            if n > 0 { self.progress(Some(format!("Il server non risponde, provo un altro server ({}/{})…", n + 1, tries.len()))); }
            let s = g.to_server();
            let id = s.id.clone();
            let existed = self.with(|i| i.settings.servers.iter().any(|x| x.id == id));
            self.with(|i| {
                i.settings.servers.retain(|x| x.id != id);
                i.settings.servers.push(s);
                i.settings.selected = Some(id.clone());
            });
            self.save();
            match self.connect() {
                Ok(()) => { self.progress(None); self.cleanup_cloud(Some(&id)); return Ok(()); }
                Err(e) => {
                    last = e;
                    if !existed { self.with(|i| i.settings.servers.retain(|x| x.id != id)); self.save(); }
                }
            }
        }
        self.progress(None);
        let msg = format!("Nessun server gratuito di questo paese ha risposto ({}). Riprova o scegline un altro.", last.trim_start_matches("Connessione non riuscita: "));
        self.with(|i| { i.error = Some(msg.clone()); i.status = Status::Off; if i.settings.servers.iter().all(|s| Some(&s.id) != i.settings.selected.as_ref()) { i.settings.selected = i.settings.servers.first().map(|s| s.id.clone()); } });
        self.save();
        self.notify();
        Err(msg)
    }

    // ------------------------------------------------------------ Tor sopra la VPN: paese di uscita
    fn gateway(&self) -> Result<String, String> {
        self.with(|i| i.settings.selected_server().and_then(|s| s.panel_gateway())).ok_or_else(|| "Nessun server con pannello".to_string())
    }

    pub fn tor_info(&self) -> Result<serde_json::Value, String> {
        let gw = self.gateway()?;
        let cur = net::panel(&gw, "/tor", false)?;
        let countries = net::panel(&gw, "/tor/countries", false).map(|v| v["countries"].clone()).unwrap_or(serde_json::json!({}));
        Ok(serde_json::json!({"exit": cur["exit"], "running": cur["running"], "countries": countries}))
    }

    pub fn set_tor_exit(&self, cc: &str) -> Result<(), String> {
        let gw = self.gateway()?;
        let cc = cc.trim().to_uppercase();
        net::panel(&gw, &format!("/tor?exit={}", if cc.is_empty() { "auto" } else { &cc }), true)
            .map_err(|e| format!("Il server non ha risposto: {}. Rilancia una volta install.sh sul server per attivare questa funzione.", e))?;
        self.with(|i| {
            let sel = i.settings.selected_server().map(|s| s.id.clone());
            if let Some(s) = i.settings.servers.iter_mut().find(|s| Some(&s.id) == sel.as_ref()) {
                s.country = cc.clone();
                s.city = if cc.is_empty() { "Uscita Tor: automatica".into() } else { format!("Uscita Tor: {}", cc) };
            }
            i.ip = None;
        });
        self.save();
        self.notify();
        std::thread::sleep(Duration::from_secs(6)); // Tor costruisce i nuovi percorsi
        self.verify();
        Ok(())
    }

    // ------------------------------------------------------------ server a ore (Vultr)
    fn vultr(&self) -> Option<cloud::Vultr> {
        let key = self.with(|i| i.settings.vultr_key.clone());
        let base = vultr_base();
        (!key.is_empty()).then(|| cloud::Vultr::new(&key, &base))
    }

    pub fn set_vultr_key(&self, key: &str) -> Result<Vec<cloud::Region>, String> {
        let key = key.trim().to_string();
        if key.is_empty() {
            self.with(|i| { i.settings.vultr_key.clear(); i.regions.clear(); });
            self.save();
            self.notify();
            return Ok(vec![]);
        }
        let base = vultr_base();
        let regions = cloud::Vultr::new(&key, &base).regions()?;
        self.with(|i| { i.settings.vultr_key = key; i.regions = regions.clone(); });
        self.save();
        self.notify();
        Ok(regions)
    }

    pub fn cloud_regions(&self) -> Result<Vec<cloud::Region>, String> {
        let cached = self.with(|i| i.regions.clone());
        if !cached.is_empty() { return Ok(cached); }
        let r = self.vultr().ok_or("Inserisci prima la chiave API di Vultr")?.regions()?;
        self.with(|i| i.regions = r.clone());
        Ok(r)
    }

    /// Server a ore ancora accesi che Varco non sta usando (es. dopo un blocco del computer).
    pub fn cloud_orphans(&self) -> Result<Vec<(String, String)>, String> {
        let v = self.vultr().ok_or("nessuna chiave")?;
        let in_use: Vec<String> = self.with(|i| i.settings.servers.iter().filter(|s| s.source == "cloud").map(|s| s.cloud_id.clone()).collect());
        Ok(v.running()?.into_iter().filter(|(id, _)| !in_use.contains(id)).collect())
    }

    pub fn cloud_delete(&self, cid: &str) -> Result<(), String> { self.vultr().ok_or("nessuna chiave")?.delete(cid) }

    pub fn start_cloud(&self, region: &str) -> Result<(), String> {
        let v = self.vultr().ok_or("Inserisci prima la chiave API di Vultr")?;
        let r = self.cloud_regions()?.into_iter().find(|r| r.id == region).ok_or("Città non disponibile")?;
        let fail = |c: &Ctrl, msg: String, cid: Option<&str>| -> Result<(), String> {
            if let Some(id) = cid { if v.delete(id).is_ok() { c.with(|i| i.settings.pending_cloud.clear()); c.save(); } }
            c.with(|i| { i.progress = None; i.error = Some(msg.clone()); if i.status == Status::Connecting { i.status = Status::Off; } });
            c.notify();
            Err(msg)
        };
        self.with(|i| i.error = None);
        self.progress(Some(format!("Creo il tuo server a {}…", r.city)));
        let start = match v.create(&r) { Ok(s) => s, Err(e) => return fail(self, e, None) };
        self.with(|i| i.settings.pending_cloud = start.id.clone());
        self.save();
        let mut ip = None;
        for _ in 0..60 {
            std::thread::sleep(Duration::from_secs(4));
            match v.ip(&start.id) { Ok(Some(a)) => { ip = Some(a); break; } Ok(None) => {}, Err(e) => return fail(self, e, Some(&start.id)) }
        }
        let Some(ip) = ip else { return fail(self, "Vultr non ha acceso il server in tempo (il costo è già annullato).".into(), Some(&start.id)) };
        self.progress(Some("Configuro il server (circa un minuto)…".into()));
        let mut ok = false;
        for _ in 0..120 {
            if cloud::ready(&ip) { ok = true; break; }
            std::thread::sleep(Duration::from_secs(3));
        }
        if !ok { return fail(self, "Il server non ha finito di configurarsi: l'ho cancellato, riprova.".into(), Some(&start.id)) }
        let dns = if self.with(|i| i.settings.adblock) { core::ADBLOCK_DNS } else { core::DEFAULT_DNS };
        let mut s = match parse_server(&cloud::profile(&start, &ip, &r, dns), &r.city) { Ok(s) => s, Err(e) => return fail(self, e, Some(&start.id)) };
        s.source = "cloud".into();
        s.cloud_id = start.id.clone();
        let id = s.id.clone();
        self.with(|i| { i.settings.servers.push(s); i.settings.selected = Some(id.clone()); i.settings.pending_cloud.clear(); i.progress = None; });
        self.save();
        self.notify();
        let res = self.connect();
        self.cleanup_cloud(Some(&id));
        res
    }

    /// Cancella i server a ore non in uso (si pagano solo mentre esistono).
    fn cleanup_cloud(&self, keep: Option<&str>) {
        let gone: Vec<(String, String)> = self.with(|i| {
            let connected_id = (i.status != Status::Off).then(|| i.settings.selected.clone()).flatten();
            i.settings.servers.iter()
                .filter(|s| s.source == "cloud" && Some(s.id.as_str()) != keep && Some(&s.id) != connected_id.as_ref())
                .map(|s| (s.id.clone(), s.cloud_id.clone())).collect()
        });
        if gone.is_empty() { return; }
        let v = self.vultr();
        let mut removed = vec![];
        for (id, cid) in gone {
            let ok = cid.is_empty() || v.as_ref().map_or(false, |v| v.delete(&cid).is_ok());
            if ok { removed.push(id); }
        }
        self.with(|i| {
            i.settings.servers.retain(|s| !removed.contains(&s.id));
            if i.settings.selected.as_ref().map_or(false, |id| removed.contains(id)) { i.settings.selected = i.settings.servers.first().map(|s| s.id.clone()); }
        });
        self.save();
        self.notify();
    }

    pub fn set_adblock(&self, on: bool) -> Result<(), String> {
        self.with(|i| i.settings.adblock = on);
        self.save();
        self.notify();
        if matches!(self.with(|i| i.status), Status::On | Status::Error) { self.connect() } else { Ok(()) }
    }

    /// All'avvio: se l'utente voleva la VPN accesa (es. dopo un riavvio), la riaccendo.
    pub fn startup(&self) {
        let (want, paused, up) = self.with(|i| (i.settings.want_connected, i.settings.paused_until > now_ms(), engine::is_up()));
        if want && !paused && !up && self.with(|i| !i.settings.servers.is_empty()) {
            let c = self.clone();
            std::thread::spawn(move || { let _ = c.connect(); });
        } else if up {
            self.verify();
        } else {
            self.refresh_ip();
        }
        if !want || paused {
            let c = self.clone();
            std::thread::spawn(move || c.cleanup_cloud(None));
        }
        // server a ore rimasto a metà (Varco chiuso durante la creazione): lo cancello, altrimenti costerebbe
        let pending = self.with(|i| i.settings.pending_cloud.clone());
        if !pending.is_empty() {
            let c = self.clone();
            std::thread::spawn(move || {
                if let Some(v) = c.vultr() { if v.delete(&pending).is_ok() { c.with(|i| i.settings.pending_cloud.clear()); c.save(); } }
            });
        }
    }
}

fn vultr_base() -> String {
    std::env::var("VARCO_VULTR_BASE").ok().filter(|s| !s.is_empty()).unwrap_or_else(|| "https://api.vultr.com".into())
}

// ================================================================== interfaccia (Tauri)
mod gui {
    use super::*;
    use tauri::image::Image;
    use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
    use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
    use tauri::{AppHandle, Emitter, Manager, State, WindowEvent};

    fn bg(c: &Ctrl, f: impl FnOnce(Ctrl) + Send + 'static) {
        let c = c.clone();
        std::thread::spawn(move || f(c));
    }

    #[tauri::command]
    fn get_state(c: State<Ctrl>) -> UiState { c.state() }
    #[tauri::command]
    fn connect(c: State<Ctrl>) { bg(&c, |c| { let _ = c.connect(); }) }
    #[tauri::command]
    fn disconnect(c: State<Ctrl>) { bg(&c, |c| { let _ = c.disconnect(); }) }
    #[tauri::command]
    fn pause(c: State<Ctrl>, minutes: u64) { bg(&c, move |c| { let _ = c.pause(minutes); }) }
    #[tauri::command]
    fn select_server(c: State<Ctrl>, id: String) { bg(&c, move |c| { let _ = c.select(&id); }) }
    #[tauri::command]
    fn add_server(c: State<Ctrl>, text: String, name: String) -> Result<String, String> { c.add_text(&text, &name) }
    #[tauri::command]
    fn rename_server(c: State<Ctrl>, id: String, name: String, country: String) { c.rename(&id, &name, &country) }
    #[tauri::command]
    fn delete_server(c: State<Ctrl>, id: String) { bg(&c, move |c| c.delete(&id)) }
    #[tauri::command]
    fn set_adblock(c: State<Ctrl>, on: bool) { bg(&c, move |c| { let _ = c.set_adblock(on); }) }
    #[tauri::command]
    fn refresh_ip(c: State<Ctrl>) { c.refresh_ip() }
    #[tauri::command]
    fn set_credentials(c: State<Ctrl>, id: String, user: String, pass: Option<String>) { c.set_credentials(&id, &user, pass.as_deref()) }
    #[tauri::command]
    async fn gate_list(c: State<'_, Ctrl>, force: bool) -> Result<Vec<vpngate::Gate>, String> { c.gate_list(force) }
    #[tauri::command]
    fn gate_connect(c: State<Ctrl>, ip: String) { bg(&c, move |c| { let _ = c.gate_connect(&ip); }) }
    #[tauri::command]
    async fn tor_info(c: State<'_, Ctrl>) -> Result<serde_json::Value, String> { c.tor_info() }
    #[tauri::command]
    async fn set_tor_exit(c: State<'_, Ctrl>, cc: String) -> Result<(), String> { c.set_tor_exit(&cc) }
    #[tauri::command]
    async fn set_vultr_key(c: State<'_, Ctrl>, key: String) -> Result<Vec<cloud::Region>, String> { c.set_vultr_key(&key) }
    #[tauri::command]
    async fn cloud_regions(c: State<'_, Ctrl>) -> Result<Vec<cloud::Region>, String> { c.cloud_regions() }
    #[tauri::command]
    async fn cloud_orphans(c: State<'_, Ctrl>) -> Result<Vec<(String, String)>, String> { c.cloud_orphans() }
    #[tauri::command]
    async fn cloud_delete(c: State<'_, Ctrl>, id: String) -> Result<(), String> { c.cloud_delete(&id) }
    #[tauri::command]
    fn start_cloud(c: State<Ctrl>, region: String) { bg(&c, move |c| { let _ = c.start_cloud(&region); }) }
    #[tauri::command]
    fn open_link(which: String) -> Result<(), String> {
        let url = match which.as_str() {
            "wireguard-windows" => "https://download.wireguard.com/windows-client/wireguard-installer.exe",
            "openvpn-windows" => "https://openvpn.net/community-downloads/",
            "vultr" => "https://www.vultr.com/",
            "vultr-api" => "https://my.vultr.com/settings/#settingsapi",
            "homebrew" => "https://brew.sh",
            "verify" => "https://ipleak.net",
            _ => return Err("link sconosciuto".into()),
        };
        open_url(url)
    }

    fn open_url(url: &str) -> Result<(), String> {
        #[cfg(windows)]
        let r = std::process::Command::new("rundll32").args(["url.dll,FileProtocolHandler", url]).spawn();
        #[cfg(target_os = "macos")]
        let r = std::process::Command::new("open").arg(url).spawn();
        #[cfg(target_os = "linux")]
        let r = std::process::Command::new("xdg-open").arg(url).spawn();
        r.map(|_| ()).map_err(|e| e.to_string())
    }

    fn show(app: &AppHandle) {
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.show();
            let _ = w.unminimize();
            let _ = w.set_focus();
        }
    }

    pub fn run(dir_override: Option<PathBuf>) {
        tauri::Builder::default()
            .setup(move |app| {
                let dir = dir_override.clone().unwrap_or_else(|| app.path().app_config_dir().expect("cartella dati"));
                let ctrl = Ctrl::new(dir);
                app.manage(ctrl.clone());

                let toggle = MenuItem::with_id(app, "toggle", "Connetti", true, None::<&str>)?;
                let p15 = MenuItem::with_id(app, "p15", "Pausa 15 minuti", true, None::<&str>)?;
                let p60 = MenuItem::with_id(app, "p60", "Pausa 1 ora", true, None::<&str>)?;
                let open = MenuItem::with_id(app, "show", "Apri Varco", true, None::<&str>)?;
                let quit = MenuItem::with_id(app, "quit", "Esci (spegne la VPN)", true, None::<&str>)?;
                let sep = PredefinedMenuItem::separator(app)?;
                let menu = Menu::with_items(app, &[&toggle, &p15, &p60, &sep, &open, &quit])?;

                let icons = [
                    (Status::Off, Image::from_bytes(include_bytes!("../icons/tray-off.png"))?),
                    (Status::On, Image::from_bytes(include_bytes!("../icons/tray-on.png"))?),
                    (Status::Paused, Image::from_bytes(include_bytes!("../icons/tray-paused.png"))?),
                    (Status::Error, Image::from_bytes(include_bytes!("../icons/tray-error.png"))?),
                ];
                let c_menu = ctrl.clone();
                TrayIconBuilder::with_id("main")
                    .icon(icons[0].1.clone())
                    .tooltip("Varco: non protetto")
                    .menu(&menu)
                    .show_menu_on_left_click(false)
                    .on_menu_event(move |app, ev| {
                        let c = c_menu.clone();
                        match ev.id.as_ref() {
                            "toggle" => bg(&c, |c| {
                                let s = c.state().status;
                                let _ = if s == Status::Off || s == Status::Paused { c.connect() } else { c.disconnect() };
                            }),
                            "p15" => bg(&c, |c| { let _ = c.pause(15); }),
                            "p60" => bg(&c, |c| { let _ = c.pause(60); }),
                            "show" => show(app),
                            "quit" => {
                                let _ = c.disconnect();
                                app.exit(0);
                            }
                            _ => {}
                        }
                    })
                    .on_tray_icon_event(|tray, ev| {
                        if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = ev {
                            show(tray.app_handle());
                        }
                    })
                    .build(app)?;

                let handle = app.handle().clone();
                let _ = NOTIFY.set(Box::new(move |st: &UiState| {
                    let _ = handle.emit("state", st.clone());
                    let st = st.clone();
                    let h2 = handle.clone();
                    let icons = icons.clone();
                    let toggle = toggle.clone();
                    let _ = handle.run_on_main_thread(move || {
                        let key = if st.status == Status::Connecting { Status::On } else { st.status };
                        if let Some(t) = h2.tray_by_id("main") {
                            if let Some((_, img)) = icons.iter().find(|(s, _)| *s == key) { let _ = t.set_icon(Some(img.clone())); }
                            let tip = match st.status {
                                Status::On => "Varco: protetto",
                                Status::Connecting => "Varco: connessione…",
                                Status::Paused => "Varco: in pausa",
                                Status::Error => "Varco: problema di connessione",
                                Status::Off => "Varco: non protetto",
                            };
                            let _ = t.set_tooltip(Some(tip));
                        }
                        let _ = toggle.set_text(if matches!(st.status, Status::Off | Status::Paused) { "Connetti" } else { "Disconnetti" });
                    });
                }));
                ctrl.notify();
                ctrl.startup();
                Ok(())
            })
            .on_window_event(|window, event| {
                // Chiudere la finestra la nasconde: Varco resta nell'area di notifica (e la pausa continua a contare).
                if let WindowEvent::CloseRequested { api, .. } = event {
                    let _ = window.hide();
                    api.prevent_close();
                }
            })
            .invoke_handler(tauri::generate_handler![
                get_state, connect, disconnect, pause, select_server, add_server, rename_server, delete_server,
                set_adblock, refresh_ip, open_link, set_credentials, gate_list, gate_connect, tor_info, set_tor_exit,
                set_vultr_key, cloud_regions, cloud_orphans, cloud_delete, start_cloud
            ])
            .run(tauri::generate_context!())
            .expect("avvio di Varco");
    }
}

// ================================================================== riga di comando (test automatici)
fn cli(args: &[String]) -> i32 {
    let (code, text) = match cli_run(args) { Ok(m) => (0, m), Err(e) => (1, e) };
    // Prove su Windows: risultato su file (OpenVPN resta acceso in sottofondo e terrebbe aperta la console)
    if let Ok(f) = std::env::var("VARCO_OUT") {
        let _ = std::fs::write(f, format!("{}\n{}", code, text));
    } else if code == 0 { println!("{}", text); } else { eprintln!("{}", text); }
    code
}

fn cli_run(args: &[String]) -> Result<String, String> {
    let dir = std::env::var("VARCO_DATA").map(PathBuf::from).unwrap_or_else(|_| std::env::temp_dir().join("varco-cli"));
    let c = Ctrl::new(dir);
    let r: Result<String, String> = match args.first().map(String::as_str) {
        Some("import") => std::fs::read_to_string(args.get(1).map(String::as_str).unwrap_or(""))
            .map_err(|e| e.to_string()).and_then(|t| c.add_text(&t, "Server")),
        Some("connect") => c.connect().map(|_| "connesso".into()),
        Some("disconnect") => c.disconnect().map(|_| "disconnesso".into()),
        Some("pause") => c.pause(args.get(1).and_then(|m| m.parse().ok()).unwrap_or(1)).map(|_| "in pausa".into()),
        Some("adblock") => c.set_adblock(args.get(1).map_or(true, |v| v == "on")).map(|_| "ok".into()),
        Some("wait") => {
            // attende lo stato indicato (on|off|error) per al massimo N secondi, stampando lo stato finale
            let want = args.get(1).cloned().unwrap_or_else(|| "on".into());
            let secs: u64 = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(60);
            c.refresh_ip();
            let mut st = c.state();
            for _ in 0..secs * 4 {
                st = c.state();
                let s = serde_json::to_value(st.status).unwrap();
                if s == want.as_str() && (want != "on" || st.ip.is_some()) { break; }
                std::thread::sleep(Duration::from_millis(250));
            }
            Ok(serde_json::to_string(&st).unwrap())
        }
        Some("state") => Ok(serde_json::to_string(&c.state()).unwrap()),
        Some("creds") => {
            let id = c.state().selected.unwrap_or_default();
            c.set_credentials(&id, args.get(1).map(String::as_str).unwrap_or(""), args.get(2).map(String::as_str));
            Ok("ok".into())
        }
        // solo per le prove automatiche: tratta il server scelto come un server gratuito (regole rigide, DNS anti-pubblicità)
        Some("mark-free") => {
            c.with(|i| { let sel = i.settings.selected_server().map(|s| s.id.clone()); if let Some(s) = i.settings.servers.iter_mut().find(|s| Some(&s.id) == sel.as_ref()) { s.source = "vpngate".into(); } });
            c.save();
            Ok("ok".into())
        }
        Some("gates") => c.gate_list(false).map(|l| {
            let mut cc: Vec<String> = l.iter().map(|g| g.country.clone()).collect();
            cc.dedup();
            format!("{} server, paesi: {}", l.len(), cc.join(" "))
        }),
        Some("gate") => {
            let l = c.gate_list(false)?;
            let want = args.get(1).cloned().unwrap_or_default().to_uppercase();
            let g = l.iter().find(|g| want.is_empty() || g.country == want).ok_or("nessun server per quel paese")?;
            c.gate_connect(&g.ip).map(|_| format!("collegato a {}", g.host))
        }
        Some("tor-exit") => c.set_tor_exit(args.get(1).map(String::as_str).unwrap_or("")).map(|_| "ok".into()),
        Some("tor-info") => c.tor_info().map(|v| v.to_string()),
        Some("cloud-key") => c.set_vultr_key(args.get(1).map(String::as_str).unwrap_or("")).map(|r| serde_json::to_string(&r).unwrap()),
        Some("cloud-start") => c.start_cloud(args.get(1).map(String::as_str).unwrap_or("")).map(|_| "connesso".into()),
        _ => Err("comandi: import FILE | connect | disconnect | pause MIN | adblock on|off | wait on|off|error SEC | state | creds U P | gates | gate CC | tor-exit CC | tor-info | cloud-key K | cloud-start REGIONE".into()),
    };
    r
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.first().map(String::as_str) == Some("--cli") {
        std::process::exit(cli(&args[1..]));
    }
    gui::run(None);
}
