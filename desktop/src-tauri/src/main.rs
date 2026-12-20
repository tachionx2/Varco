// Varco per Windows, macOS e Linux.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod core;
mod engine;
mod net;

use crate::core::{build_config, data_file, now_ms, parse_server, Settings};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Status { Off, Connecting, On, Paused, Error }

#[derive(Clone, Serialize)]
pub struct ServerView { id: String, name: String, country: String, city: String, host: String, tor: bool }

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
}

struct Inner {
    settings: Settings,
    path: PathBuf,
    status: Status,
    error: Option<String>,
    ip: Option<net::IpInfo>,
    checking: bool,
    verify_gen: u64,
}

#[derive(Clone)]
pub struct Ctrl(Arc<Mutex<Inner>>, Arc<Mutex<()>>);

type Notify = Box<dyn Fn(&UiState) + Send + Sync>;
static NOTIFY: OnceLock<Notify> = OnceLock::new();

impl Ctrl {
    pub fn new(dir: PathBuf) -> Ctrl {
        let path = data_file(&dir);
        let settings = Settings::load(&path);
        let status = if settings.want_connected && settings.paused_until > now_ms() {
            Status::Paused
        } else if engine::is_up() {
            Status::On
        } else {
            Status::Off
        };
        let c = Ctrl(
            Arc::new(Mutex::new(Inner { settings, path, status, error: None, ip: None, checking: false, verify_gen: 0 })),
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
            }).collect(),
            selected: i.settings.selected_server().map(|s| s.id.clone()),
            adblock: i.settings.adblock,
            paused_until: i.settings.paused_until,
            engine_problem: engine::check().err(),
            os: std::env::consts::OS,
        })
    }

    fn notify(&self) {
        if let Some(n) = NOTIFY.get() { n(&self.state()); }
    }

    // ------------------------------------------------------------ azioni
    pub fn connect(&self) -> Result<(), String> {
        let _op = self.1.lock().unwrap_or_else(|e| e.into_inner());
        engine::check()?;
        let (conf, has) = self.with(|i| {
            let s = i.settings.selected_server().cloned();
            (s.as_ref().map(|s| build_config(s, i.settings.adblock)), s.is_some())
        });
        if !has {
            return Err("Aggiungi prima un server".into());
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
        match engine::up(&conf.unwrap()) {
            Ok(()) => {
                self.with(|i| i.status = Status::On);
                self.notify();
                self.verify();
                Ok(())
            }
            Err(e) => {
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
        std::thread::spawn(move || loop {
            std::thread::sleep(Duration::from_secs(1));
            let (paused_done, status) = c.with(|i| (i.status == Status::Paused && i.settings.paused_until <= now_ms(), i.status));
            if paused_done {
                let _ = c.connect();
            } else if status == Status::On && !engine::is_up() {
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
                        i.error = Some("Il server non risponde. Controlla che sia acceso e che la porta UDP 51820 sia aperta.".into());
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
        self.with(|i| i.settings.upsert(vec![s]));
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
        self.connect()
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
        let was_selected = self.with(|i| {
            let was = i.settings.selected_server().map_or(false, |s| s.id == id);
            i.settings.servers.retain(|s| s.id != id);
            if was { i.settings.selected = i.settings.servers.first().map(|s| s.id.clone()); }
            was
        });
        self.save();
        if was_selected && self.with(|i| i.status != Status::Off) { let _ = self.disconnect(); }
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
    }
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
    fn open_link(which: String) -> Result<(), String> {
        let url = match which.as_str() {
            "wireguard-windows" => "https://download.wireguard.com/windows-client/wireguard-installer.exe",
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
                set_adblock, refresh_ip, open_link
            ])
            .run(tauri::generate_context!())
            .expect("avvio di Varco");
    }
}

// ================================================================== riga di comando (test automatici)
fn cli(args: &[String]) -> i32 {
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
        _ => Err("comandi: import FILE | connect | disconnect | pause MIN | adblock on|off | wait on|off|error SEC | state".into()),
    };
    match r {
        Ok(m) => { println!("{}", m); 0 }
        Err(e) => { eprintln!("{}", e); 1 }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.first().map(String::as_str) == Some("--cli") {
        std::process::exit(cli(&args[1..]));
    }
    gui::run(None);
}
