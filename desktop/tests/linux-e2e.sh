#!/bin/bash
# Prova reale su Linux: server WireGuard in un namespace di rete separato, Varco lo usa come utente normale
# ("tester", che ha solo il permesso dato dal pacchetto: accendere e spegnere la VPN).
# Da eseguire come root in un contenitore isolato (vedi .github/workflows/desktop.yml).
set -euo pipefail
REALBIN=$(realpath "$1")
VARCO_DATA=$(mktemp -d); chown tester "$VARCO_DATA"
# Varco gira come utente normale; ogni comando ha un tempo massimo: un blocco non deve mai fermare la prova
v() { runuser -u tester -- env VARCO_DATA="$VARCO_DATA" VARCO_VULTR_BASE="${VARCO_VULTR_BASE:-}" timeout "${T:-180}" "$REALBIN" "$@"; }
BIN=v
ok() { echo "$(date +%T) OK   $*"; }
diag() {
  echo "--- server:"; ip netns exec srv wg show || true; ip netns exec srv iptables -t nat -L -v -n || true
  ip netns exec srv sysctl net.ipv4.ip_forward || true
  echo "--- client:"; wg show || true; ip rule; ip route show table all | grep -v "^local\|^broadcast" | head -20
  iptables -t nat -L POSTROUTING -v -n || true; iptables -L FORWARD -v -n | head -8 || true
  sysctl net.ipv4.ip_forward net.ipv4.conf.all.rp_filter net.ipv4.conf.vh.rp_filter || true
  cat /etc/resolv.conf
}
fail() { echo "$(date +%T) FAIL $*"; diag; exit 1; }
IF=$(ip -4 route show default | awk '{print $5; exit}')

# --- server di prova nel namespace "srv"
sudo ip netns add srv
sudo ip link add vh type veth peer name vs
sudo ip link set vs netns srv
sudo ip addr add 10.200.0.1/24 dev vh && sudo ip link set vh up
sudo ip netns exec srv sh -c 'ip addr add 10.200.0.2/24 dev vs; ip link set vs up; ip link set lo up; ip route add default via 10.200.0.1'
sudo sysctl -q -w net.ipv4.ip_forward=1
sudo iptables -t nat -A POSTROUTING -s 10.200.0.0/24 -o "$IF" -j MASQUERADE
sudo iptables -I FORWARD -s 10.200.0.0/24 -j ACCEPT; sudo iptables -I FORWARD -d 10.200.0.0/24 -j ACCEPT
# Il "server" vive su questa stessa macchina: il suo traffico verso internet non deve rientrare nel tunnel
# (su un VPS vero il server è un'altra macchina e questo problema non esiste).
# Lo marco come fa WireGuard stesso (fwmark 51820), così le regole di wg-quick lo lasciano uscire normalmente.
sudo iptables -t mangle -A PREROUTING -i vh -j MARK --set-mark 51820
umask 077; K=$(mktemp -d)
wg genkey | tee "$K/s" | wg pubkey > "$K/s.pub"; wg genkey | tee "$K/c" | wg pubkey > "$K/c.pub"
sudo ip netns exec srv sh -c "ip link add wg0 type wireguard; ip addr add 10.77.0.1/24 dev wg0; wg set wg0 listen-port 51820 private-key $K/s peer $(cat "$K/c.pub") allowed-ips 10.77.0.2/32; ip link set wg0 up; sysctl -q -w net.ipv4.ip_forward=1; iptables -t nat -A POSTROUTING -s 10.77.0.0/24 -o vs -j MASQUERADE"
cat > "$K/client.conf" <<EOF
# Varco: {"n":"CI Linux","c":"IT","ci":"Milano"}
[Interface]
PrivateKey = $(cat "$K/c")
Address = 10.77.0.2/32
DNS = 1.1.1.1
PostUp = touch /tmp/varco-hook-eseguito

[Peer]
PublicKey = $(cat "$K/s.pub")
Endpoint = 10.200.0.2:51820
AllowedIPs = 0.0.0.0/0
PersistentKeepalive = 25
EOF
chmod 644 "$K/client.conf"; chmod 755 "$K"
ip netns exec srv curl -s --max-time 8 -o /dev/null https://www.cloudflare.com/cdn-cgi/trace || fail "il server di prova non raggiunge internet"
ok "server di prova pronto e collegato a internet"

REAL=$(curl -s --max-time 8 https://www.cloudflare.com/cdn-cgi/trace | awk -F= '/^ip=/{print $2}')

grep -q "CI Linux" <<<"$($BIN --cli import "$K/client.conf")" && ok "import profilo con nome" || fail "import"
$BIN --cli connect >/dev/null || { cat /run/varco-last-error.log 2>/dev/null; fail "connect"; }
ST=$($BIN --cli wait on 60); grep -q '"status":"on"' <<<"$ST" && grep -q '"ip":{' <<<"$ST" || fail "connessione verificata: $ST"
ok "connesso e verificato: $(echo "$ST" | grep -o '"ip":{[^}]*}')"
[ -e /sys/class/net/varco ] && ok "interfaccia varco attiva" || fail "interfaccia"
[ ! -e /tmp/varco-hook-eseguito ] && ok "comandi PostUp del profilo NON eseguiti (sicurezza)" || fail "PostUp eseguito!"
RX=$(sudo ip netns exec srv wg show wg0 transfer | awk '{print $2}'); [ "${RX:-0}" -gt 1000 ] && ok "traffico passato dal server ($RX byte)" || fail "nessun traffico nel tunnel"
B=$(getent ahostsv4 pagead2.googlesyndication.com | awk 'NR==1{print $1}'); [ -z "$B" ] || [ "$B" = "0.0.0.0" ] && ok "pubblicità bloccata via DNS ($B)" || fail "adblock: $B"
$BIN --cli adblock off >/dev/null; ST=$($BIN --cli wait on 60); grep -q '"status":"on"' <<<"$ST" || fail "riconnessione senza adblock"
B=$(getent ahostsv4 googleadservices.com | awk 'NR==1{print $1}'); [ -n "$B" ] && [ "$B" != "0.0.0.0" ] && ok "adblock spento: risoluzione normale ($B)" || fail "adblock off: $B"
$BIN --cli adblock on >/dev/null; grep -q '"status":"on"' <<<"$($BIN --cli wait on 60)" || fail "riconnessione con adblock"
grep -q pausa <<<"$($BIN --cli pause 1)" || fail "pausa"
[ ! -e /sys/class/net/varco ] && ok "pausa: tunnel spento" || fail "pausa: tunnel ancora attivo"
ST=$($BIN --cli wait on 120); grep -q '"status":"on"' <<<"$ST" && ok "ripresa automatica dopo 1 minuto" || fail "ripresa: $ST"
$BIN --cli disconnect >/dev/null; [ ! -e /sys/class/net/varco ] && ok "disconnesso" || fail "disconnect"
NOW=$(curl -s --max-time 8 https://www.cloudflare.com/cdn-cgi/trace | awk -F= '/^ip=/{print $2}'); [ "$NOW" = "$REAL" ] && ok "dopo la disconnessione internet funziona normalmente" || fail "rete dopo disconnessione: $NOW vs $REAL"
# server spento -> errore chiaro
sudo ip netns exec srv ip link set wg0 down
$BIN --cli connect >/dev/null || true
ST=$($BIN --cli wait error 90); grep -q '"status":"error"' <<<"$ST" && ok "server spento: errore mostrato" || fail "server spento: $ST"
$BIN --cli disconnect >/dev/null || true

# ================================================================ OpenVPN con nome utente e password
GW=$(ip -4 route show default | awk '{print $3; exit}')
# come per WireGuard: il traffico del server di prova (marcato) esce sempre dalla rete normale
ip route add default via "$GW" dev "$IF" table 200; ip rule add fwmark 51820 table 200 pref 90
P=$(mktemp -d); chmod 755 "$P"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=VarcoCA -keyout "$P/ca.key" -out "$P/ca.crt" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj /CN=server -keyout "$P/s.key" -out "$P/s.csr" 2>/dev/null
printf 'extendedKeyUsage=serverAuth\nkeyUsage=digitalSignature,keyEncipherment\n' > "$P/ext"
openssl x509 -req -in "$P/s.csr" -CA "$P/ca.crt" -CAkey "$P/ca.key" -CAcreateserial -days 2 -extfile "$P/ext" -out "$P/s.crt" 2>/dev/null
printf '#!/bin/sh\n[ "$(sed -n 1p "$1")" = prova ] && [ "$(sed -n 2p "$1")" = "s3gr3ta pass" ]\n' > "$P/check.sh"; chmod 755 "$P/check.sh"
cat > "$P/server.conf" <<EOF
port 1194
local 10.200.0.2
proto udp
dev tun
ca $P/ca.crt
cert $P/s.crt
key $P/s.key
dh none
topology subnet
server 10.88.0.0 255.255.255.0
push "redirect-gateway def1 bypass-dhcp"
push "dhcp-option DNS 1.1.1.1"
verify-client-cert none
username-as-common-name
script-security 2
auth-user-pass-verify $P/check.sh via-file
tmp-dir $P
keepalive 10 60
verb 3
EOF
ip netns exec srv iptables -t nat -A POSTROUTING -s 10.88.0.0/24 -o vs -j MASQUERADE
ip netns exec srv openvpn --config "$P/server.conf" --daemon --log "$P/srv.log" --writepid "$P/srv.pid"
sleep 2; grep -q "Initialization Sequence Completed" "$P/srv.log" || { cat "$P/srv.log"; fail "server OpenVPN di prova"; }
{ printf 'client\ndev tun\nproto udp\nremote 10.200.0.2 1194\nnobind\nremote-cert-tls server\nauth-user-pass\nscript-security 2\nup "/bin/touch /tmp/varco-ovpn-hook"\n<ca>\n'; cat "$P/ca.crt"; printf '</ca>\n'; } > "$P/uni.ovpn"
chmod 644 "$P/uni.ovpn"
$BIN --cli import "$P/uni.ovpn" >/dev/null || fail "import OpenVPN"
grep -q '"kind":"ovpn"' <<<"$($BIN --cli state)" && ok "profilo OpenVPN riconosciuto" || fail "tipo OpenVPN"
grep -q "nome utente e password" <<<"$($BIN --cli connect 2>&1)" && ok "senza credenziali: chiesto nome utente e password" || fail "richiesta credenziali"
$BIN --cli creds prova "sbagliata" >/dev/null
grep -q "sbagliati" <<<"$($BIN --cli connect 2>&1)" && ok "password sbagliata riconosciuta" || fail "password sbagliata"
[ ! -e /sys/class/net/vovpn ] || fail "tunnel acceso con password sbagliata"
$BIN --cli creds prova "s3gr3ta pass" >/dev/null
$BIN --cli connect >/dev/null || { tail -20 /run/varco/ovpn.log; fail "connect OpenVPN"; }
ST=$($BIN --cli wait on 60); grep -q '"status":"on"' <<<"$ST" && grep -q '"ip":{' <<<"$ST" || { tail -20 /run/varco/ovpn.log; fail "OpenVPN verificato: $ST"; }
ok "OpenVPN connesso e verificato: $(echo "$ST" | grep -o '"ip":{[^}]*}')"
[ ! -e /tmp/varco-ovpn-hook ] && ok "comando 'up' del profilo NON eseguito (sicurezza)" || fail "comando del profilo eseguito!"
# VPN di lavoro/università: resta il DNS dato dal loro server (serve per i nomi interni)
grep -q "nameserver 1.1.1.1" /etc/resolv.conf && ok "OpenVPN importato: DNS del suo server rispettato" || { cat /etc/resolv.conf; fail "DNS del server OpenVPN"; }
# Server gratuiti (sconosciuti): regole rigide sul profilo e DNS anti-pubblicità
$BIN --cli mark-free >/dev/null
$BIN --cli connect >/dev/null || { tail -20 /run/varco/ovpn.log; fail "connect OpenVPN (regole rigide)"; }
ST=$($BIN --cli wait on 60); grep -q '"status":"on"' <<<"$ST" && grep -q '"ip":{' <<<"$ST" || { tail -20 /run/varco/ovpn.log; fail "OpenVPN rigido: $ST"; }
B=$(getent ahostsv4 pagead2.googlesyndication.com | awk 'NR==1{print $1}'); [ -z "$B" ] || [ "$B" = "0.0.0.0" ] && ok "server gratuito: profilo con regole rigide collegato, pubblicità bloccata ($B)" || fail "OpenVPN adblock: $B"
grep -q pausa <<<"$($BIN --cli pause 1)" || fail "pausa OpenVPN"
[ ! -e /sys/class/net/vovpn ] && ok "OpenVPN in pausa: tunnel spento" || fail "pausa OpenVPN"
ST=$($BIN --cli wait on 120); grep -q '"status":"on"' <<<"$ST" && [ -e /sys/class/net/vovpn ] && ok "OpenVPN: ripresa automatica" || fail "ripresa OpenVPN: $ST"
$BIN --cli disconnect >/dev/null; [ ! -e /sys/class/net/vovpn ] && ok "OpenVPN disconnesso" || fail "OpenVPN disconnect"
grep -q "Varco" /etc/resolv.conf && fail "DNS non ripristinato" || ok "DNS ripristinato"
NOW=$(curl -s --max-time 8 https://www.cloudflare.com/cdn-cgi/trace | awk -F= '/^ip=/{print $2}'); [ "$NOW" = "$REAL" ] && ok "rete normale dopo OpenVPN" || fail "rete dopo OpenVPN: $NOW"
kill "$(cat "$P/srv.pid")"

# ================================================================ server a ore (API Vultr simulata, script di avvio vero)
ip netns exec srv ip link del wg0
python3 /src/android/ci/vultr_mock.py --netns srv --ip 10.200.0.2 > /tmp/mock.log 2>&1 &
sleep 2
export VARCO_VULTR_BASE=http://127.0.0.1:8099
grep -q "chiave API" <<<"$($BIN --cli cloud-key SBAGLIATA 2>&1)" && ok "chiave Vultr sbagliata: messaggio chiaro" || fail "chiave sbagliata"
R=$($BIN --cli cloud-key TESTKEY); grep -q '"id":"mil".*"plan":"vc2-1c-1gb"' <<<"$R" && ok "città e piano più economico con IPv4: Milano vc2-1c-1gb" || fail "regioni: $R"
T=700 $BIN --cli cloud-start mil >/dev/null || { cat /tmp/vultr-boot.log; fail "avvio server a ore"; }
ST=$($BIN --cli wait on 60); grep -q '"status":"on"' <<<"$ST" && grep -q '"source":"cloud"' <<<"$ST" && ok "server a ore creato, configurato e collegato" || { cat /tmp/vultr-boot.log; fail "server a ore: $ST"; }
grep -q '"created": 1' <<<"$(curl -s http://127.0.0.1:8099/mock/state)" || fail "creazione"
$BIN --cli disconnect >/dev/null
M=$(curl -s http://127.0.0.1:8099/mock/state); grep -q '"deleted": 1' <<<"$M" && ok "alla disconnessione il server a ore viene cancellato (nessun costo)" || fail "cancellazione: $M"
grep -q '"source":"cloud"' <<<"$($BIN --cli state)" && fail "server a ore ancora in elenco" || ok "server a ore tolto dall'elenco"
unset VARCO_VULTR_BASE

# ================================================================ server gratuiti VPN Gate (dal vivo: dipendono da volontari)
if G=$($BIN --cli gates 2>&1); then
  ok "VPN Gate: $G"
  if R=$(T=300 $BIN --cli gate 2>&1) && grep -q '"status":"on"' <<<"$($BIN --cli wait on 40)"; then ok "VPN Gate: $R"; else echo "AVVISO VPN Gate: nessun server ha risposto ora ($R)"; fi
  echo "--- profilo originale del sito (senza chiavi):"; cut -f2- "$VARCO_DATA/vpngate-pool.csv" | head -1 | cut -d, -f15 | base64 -d 2>/dev/null | tr -d '\r' | grep -vE '^(#|;|$)|^[A-Za-z0-9+/=]{20,}$' | head -40 || true
  echo "--- profilo usato da Varco (senza chiavi):"; grep -vE '^[A-Za-z0-9+/=]{20,}$' /run/varco/ovpn.conf 2>/dev/null | head -40 || true
  echo "--- registro OpenVPN:"; tail -25 /run/varco/ovpn.log 2>/dev/null | cut -c1-220 || true
  $BIN --cli disconnect >/dev/null || true
else
  echo "AVVISO VPN Gate non raggiungibile: $G"
fi
echo "TUTTI I TEST LINUX SUPERATI"
