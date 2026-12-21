# Come verificare che Varco funzioni davvero

Fai le prove prima **senza** VPN e poi **con** la VPN accesa, e confronta i risultati.

## 1. Il tuo indirizzo è cambiato? (VPN)
Apri **https://ipleak.net** (oppure https://browserleaks.com/ip).
- VPN spenta: vedi il tuo operatore (TIM, Vodafone, KPN, Ziggo…) e la tua città.
- VPN accesa: devi vedere **l'indirizzo e il paese del tuo server**, non il tuo operatore.

Nell'app Varco la riga sotto "Protetto" mostra lo stesso indirizzo: se compare, l'app ha già verificato che internet passa dal server.

## 2. Il DNS non "perde"? (DNS leak)
Sempre su **https://ipleak.net**, guarda la sezione *DNS Address*, oppure usa **https://dnsleaktest.com** → *Extended test*.
- Con "Blocca pubblicità" attivo devi vedere server **AdGuard**.
- Con il blocco spento devi vedere **Cloudflare** o **Quad9**.
- Se compare il tuo operatore, il DNS esce fuori dalla VPN: segnalamelo.

## 3. WebRTC non rivela il tuo IP reale? (browser)
Apri **https://browserleaks.com/webrtc**: non deve comparire il tuo indirizzo di casa. Nell'estensione la protezione è attiva di default; sul telefono ci pensa la VPN di sistema.

## 4. Le pubblicità sono bloccate?
Apri **https://d3ward.github.io/toolz/adblock.html**:
- VPN spenta: punteggio basso.
- App Varco con "Blocca pubblicità": punteggio alto.
- Estensione: punteggio ancora più alto, perché blocca anche dentro le pagine.

Prova poi un sito di giornale e un video su YouTube **nel browser** con l'estensione.

## 5. Il kill switch funziona?
- **Telefono:** Impostazioni → Rete → VPN → ingranaggio di Varco → attiva *VPN sempre attiva* e *Blocca connessioni senza VPN*. Poi in Varco scegli un server spento (o modifica la porta): internet si deve fermare del tutto, senza uscire in chiaro.
- **Estensione:** se il server non risponde, le pagine non si aprono e il popup mostra l'errore.

## 6. Dal lato server
Sul VPS lancia `sudo wg show`. Per il profilo del telefono devi vedere un *latest handshake* recente e i byte *transfer* che crescono mentre navighi. È la prova definitiva che il traffico passa da lì.

## 7. Tor (estensione nel browser)
1. Apri Tor Browser sul computer e lascialo aperto.
2. Nell'estensione aggiungi "Tor (Tor Browser)" dalle Impostazioni e selezionalo.
3. Apri **https://check.torproject.org**: deve dire *"Congratulations. This browser is configured to use Tor."*

L'IP cambierà paese a caso. Questo è normale: con Tor Browser non si sceglie il paese.

## 8. Tor da solo nell'app Android (nessun server)
1. Posizione → **Gratuiti nel mondo** → 🧅 **Tor · anonimato gratuito**. Il primo collegamento può richiedere fino a un minuto.
2. Apri **https://check.torproject.org** nel browser del telefono: deve dire *"Congratulations. This browser is configured to use Tor."*
3. Tocca **Paese di uscita di Tor** e scegli, per esempio, Germania: dopo qualche secondo l'indirizzo in alto mostra 🇩🇪.
4. Apri **https://ipleak.net**: nessun DNS del tuo operatore, e l'indirizzo è quello di Tor.

## 8. RaiPlay e servizi italiani
Con un server italiano, apri raiplay.it e un contenuto riservato all'Italia. Se si rifiuta di partire, il servizio ha riconosciuto l'indirizzo come datacenter: in quel caso conviene un provider di VPS italiano diverso.
