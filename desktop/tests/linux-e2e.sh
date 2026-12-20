#!/bin/bash
# Prova reale su Linux: server WireGuard in un namespace di rete separato, Varco lo usa come utente normale
# ("tester", che ha solo il permesso dato dal pacchetto: accendere e spegnere la VPN).
# Da eseguire come root in un contenitore isolato (vedi .github/workflows/desktop.yml).
set -euo pipefail
REALBIN=$(realpath "$1")
VARCO_DATA=$(mktemp -d); chown tester "$VARCO_DATA"
# Varco gira come utente normale; ogni comando ha un tempo massimo: un blocco non deve mai fermare la prova
v() { runuser -u tester -- env VARCO_DATA="$VARCO_DATA" timeout 180 "$REALBIN" "$@"; }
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
echo "TUTTI I TEST LINUX SUPERATI"
