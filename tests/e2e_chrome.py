"""Test end-to-end dell'estensione in Chrome reale, con un proxy di prova locale.
Uso: python3 tests/e2e_chrome.py  (dopo node extension/build.mjs)
"""
import base64, json, os, select, socket, socketserver, sys, threading, time
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EXT = os.path.join(ROOT, "extension", "dist", "chrome")
UP = urlsplit(os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy") or "")
USER, PASS = "prova", "s3gr€to:x"
LOG = []
AUTH_STATE = {}
AUTH = "Basic " + base64.b64encode(f"{USER}:{PASS}".encode()).decode()

TEST_PAGE = b"""<!doctype html><html><body><h1 id=t>pagina via proxy</h1>
<ins class="adsbygoogle" id=ad style="display:block;width:300px;height:250px"></ins>
<img src="http://g.doubleclick.net/pixel.gif"><script src="http://pagead2.googlesyndication.com/x.js"></script>
</body></html>"""

YT_PAGE = b"""<!doctype html><html><body><div id=movie_player class="html5-video-player"><button class="ytp-skip-ad-button" onclick="window.skipped=1">Salta</button></div>
<div id=out></div><script>
var pad = 'x'.repeat(300);
var r = JSON.parse('{"adPlacements":[1],"playerAds":[2],"adSlots":[3],"videoDetails":{"title":"ok"},"p":"' + pad + '"}');
window.ytInitialPlayerResponse = {adPlacements:[1], videoDetails:{title:"ok"}};
document.getElementById('out').textContent = JSON.stringify({
  parsedAds: ('adPlacements' in r) || ('playerAds' in r) || ('adSlots' in r), title: r.videoDetails.title,
  initialAds: 'adPlacements' in window.ytInitialPlayerResponse,
  nativeLook: JSON.parse.toString().indexOf('[native code]') > 0 && Function.prototype.toString.toString().indexOf('[native code]') > 0
});
setTimeout(function(){ document.getElementById('movie_player').classList.add('ad-showing'); }, 300);
</script></body></html>"""


class Proxy(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            line = self.rfile.readline().decode("latin1").strip()
            if not line:
                return
            method, target, _ = line.split(" ", 2)
            headers = {}
            while True:
                h = self.rfile.readline().decode("latin1")
                if h in ("\r\n", "\n", ""):
                    break
                k, v = h.split(":", 1)
                headers[k.strip().lower()] = v.strip()
            if headers.get("proxy-authorization") != AUTH_STATE.get("v", AUTH):
                self.wfile.write(b'HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm="varco"\r\nContent-Length: 0\r\n\r\n')
                return
            if method == "CONNECT":
                LOG.append(target.split(":")[0])
                return self.tunnel(target)
            host = urlsplit(target).hostname
            LOG.append(host)
            if host == "test.varco":
                body, ct = TEST_PAGE.replace(b"pixel.gif", b"pixel.gif?r=%d" % time.time_ns()), "text/html"
            elif host == "yt.varco":
                body, ct = YT_PAGE, "text/html"
            else:
                body, ct = b"proxied", "text/plain"
            self.wfile.write(f"HTTP/1.1 200 OK\r\nContent-Type: {ct}\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode() + body)
        except Exception:
            pass

    def tunnel(self, target):
        up = socket.create_connection((UP.hostname, UP.port), timeout=15)
        up.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = up.recv(4096)
            if not chunk:
                return
            resp += chunk
        self.wfile.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        self.wfile.flush()
        a, b = self.connection, up
        a.settimeout(None); b.settimeout(None)
        while True:
            r, _, _ = select.select([a, b], [], [], 20)
            if not r:
                break
            for s in r:
                data = s.recv(65536)
                if not data:
                    return
                (b if s is a else a).sendall(data)


def main():
    srv = Proxy(("127.0.0.1", 0), Handler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    sys.path.insert(0, ROOT)
    code = make_code({"n": "Prova Milano", "c": "IT", "ci": "Milano", "t": "http", "h": "127.0.0.1", "p": port, "u": USER, "pw": PASS})
    results = []

    def check(name, ok, info=""):
        results.append(ok)
        print(("OK   " if ok else "FAIL ") + name + (f"  [{info}]" if info and not ok else ""))

    with sync_playwright() as p:
        ctx = p.chromium.launch_persistent_context(
            "/tmp/varco-profile-%d" % os.getpid(), executable_path="/usr/bin/google-chrome", headless=False,
            args=["--headless=new", f"--disable-extensions-except={EXT}", f"--load-extension={EXT}", "--no-first-run"])
        sw = ctx.service_workers[0] if ctx.service_workers else ctx.wait_for_event("serviceworker", timeout=15000)
        ext_id = sw.url.split("/")[2]
        time.sleep(1)
        for pg in ctx.pages[1:]:
            pg.close()  # pagina impostazioni aperta all'installazione

        popup = ctx.new_page()
        popup.goto(f"chrome-extension://{ext_id}/popup.html")
        check("popup senza server mostra invito", "primo server" in popup.inner_text("#loc-name"))
        check("pulsante disattivato senza server", popup.is_disabled("#power"))

        # aggiunta server con codice
        popup.click("#location")
        popup.fill("#code", "  " + code + "  ")
        popup.click("#add-go")
        popup.wait_for_selector("#view-main:not([hidden])", timeout=5000)
        check("server aggiunto e mostrato", popup.inner_text("#loc-name") == "Prova Milano", popup.inner_text("#loc-name"))

        # connessione
        popup.click("#power")
        wait_state(popup, "on")
        check("stato protetto", popup.inner_text("#state-label") == "Protetto")
        popup.wait_for_timeout(600)
        popup.screenshot(path=os.path.join(ROOT, "tests", "popup-on.png"), clip={"x": 0, "y": 0, "width": 340, "height": 500})
        policy = sw.evaluate("chrome.privacy.network.webRTCIPHandlingPolicy.get({}).then(r => r.value)")
        check("protezione WebRTC attiva", policy == "disable_non_proxied_udp", policy)

        page = ctx.new_page()
        LOG.clear()
        page.goto("http://test.varco/", timeout=15000)
        check("navigazione passa dal server con password", page.inner_text("#t") == "pagina via proxy")
        page.wait_for_timeout(800)
        check("rete pubblicitaria bloccata (doubleclick)", "g.doubleclick.net" not in LOG, LOG)
        check("rete pubblicitaria bloccata (googlesyndication)", "pagead2.googlesyndication.com" not in LOG, LOG)
        check("riquadro pubblicitario nascosto", page.eval_on_selector("#ad", "e => getComputedStyle(e).display") == "none")

        # IP visto dai siti: in questo ambiente ipinfo.io non è raggiungibile, quindi verifico che la
        # richiesta passi dal server e che il fallimento sia segnalato con chiarezza.
        popup.reload()
        deadline = time.time() + 25
        while time.time() < deadline and "ipinfo.io" not in LOG:
            time.sleep(0.3)
        check("controllo IP passato dal server", "ipinfo.io" in LOG, LOG)
        deadline = time.time() + 25
        while time.time() < deadline and popup.evaluate("document.body.dataset.state") != "error":
            time.sleep(0.3)
        check("server/IP non raggiungibile: avviso chiaro", "non risponde" in popup.inner_text("#error-text"), popup.inner_text("#error-text"))
        time.sleep(2)  # lascio finire eventuali controlli IP ancora in corso
        page.goto("http://test.varco/", timeout=15000)
        wait_state(popup, "on", 5)
        check("pagina caricata: avviso rimosso da solo", popup.evaluate("document.body.dataset.state") == "on")

        # YouTube
        # youtube.com è forzato su HTTPS (HSTS): stesso script registrato su un dominio di prova.
        sw.evaluate("""chrome.scripting.registerContentScripts([{id:'test-yt', matches:['http://yt.varco/*'],
            js:['content/youtube.js'], runAt:'document_start', world:'MAIN'}])""")
        yt = ctx.new_page()
        yt.goto("http://yt.varco/", timeout=15000)
        yt.wait_for_timeout(900)
        out = json.loads(yt.inner_text("#out"))
        check("YouTube: spot tolti dai dati del player", out["parsedAds"] is False and out["title"] == "ok", out)
        check("YouTube: spot tolti dai dati iniziali", out["initialAds"] is False, out)
        check("YouTube: modifiche invisibili alla pagina", out["nativeLook"] is True, out)
        check("YouTube: pulsante Salta premuto da solo", yt.evaluate("window.skipped === 1"))
        yt.close()

        # whitelist pubblicità sul sito
        set_and_wait(sw, "{adAllow: ['test.varco']}", "adApplied")
        LOG.clear()
        page.goto("http://test.varco/", timeout=15000)
        page.wait_for_timeout(800)
        check("sito in whitelist: pubblicità permessa", "g.doubleclick.net" in LOG, LOG)
        check("sito in whitelist: riquadro visibile", page.eval_on_selector("#ad", "e => getComputedStyle(e).display") != "none")
        set_and_wait(sw, "{adAllow: []}", "adApplied")

        # sito fuori dalla VPN -> va diretto (dominio finto: deve fallire)
        sw.evaluate("chrome.storage.local.set({vpnBypass: ['test.varco']})")
        time.sleep(1)
        LOG.clear()
        failed = False
        try:
            page.goto("http://test.varco/", timeout=8000)
        except Exception:
            failed = True
        check("sito escluso: non passa dalla VPN", failed and "test.varco" not in LOG, LOG)
        sw.evaluate("chrome.storage.local.set({vpnBypass: []})")
        time.sleep(1)

        # pausa
        popup.reload()
        popup.bring_to_front()
        popup.click(".chip[data-min='5']")
        wait_state(popup, "paused")
        end = time.time() + 5
        while time.time() < end and sw.evaluate("chrome.action.getBadgeText({})") != "5m":
            time.sleep(0.2)
        badge = sw.evaluate("chrome.action.getBadgeText({})")
        check("pausa: badge con minuti", badge == "5m", badge)
        popup.wait_for_timeout(500)
        popup.screenshot(path=os.path.join(ROOT, "tests", "popup-paused.png"), clip={"x": 0, "y": 0, "width": 340, "height": 500})
        alarm = sw.evaluate("chrome.alarms.get('resume').then(a => a ? Math.round((a.scheduledTime - Date.now())/60000) : null)")
        check("pausa: ripresa automatica programmata", alarm == 5, alarm)
        LOG.clear()
        failed = False
        try:
            page.goto("http://test.varco/", timeout=8000)
        except Exception:
            failed = True
        check("pausa: traffico non passa dal server", failed and "test.varco" not in LOG, LOG)
        popup.click("#resume")
        wait_state(popup, "on")
        page.goto("http://test.varco/", timeout=15000)
        check("ripresa: di nuovo protetto", page.inner_text("#t") == "pagina via proxy")

        # ripresa automatica a scadenza (simulata con allarme ravvicinato)
        sw.evaluate("chrome.storage.local.set({pausedUntil: Date.now() + 1500})")
        time.sleep(4)
        st = sw.evaluate("chrome.storage.local.get('pausedUntil').then(r => r.pausedUntil)")
        check("pausa: riprende da sola alla scadenza", st == 0, st)

        # il server cambia password (credenziali salvate non più valide) -> kill switch + errore
        AUTH_STATE["v"] = "Basic " + base64.b64encode(b"altro:utente").decode()
        time.sleep(1.2)
        LOG.clear()
        failed = False
        try:
            page.goto("http://test.varco/", timeout=8000)
            failed = page.query_selector("#t") is None
        except Exception:
            failed = True
        check("kill switch: con credenziali errate nessuna uscita in chiaro", failed)
        time.sleep(0.5)
        err = sw.evaluate("chrome.storage.local.get('status').then(r => r.status && r.status.error || '')")
        check("errore mostrato all'utente", "rifiutato" in err, err)

        AUTH_STATE.clear()
        # disconnessione
        sw.evaluate("chrome.storage.local.set({connected: false})")
        time.sleep(1)
        mode = sw.evaluate("chrome.proxy.settings.get({}).then(r => r.value.mode)")
        check("disconnesso: proxy rimosso", mode == "system", mode)
        policy = sw.evaluate("chrome.privacy.network.webRTCIPHandlingPolicy.get({}).then(r => r.value)")
        check("disconnesso: WebRTC ripristinato", policy == "default", policy)

        popup.bring_to_front(); popup.wait_for_timeout(600)
        popup.screenshot(path=os.path.join(ROOT, "tests", "popup-off.png"), clip={"x": 0, "y": 0, "width": 340, "height": 500})
        ctx.close()

    print(f"\n{sum(results)}/{len(results)} test superati")
    sys.exit(0 if all(results) else 1)


def set_and_wait(sw, patch, key):
    before = sw.evaluate(f"chrome.storage.local.get('{key}').then(r => r['{key}'] || 0)")
    sw.evaluate(f"chrome.storage.local.set({patch})")
    end = time.time() + 5
    while time.time() < end and sw.evaluate(f"chrome.storage.local.get('{key}').then(r => r['{key}'] || 0)") == before:
        time.sleep(0.1)


def wait_state(pg, st, t=8):
    end = time.time() + t
    while time.time() < end and pg.evaluate("document.body.dataset.state") != st:
        time.sleep(0.2)


def make_code(o):
    raw = json.dumps(o, ensure_ascii=False).encode()
    return "varco1:" + base64.urlsafe_b64encode(raw).decode().rstrip("=")


if __name__ == "__main__":
    main()
