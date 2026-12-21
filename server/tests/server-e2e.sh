#!/bin/bash
# Prova completa del server Varco in un contenitore isolato (root, kernel con WireGuard):
# installa con install.sh, poi due "telefoni" simulati (namespace di rete) usano il profilo normale e quello Tor.
set -euo pipefail
cd "$(dirname "$0")/.."
ok() { echo "$(date +%T) OK   $*"; }
fail() { echo "$(date +%T) FAIL $*"; wg show || true; tail -20 /var/log/tor/notices.log 2>/dev/null || true; exit 1; }

# "Internet" del server finto: veth verso cui si collegano i client simulati
ip link add vsrv type veth peer name vcli1
ip link add vsrv2 type veth peer name vcli2
ip addr add 10.210.0.1/24 dev vsrv; ip link set vsrv up
ip addr add 10.211.0.1/24 dev vsrv2; ip link set vsrv2 up

VARCO_SELF_SIGNED=1 VARCO_PUBLIC_IP=10.210.0.1 bash install.sh --country IT --city Milano --name "CI Milano" --tor-exit DE >/tmp/install.log 2>&1 \
  || { tail -30 /tmp/install.log; fail "installazione"; }
grep -q "SERVER VARCO PRONTO" /tmp/install.log && ok "installazione completata"
grep -q "Tor attivo" /tmp/install.log && ok "Tor collegato alla sua rete" || fail "Tor non collegato: $(grep -i tor /tmp/install.log | tail -3)"
grep -q '"tor":true' /etc/wireguard/clients/tor-1.conf && grep -q '"c":"DE"' /etc/wireguard/clients/tor-1.conf && ok "profilo Tor con paese di uscita DE"

# client simulato: namespace con il profilo WireGuard (endpoint raggiunto tramite il proprio veth)
client() { # nome veth ip_veth gw profilo
  local ns=$1 veth=$2 ipv=$3 gw=$4 prof=$5
  ip netns add "$ns"; ip link set "$veth" netns "$ns"
  ip netns exec "$ns" sh -c "ip link set lo up; ip addr add $ipv/24 dev $veth; ip link set $veth up"
  local addr dns
  addr=$(awk -F' = ' '/^Address/{print $2}' "$prof" | cut -d, -f1)
  dns=$(awk -F' = ' '/^DNS/{print $2}' "$prof" | cut -d, -f1)
  mkdir -p "/etc/netns/$ns"; echo "nameserver $dns" >"/etc/netns/$ns/resolv.conf"
  ip netns exec "$ns" ip link add wg0 type wireguard
  ip netns exec "$ns" wg setconf wg0 <(wg-quick strip "$prof" | sed "s/^Endpoint = .*/Endpoint = $gw:$(awk -F: '/^Endpoint/{print $NF}' "$prof")/")
  ip netns exec "$ns" sh -c "ip addr add $addr dev wg0; ip link set wg0 up; ip route add default dev wg0"
}
cp /etc/wireguard/clients/varco-1.conf /tmp/v1.conf; cp /etc/wireguard/clients/tor-1.conf /tmp/t1.conf
# l'endpoint nei profili è 10.210.0.1: il secondo client lo raggiunge dal suo veth
client cli1 vcli1 10.210.0.2 10.210.0.1 /tmp/v1.conf
client cli2 vcli2 10.211.0.2 10.211.0.1 /tmp/t1.conf

REAL=$(curl -s --max-time 10 https://www.cloudflare.com/cdn-cgi/trace | awk -F= '/^ip=/{print $2}')
V=$(ip netns exec cli1 curl -s --max-time 15 https://www.cloudflare.com/cdn-cgi/trace | awk -F= '/^ip=/{print $2}')
[ -n "$V" ] && [ "$V" = "$REAL" ] && ok "profilo VPN: internet tramite il server ($V)" || fail "profilo VPN: '$V' vs '$REAL'"

T=""
for _ in 1 2 3 4 5 6; do
  T=$(ip netns exec cli2 curl -s --max-time 30 https://check.torproject.org/api/ip || true)
  grep -q '"IsTor":true' <<<"$T" && break; sleep 5
done
grep -q '"IsTor":true' <<<"$T" && ok "profilo Tor: tutto il traffico esce da Tor ($T)" || fail "profilo Tor: $T"
# paese del nodo di uscita secondo l'elenco ufficiale dei relay Tor (Onionoo)
EXIT_IP=$(grep -o '"IP":"[^"]*"' <<<"$T" | cut -d'"' -f4)
C=$(curl -s --max-time 30 "https://onionoo.torproject.org/details?search=$EXIT_IP&fields=country,exit_addresses" || true)
grep -q '"country":"de"' <<<"$C" && ok "profilo Tor: nodo di uscita in Germania come richiesto ($EXIT_IP)" || fail "uscita Tor non DE: $C"
ip netns exec cli2 ping -c1 -W3 1.1.1.1 >/dev/null 2>&1 && fail "profilo Tor: il ping (non-Tor) è uscito!" || ok "profilo Tor: traffico non-Tor bloccato (nessuna fuga)"
ip netns exec cli2 getent hosts example.com >/dev/null && ok "profilo Tor: DNS risolto tramite Tor"

# Paese di uscita scelto dall'app (pannello raggiungibile solo dentro i tunnel)
R=$(ip netns exec cli1 curl -s --max-time 10 http://10.66.66.1:8077/tor)
grep -q '"exit": "DE"' <<<"$R" && ok "pannello app (dal profilo VPN): uscita attuale DE" || fail "pannello wg0: $R"
R=$(ip netns exec cli2 curl -s --max-time 60 http://10.67.67.1:8077/tor/countries)
grep -q '"NL"' <<<"$R" && ok "pannello app: elenco paesi con nodi di uscita Tor ($(grep -o '"[A-Z][A-Z]"' <<<"$R" | wc -l) paesi)" || fail "elenco paesi: $R"
R=$(ip netns exec cli2 curl -s --max-time 60 -X POST "http://10.67.67.1:8077/tor?exit=NL")
grep -q '"exit": "NL"' <<<"$R" && ok "pannello app: uscita cambiata in NL senza comandi" || fail "cambio uscita: $R"
T2=""
for _ in $(seq 1 12); do
  T2=$(ip netns exec cli2 curl -s --max-time 30 https://check.torproject.org/api/ip || true)
  grep -q '"IsTor":true' <<<"$T2" && break; sleep 5
done
EXIT_IP=$(grep -o '"IP":"[^"]*"' <<<"$T2" | cut -d'"' -f4)
C=$(curl -s --max-time 30 "https://onionoo.torproject.org/details?search=$EXIT_IP&fields=country" || true)
grep -q '"country":"nl"' <<<"$C" && ok "dopo il cambio dall'app l'uscita è nei Paesi Bassi ($EXIT_IP)" || fail "uscita dopo cambio: $T2 $C"
grep -q '"c":"NL"' /etc/wireguard/clients/tor-1.conf && ok "etichetta del profilo Tor aggiornata" || fail "etichetta profilo"
R=$(curl -s --max-time 5 -o /dev/null -w '%{http_code}' --interface vsrv2 http://10.210.0.1:8077/tor || true)
[ "$R" != 200 ] && ok "pannello non raggiungibile da fuori dei tunnel" || fail "pannello esposto"

U=$(awk -F= '/^PROXY_USER/{print $2}' /etc/varco/server.env); P=$(awk -F= '/^PROXY_PASS/{print $2}' /etc/varco/server.env)
N=$(curl -s --noproxy '' --max-time 20 --proxy-insecure --proxy https://127.0.0.1:443 --proxy-user "$U:$P" https://check.torproject.org/api/ip)
grep -q '"IsTor":false' <<<"$N" && ok "estensione, porta normale: non Tor" || fail "porta normale: $N"
X=$(curl -s --noproxy '' --max-time 40 --proxy-insecure --proxy https://127.0.0.1:8443 --proxy-user "$U:$P" https://check.torproject.org/api/ip)
grep -q '"IsTor":true' <<<"$X" && ok "estensione, porta Tor: esce da Tor" || fail "porta Tor: $X"

# rilancio idempotente e profilo aggiuntivo
VARCO_SELF_SIGNED=1 VARCO_PUBLIC_IP=10.210.0.1 bash install.sh >/tmp/install2.log 2>&1 || { tail -20 /tmp/install2.log; fail "rilancio"; }
ok "rilancio dello script senza errori"
bash install.sh --add-tor-client telefono-tor >/dev/null && grep -q '"tor":true' /etc/wireguard/clients/telefono-tor.conf && ok "nuovo profilo Tor creato"
[ "$(grep -c '^\[Peer\]' /etc/wireguard/wg1.conf)" = 2 ] && ok "interfaccia Tor con 2 profili" || fail "peer wg1"
echo "TUTTI I TEST SERVER SUPERATI"
