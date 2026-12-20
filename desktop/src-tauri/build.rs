fn main() {
    // Su Windows Varco chiede i permessi di amministratore all'avvio (una volta):
    // servono per accendere e spegnere il tunnel WireGuard senza altre richieste.
    let attrs = tauri_build::Attributes::new().windows_attributes(
        tauri_build::WindowsAttributes::new().app_manifest(include_str!("varco.exe.manifest")),
    );
    tauri_build::try_build(attrs).expect("tauri-build");
}
