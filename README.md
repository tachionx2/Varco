# Varco — VPN personale con blocco pubblicità

- **Estensione** per Chrome, Edge e Firefox (anche Firefox per Android)
- **App Android** (VPN di sistema WireGuard per tutte le app)
- **Script server** per creare il tuo server VPN su un VPS

- **App desktop** per Windows, macOS e Linux (VPN completa con WireGuard, icona nell'area di notifica)

In arrivo: VPN Gate e OpenVPN anche nell'app desktop, Tor da solo (senza server) nelle app, VPN di lavoro/università (OpenVPN/AnyConnect), iOS e Safari.
Come controllare che tutto funzioni: [docs/COME-VERIFICARE.md](docs/COME-VERIFICARE.md).

```
varco/
├── android/            app Android (Kotlin, Jetpack Compose, WireGuard)
├── desktop/            app Windows/macOS/Linux (Tauri: Rust + interfaccia web)
├── extension/          estensione (sorgenti in src/, pacchetti pronti in dist/)
├── server/install.sh   installa il tuo server su un VPS (proxy HTTPS + WireGuard)
├── tools/              rigenerazione liste pubblicità e icone
├── tests/              test automatici (unitari, Chrome, catena completa col server)
└── vendor/             liste EasyList usate per il blocco
```

## 1. Crea il tuo server (10 minuti, una volta per paese)

1. Noleggia un VPS con **Ubuntu 24.04** nel paese da cui vuoi "apparire" (Hetzner, OVH, Aruba Cloud, DigitalOcean, Vultr, Oracle Cloud free tier…). Basta il piano più piccolo.
2. Nel pannello del provider apri le porte **TCP 80**, **TCP 443** e **UDP 51820**.
3. Collegati via SSH e lancia:
   ```bash
   sudo bash install.sh --name "Milano 1"
   ```
4. Alla fine ottieni:
   - un **codice `varco1:…`** da incollare nell'estensione
   - un **QR WireGuard** per avere subito la VPN completa sul telefono o sul PC con l'app ufficiale WireGuard (gratis per Android, iOS, Windows, Mac e Linux)

Altri comandi: `--add-client telefono` (un profilo per ogni dispositivo), `--show` (rivedi i codici), `--uninstall`.
Il certificato HTTPS si rinnova da solo. Il server non tiene registri delle visite.

## 2. Installa l'estensione

| Browser | Come |
|---|---|
| Chrome / Edge / Brave | `chrome://extensions` → attiva *Modalità sviluppatore* → *Carica estensione non pacchettizzata* → cartella `extension/dist/chrome` |
| Firefox | `about:debugging` → *Questo Firefox* → *Carica componente aggiuntivo temporaneo* → `extension/dist/firefox/manifest.json` (per l'installazione permanente va firmata su addons.mozilla.org, gratis) |
| Firefox per Android | dopo la pubblicazione su addons.mozilla.org |

Poi apri il popup, tocca **Aggiungi il tuo primo server**, incolla il codice e premi il pulsante grande.

## 3. App Android

L'APK si scarica dalla release **android-latest** del repository, che si aggiorna a ogni modifica. Ogni versione viene compilata e **provata automaticamente** su un emulatore Android 14 collegato a un vero server WireGuard. Le prove coprono: connessione, blocco pubblicità DNS, app escluse, pausa con ripresa automatica, disconnessione e server irraggiungibile.

1. Sul telefono apri l'APK e consenti "Installa app sconosciute".
2. In Varco tocca **Aggiungi il tuo primo server** → **Inquadra il QR** e inquadra il QR mostrato da `install.sh`.
3. Tocca il pulsante grande e accetta la richiesta VPN di Android.

Funzioni:
- un tocco per connettere e scelta del server per paese
- pausa (5 min – 3 ore o a scelta) con ripresa automatica e notifica "Riprendi ora"
- blocco pubblicità in tutte le app tramite i DNS gratuiti di AdGuard
- app escluse dalla VPN (banca, lavoro)
- interruttore rapido nella tendina
- kill switch tramite "VPN sempre attiva" di Android
- importazione da QR, file `.conf` o testo: funziona anche con i profili WireGuard dell'ufficio o dell'università
- **OpenVPN integrato**: profili `.ovpn` del lavoro o dell'università, con nome utente e password facoltativi
- **Server gratuiti nel mondo** (rete VPN Gate): elenco per paese con ping e velocità; se un server è pieno, Varco ne prova da solo un altro dello stesso paese
- **Tor sopra la VPN**: i profili "· Tor" creati da `install.sh` compaiono nel gruppo 🧅

OpenVPN 2.6 è incluso come programma separato e non modificato (licenza GPLv2), compilato da `android/openvpn/build.sh`. Il codice di Varco resta proprietario.

La firma dell'APK è una chiave di prova (`android/keystore/varco-test.jks`), adatta all'installazione manuale. Prima di pubblicare sul Play Store va creata una chiave privata, da tenere fuori dal repository.

## 4. App desktop (Windows, macOS, Linux)

Gli installatori si scaricano dalla release **desktop-latest**.

| Sistema | File | Prima volta |
|---|---|---|
| Windows | `Varco_…_x64-setup.exe` | Varco ti chiede di installare **WireGuard per Windows** (gratuito, ufficiale) e si apre come amministratore |
| macOS | `Varco_…_universal.dmg` | Nel Terminale: `brew install wireguard-tools`. Al primo collegamento macOS chiede la password una sola volta |
| Linux | `.deb` (Ubuntu/Debian) o `.rpm` (Fedora) | Nessuna: il pacchetto installa tutto, senza richieste di password |

Aggiungi il server trascinando il file `.conf` creato da `install.sh` (in `/etc/wireguard/clients/` sul server) oppure incollandone il testo.
La finestra si chiude nell'area di notifica: da lì Connetti, Pausa 15 min / 1 ora ed Esci.

Le app non sono ancora firmate digitalmente:
- su Windows clicca "Ulteriori informazioni" → "Esegui comunque";
- su macOS fai clic destro sull'app → Apri.

Sicurezza: i comandi contenuti nei profili (`PostUp` e simili) vengono sempre ignorati.

## Cosa fa l'estensione

- **Connessione cifrata** al tuo server (HTTPS con password) e scelta del server per paese
- **Kill switch**: se il server cade, la navigazione si ferma invece di uscire in chiaro
- **Pausa** per 5 min, 15 min, 1 ora, 3 ore o un tempo a scelta, con ripresa automatica
- **Protezione WebRTC**: le videochiamate non rivelano il tuo IP vero
- **Blocco pubblicità e tracciamento** su tutti i siti (circa 49.000 domini da EasyList)
- **YouTube senza spot**: elimina gli spot dai dati del player prima che partano e, come riserva, salta in automatico quelli che arrivano comunque
- **Per singolo sito**, dal popup: pubblicità permessa (se il sito si blocca) e uso o meno della VPN (banca, intranet)
- **Tor**: usa Tor Browser o il servizio Tor installato sul computer
- Server manuali (HTTPS, SOCKS5, HTTP), backup e ripristino delle impostazioni

**Limiti onesti:**
- L'estensione protegge solo il browser. Per tutte le app servono WireGuard (subito) o l'app Varco (fase 2).
- RaiPlay e Mediaset Infinity a volte riconoscono gli IP dei datacenter.
- Nessuna VPN rende anonimi al 100%.
- YouTube cambia spesso i suoi sistemi, quindi il blocco degli spot va aggiornato nel tempo.

## Sviluppo e test

```bash
node tools/build-rules.mjs        # rigenera le regole da vendor/*.txt
node extension/build.mjs          # crea dist/chrome, dist/firefox e gli zip
node --test tests/core.test.mjs   # test unitari
python3 tests/e2e_chrome.py       # 28 test in Chrome reale con proxy di prova
python3 tests/e2e_server.py       # catena completa: Chrome → server installato da install.sh → internet
```

Per aggiornare le liste: scarica di nuovo `easylist_adservers.txt` ed `easyprivacy_trackingservers_general.txt` (salvato come `ep_general.txt`) da github.com/easylist/easylist dentro `vendor/`.

## Pubblicazione

- **Chrome Web Store**: 5 $ una tantum. **Edge Add-ons**: gratis. **Firefox (AMO)**: gratis.
- **Licenze**: il codice Varco è tuo. Le liste EasyList (`rules/ads.json` ne deriva) sono GPLv3 / CC BY-SA 3.0: cita "EasyList" nei crediti e lascia `ads.json` con la sua licenza. Puoi distribuire il prodotto gratis o a pagamento.
