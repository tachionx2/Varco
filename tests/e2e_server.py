"""Catena completa: estensione in Chrome -> server Varco reale (Squid HTTPS installato da install.sh) -> internet.
Richiede di aver eseguito prima (solo in ambiente di prova):
  VARCO_SELF_SIGNED=1 VARCO_PUBLIC_IP=127.0.0.1 bash server/install.sh --country IT --city Milano
Uso: python3 tests/e2e_server.py [URL_DI_PROVA]
"""
import os, re, subprocess, sys, time
from playwright.sync_api import sync_playwright

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EXT = os.path.join(ROOT, "extension", "dist", "chrome")
URL = sys.argv[1] if len(sys.argv) > 1 else "https://pypi.org/"
UPSTREAM = os.environ.get("HTTPS_PROXY", "")


def sh(cmd):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True)


def restart_squid(conf):
    sh("squid -k shutdown; for i in $(seq 1 20); do pgrep -x squid >/dev/null || break; sleep 1; done")
    if conf:
        r = sh(f"squid -f {conf}")
        assert r.returncode == 0, r.stderr
        time.sleep(2)


def main():
    out = sh("bash server/install.sh --show").stdout
    code = re.search(r"varco1:[A-Za-z0-9_-]+", out).group(0)
    domain = re.search(r"^DOMAIN=(.*)$", open("/etc/varco/server.env").read(), re.M).group(1)

    # Solo per questo ambiente: il server di prova non ha accesso diretto a internet,
    # quindi Squid inoltra al proxy dell'ambiente. Sul VPS reale questa riga non esiste.
    conf = "/tmp/varco-squid-test.conf"
    m = re.match(r"https?://([^:/]+):(\d+)", UPSTREAM)
    extra = f"\ncache_peer {m.group(1)} parent {m.group(2)} 0 no-query default\nnever_direct allow all\n" if m else ""
    open(conf, "w").write(open("/etc/squid/squid.conf").read() + extra)
    restart_squid(conf)

    results = []

    def check(name, ok, info=""):
        results.append(ok)
        print(("OK   " if ok else "FAIL ") + name + (f"  [{info}]" if info and not ok else ""))

    with sync_playwright() as p:
        ctx = p.chromium.launch_persistent_context(
            "/tmp/varco-srv-%d" % os.getpid(), executable_path="/usr/bin/google-chrome", headless=False,
            args=["--headless=new", f"--disable-extensions-except={EXT}", f"--load-extension={EXT}", "--no-first-run",
                  f"--host-resolver-rules=MAP {domain} 127.0.0.1", "--ignore-certificate-errors"])
        sw = ctx.service_workers[0] if ctx.service_workers else ctx.wait_for_event("serviceworker", timeout=15000)
        ext = sw.url.split("/")[2]
        time.sleep(1)
        pop = ctx.new_page()
        pop.goto(f"chrome-extension://{ext}/popup.html")
        pop.click("#location")
        pop.fill("#code", code)
        pop.click("#add-go")
        pop.wait_for_selector("#view-main:not([hidden])")
        check("codice del server accettato", "Milano" in pop.inner_text("#loc-sub"), pop.inner_text("#loc-sub"))
        pop.click("#power")
        time.sleep(1.5)
        mode = sw.evaluate("chrome.proxy.settings.get({}).then(r => r.value.mode + ' ' + (r.value.pacScript ? r.value.pacScript.data.match(/HTTPS [^\"']+/)[0] : ''))")
        check("proxy HTTPS impostato", mode.startswith("pac_script HTTPS " + domain), mode)

        page = ctx.new_page()
        try:
            resp = page.goto(URL, timeout=30000)
            ok = resp is not None and resp.ok
        except Exception as e:
            ok, resp = False, e
        check("sito HTTPS raggiunto passando dal server Varco cifrato con password", ok, resp)

        restart_squid(None)  # spengo il server
        failed = False
        try:
            r = page.goto(URL + "?r=1", timeout=12000)
            failed = r is None or not r.ok
        except Exception:
            failed = True
        check("server spento: nessuna uscita in chiaro (kill switch)", failed)
        ctx.close()

    restart_squid(conf)
    print(f"\n{sum(results)}/{len(results)} test superati")
    sys.exit(0 if all(results) else 1)


if __name__ == "__main__":
    os.chdir(ROOT)
    main()
