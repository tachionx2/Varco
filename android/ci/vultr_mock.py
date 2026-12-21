#!/usr/bin/env python3
"""API finta di Vultr per i test: crea "server" veri che eseguono lo script di avvio generato dall'app.
Senza argomenti: contenitore Docker raggiungibile dall'emulatore Android su 10.0.2.2.
Con --netns NOME --ip IP: lo script gira nel namespace di rete NOME (prova dell'app desktop)."""
import base64, json, os, subprocess, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

KEY = "TESTKEY"
NETNS = sys.argv[sys.argv.index("--netns") + 1] if "--netns" in sys.argv else None
IP = sys.argv[sys.argv.index("--ip") + 1] if "--ip" in sys.argv else "10.0.2.2"
state = {"created": 0, "deleted": 0, "plan": None, "os_id": None, "tags": None, "instances": {}}

REGIONS = [{"id": "mil", "city": "Milan", "country": "IT"}, {"id": "ewr", "city": "New Jersey", "country": "US"}]
PLANS = [
    {"id": "vc2-1c-0.5gb-v6", "monthly_cost": 2.5, "locations": ["mil", "ewr"]},
    {"id": "vc2-1c-1gb", "monthly_cost": 5, "locations": ["mil", "ewr"]},
    {"id": "vc2-2c-4gb", "monthly_cost": 20, "locations": ["mil"]},
]
OS = [{"id": 1743, "name": "Ubuntu 22.04 LTS x64"}, {"id": 2284, "name": "Ubuntu 24.04 LTS x64"}, {"id": 477, "name": "Debian 11 x64 (bullseye)"}]


def running(name):
    if NETNS:
        return os.path.exists("/tmp/vultr-boot.pid")
    r = subprocess.run(["docker", "inspect", "-f", "{{.State.Running}}", name], capture_output=True, text=True)
    return r.stdout.strip() == "true"


class H(BaseHTTPRequestHandler):
    def log_message(self, f, *a):
        sys.stderr.write("mock: " + (f % a) + "\n")

    def send(self, code, obj=None):
        b = b"" if obj is None else json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def auth(self):
        if self.headers.get("Authorization") != "Bearer " + KEY:
            self.send(401, {"error": "Invalid API token."})
            return False
        return True

    def do_GET(self):
        p = self.path
        if p.startswith("/mock/state"):
            return self.send(200, {k: v for k, v in state.items() if k != "instances"})
        if not self.auth():
            return
        if p.startswith("/v2/regions"):
            return self.send(200, {"regions": REGIONS})
        if p.startswith("/v2/plans"):
            return self.send(200, {"plans": PLANS})
        if p.startswith("/v2/os"):
            return self.send(200, {"os": OS})
        if p.startswith("/v2/instances?"):
            return self.send(200, {"instances": [{"id": i, "label": v["label"]} for i, v in state["instances"].items()]})
        if p.startswith("/v2/instances/"):
            i = p.split("/")[3]
            inst = state["instances"].get(i)
            if not inst:
                return self.send(404, {"error": "not found"})
            up = running("vultrmock")
            return self.send(200, {"instance": {"id": i, "status": "active" if up else "pending", "main_ip": IP if up else "0.0.0.0"}})
        self.send(404, {"error": "?"})

    def do_POST(self):
        if not self.auth():
            return
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        if self.path == "/v2/instances":
            state.update(created=state["created"] + 1, plan=body.get("plan"), os_id=body.get("os_id"), tags=body.get("tags"))
            script = base64.b64decode(body["user_data"]).decode()
            open("/tmp/vultr-user-data.sh", "w").write(script)
            if NETNS:
                p = subprocess.Popen(["ip", "netns", "exec", NETNS, "bash", "/tmp/vultr-user-data.sh"],
                                     stdout=open("/tmp/vultr-boot.log", "w"), stderr=subprocess.STDOUT)
                open("/tmp/vultr-boot.pid", "w").write(str(p.pid))
                iid = "inst-%d" % (state["created"])
                state["instances"][iid] = {"label": body.get("label")}
                return self.send(202, {"instance": {"id": iid, "status": "pending", "main_ip": "0.0.0.0"}})
            subprocess.run(["docker", "rm", "-f", "vultrmock"], capture_output=True)
            subprocess.run(["docker", "run", "-d", "--privileged", "--name", "vultrmock", "-p", "51820:51820/udp", "-p", "7999:7999",
                            "-v", "/tmp/vultr-user-data.sh:/boot.sh:ro", "ubuntu:24.04", "bash", "-c", "bash /boot.sh > /boot.log 2>&1; sleep infinity"], check=True)
            iid = "inst-%d" % state["created"]
            state["instances"][iid] = {"label": body.get("label")}
            return self.send(202, {"instance": {"id": iid, "status": "pending", "main_ip": "0.0.0.0"}})
        self.send(404, {"error": "?"})

    def do_DELETE(self):
        if not self.auth():
            return
        i = self.path.split("/")[3]
        if state["instances"].pop(i, None) is not None:
            if NETNS:
                # "spegne" il server: via WireGuard e la porta di pronto
                subprocess.run(["ip", "netns", "exec", NETNS, "wg-quick", "down", "wg0"], capture_output=True)
                subprocess.run(["ip", "netns", "exec", NETNS, "pkill", "-f", "s.bind"], capture_output=True)
                for f in ("/tmp/vultr-boot.pid",):
                    if os.path.exists(f):
                        os.remove(f)
            else:
                subprocess.run(["docker", "rm", "-f", "vultrmock"], capture_output=True)
            state["deleted"] += 1
        self.send(204)


ThreadingHTTPServer(("0.0.0.0", 8099), H).serve_forever()
