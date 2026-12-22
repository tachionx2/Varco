#!/usr/bin/env bash
# =============================================================================
#  Varco — installazione del tuo server VPN personale
#  Per VPS con Ubuntu 22.04/24.04 o Debian 12/13 (da root).
#
#  Crea sullo stesso server:
#   1) Proxy HTTPS cifrato con password  -> per l'estensione Varco nel browser
#   2) WireGuard                          -> VPN completa per PC e telefono
#                                            (app Varco o app ufficiale WireGuard)
#   3) Tor sopra la VPN                   -> profili "· Tor": tutto il traffico esce dalla rete Tor
#                                            (anonimato forte), con paese di uscita a scelta
#
#  Uso:
#    curl -fsSL <url>/install.sh -o install.sh && sudo bash install.sh
#
#  Opzioni:
#    --domain NOME      dominio già puntato al server (facoltativo: senza, uso <ip>.sslip.io)
#    --email INDIRIZZO  email per il certificato Let's Encrypt (facoltativa)
#    --name NOME        nome del server nell'app (es. "Milano 1")
#    --country XX       codice paese (rilevato da solo)
#    --city NOME        città (rilevata da sola)
#    --no-wireguard     installa solo il proxy per il browser
#    --no-tor           non installa Tor
#    --tor-exit XX      paese di uscita di Tor (es. IT, DE, US) oppure "auto" (default)
#    --add-client NOME  crea un altro profilo WireGuard (un dispositivo = un profilo)
#    --add-tor-client NOME  crea un altro profilo "Tor sopra la VPN"
#    --show             mostra di nuovo codici e profili
#    --uninstall        rimuove la configurazione Varco
# =============================================================================
set -Eeuo pipefail

VARCO_DIR=/etc/varco
SQUID_DIR=/etc/squid/varco
WG_DIR=/etc/wireguard
WG_IF=wg0
WG_PORT=51820
WG_NET4=10.66.66
WG_NET6=fd42:66:66
PROXY_PORT=443
# Tor sopra la VPN: interfaccia WireGuard separata, tutto il suo traffico entra in Tor
WGT_IF=wg1
WGT_PORT=51821
WGT_NET4=10.67.67
WGT_NET6=fd42:67:67
TOR_PROXY_PORT=8443

DOMAIN="" EMAIL="" NAME="" COUNTRY="" CITY="" WITH_WG=1 WITH_TOR="" TOR_EXIT="" ACTION=install CLIENT=""

c_ok=$'\e[32m' c_warn=$'\e[33m' c_err=$'\e[31m' c_b=$'\e[1m' c_0=$'\e[0m'
say()  { printf '%s\n' "${c_b}==>${c_0} $*"; }
ok()   { printf '%s\n' "${c_ok}✓${c_0} $*"; }
warn() { printf '%s\n' "${c_warn}!${c_0} $*" >&2; }
die()  { printf '%s\n' "${c_err}✗ $*${c_0}" >&2; exit 1; }
trap 'die "Errore alla riga $LINENO. Niente di grave: puoi rilanciare lo script, riprende da dove serve."' ERR

while [[ $# -gt 0 ]]; do
  case "$1" in
    --domain) DOMAIN="${2:-}"; shift 2 ;;
    --email) EMAIL="${2:-}"; shift 2 ;;
    --name) NAME="${2:-}"; shift 2 ;;
    --country) COUNTRY="${2:-}"; shift 2 ;;
    --city) CITY="${2:-}"; shift 2 ;;
    --no-wireguard) WITH_WG=0; shift ;;
    --no-tor) WITH_TOR=0; shift ;;
    --tor-exit) TOR_EXIT="${2:-}"; shift 2 ;;
    --add-client) ACTION=add-client; CLIENT="${2:-}"; shift 2 ;;
    --add-tor-client) ACTION=add-tor-client; CLIENT="${2:-}"; shift 2 ;;
    --show) ACTION=show; shift ;;
    --uninstall) ACTION=uninstall; shift ;;
    -h|--help) sed -n '2,32p' "$0"; exit 0 ;;
    *) die "Opzione sconosciuta: $1 (usa --help)" ;;
  esac
done

[[ $EUID -eq 0 ]] || die "Lancia lo script come root (sudo bash install.sh)"
command -v apt-get >/dev/null || die "Serve Ubuntu o Debian (apt-get non trovato)"

has_systemd() { [[ -d /run/systemd/system ]]; }

# ----------------------------------------------------------------------------- utilità
public_ip() {
  local ip=""
  for u in https://api.ipify.org https://ifconfig.me/ip https://ipv4.icanhazip.com; do
    ip=$(curl -4 -fsS --max-time 6 "$u" 2>/dev/null | tr -d '[:space:]') || true
    [[ $ip =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] && { echo "$ip"; return; }
  done
  return 1
}

rand() { openssl rand -base64 96 | tr -dc 'A-Za-z0-9' | cut -c1-"$1"; }

default_iface() { ip -4 route show default | awk '!done{for(i=1;i<=NF;i++) if($i=="dev"){print $(i+1); done=1}}'; }

b64url() { base64 -w0 | tr '+/' '-_' | tr -d '='; }

conf_get() { [[ -f $VARCO_DIR/server.env ]] || return 0; awk -v k="$1" 'index($0, k "=") == 1 && !done { print substr($0, length(k) + 2); done = 1 }' "$VARCO_DIR/server.env"; }

save_env() {
  ( umask 077
  cat >"$VARCO_DIR/server.env" <<EOF
DOMAIN=$DOMAIN
PUBLIC_IP=$PUBLIC_IP
NAME=$NAME
COUNTRY=$COUNTRY
CITY=$CITY
PROXY_USER=$PROXY_USER
PROXY_PASS=$PROXY_PASS
WITH_WG=$WITH_WG
WITH_TOR=$WITH_TOR
TOR_EXIT=$TOR_EXIT
EOF
  )
}

# import_code [porta] [nome] [paese]
import_code() {
  local port=${1:-$PROXY_PORT} name=${2:-$NAME} cc=${3-$COUNTRY}
  jq -cn --arg n "$name" --arg c "$cc" --arg ci "$CITY" --arg h "$DOMAIN" \
    --arg u "$PROXY_USER" --arg pw "$PROXY_PASS" --argjson p "$port" \
    '{n:$n,c:$c,ci:$ci,t:"https",h:$h,p:$p,u:$u,pw:$pw}' | b64url | sed 's/^/varco1:/'
}

# ----------------------------------------------------------------------------- pacchetti
install_packages() {
  say "Installo i pacchetti necessari…"
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  local pkgs=(curl jq openssl apache2-utils certbot iptables iproute2 ca-certificates)
  [[ $WITH_WG -eq 1 ]] && pkgs+=(wireguard-tools qrencode)
  [[ $WITH_TOR -eq 1 ]] && pkgs+=(tor python3)
  apt-get install -y -qq "${pkgs[@]}" >/dev/null
  # Squid con supporto TLS (su Debian/Ubuntu si chiama squid-openssl)
  if apt-cache show squid-openssl >/dev/null 2>&1; then
    apt-get install -y -qq squid-openssl >/dev/null
  else
    apt-get install -y -qq squid >/dev/null
  fi
  grep -q -- '--with-openssl' <<<"$(squid -v)" || die "Squid installato senza supporto TLS: sistema non compatibile"
  ok "Pacchetti installati"
}

# ----------------------------------------------------------------------------- certificato
obtain_cert() {
  install -d -m 0750 -o root -g proxy "$SQUID_DIR"
  local hook=/etc/letsencrypt/renewal-hooks/deploy/varco.sh
  mkdir -p "$(dirname "$hook")"
  cat >"$hook" <<EOF
#!/bin/sh
# Copia il certificato rinnovato dove Squid può leggerlo e ricarica il proxy.
set -e
install -m 0644 -o proxy -g proxy /etc/letsencrypt/live/$DOMAIN/fullchain.pem $SQUID_DIR/fullchain.pem
install -m 0600 -o proxy -g proxy /etc/letsencrypt/live/$DOMAIN/privkey.pem $SQUID_DIR/privkey.pem
if [ -d /run/systemd/system ]; then systemctl reload squid 2>/dev/null || systemctl restart squid; else squid -k reconfigure 2>/dev/null || true; fi
EOF
  chmod 0755 "$hook"

  if [[ ${VARCO_SELF_SIGNED:-0} == 1 ]]; then
    # Solo per i test automatici: certificato autofirmato, nessuna richiesta a Let's Encrypt.
    openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=$DOMAIN" \
      -keyout "$SQUID_DIR/privkey.pem" -out "$SQUID_DIR/fullchain.pem" 2>/dev/null
    chown proxy:proxy "$SQUID_DIR"/*.pem; chmod 600 "$SQUID_DIR/privkey.pem"
    warn "Certificato di prova autofirmato (VARCO_SELF_SIGNED=1)"
    return
  fi

  say "Chiedo il certificato HTTPS gratuito per $DOMAIN…"
  local resolved
  resolved=$(getent ahostsv4 "$DOMAIN" | awk 'NR==1{print $1}') || true
  [[ $resolved == "$PUBLIC_IP" ]] || warn "$DOMAIN punta a '${resolved:-nessun indirizzo}', non a $PUBLIC_IP: il certificato potrebbe fallire"
  local mail=(--register-unsafely-without-email)
  [[ -n $EMAIL ]] && mail=(-m "$EMAIL")
  if ! certbot certonly --standalone --preferred-challenges http -d "$DOMAIN" --non-interactive --agree-tos \
       --keep-until-expiring "${mail[@]}" >/tmp/varco-certbot.log 2>&1; then
    cat /tmp/varco-certbot.log >&2
    die "Certificato non ottenuto. Controlla che la porta 80 (TCP) sia aperta nel firewall del provider del VPS."
  fi
  "$hook"
  ok "Certificato pronto (si rinnova da solo)"
}

# ----------------------------------------------------------------------------- proxy HTTPS
setup_proxy() {
  say "Configuro il proxy cifrato…"
  htpasswd -bcm "$SQUID_DIR/passwd" "$PROXY_USER" "$PROXY_PASS" >/dev/null 2>&1
  chown proxy:proxy "$SQUID_DIR/passwd"; chmod 0640 "$SQUID_DIR/passwd"
  local helper
  helper=""
  for h in /usr/lib/squid/basic_ncsa_auth /usr/lib/squid3/basic_ncsa_auth; do [[ -x $h ]] && { helper=$h; break; }; done
  [[ -n $helper ]] || die "basic_ncsa_auth non trovato"
  [[ -f /etc/squid/squid.conf && ! -f /etc/squid/squid.conf.orig ]] && cp /etc/squid/squid.conf /etc/squid/squid.conf.orig
  cat >/etc/squid/squid.conf <<EOF
# Varco — proxy HTTPS privato. Generato da install.sh: le modifiche manuali vengono sovrascritte.
https_port $PROXY_PORT tls-cert=$SQUID_DIR/fullchain.pem tls-key=$SQUID_DIR/privkey.pem options=NO_SSLv3,NO_TLSv1,NO_TLSv1_1
http_port 127.0.0.1:3128
$(squid_tor_port)

auth_param basic program $helper $SQUID_DIR/passwd
auth_param basic realm Varco
auth_param basic casesensitive on
auth_param basic credentialsttl 8 hours
auth_param basic children 5 startup=1 idle=1

acl Safe_ports port 80 443 21 1025-65535
acl CONNECT method CONNECT
acl authenticated proxy_auth REQUIRED
# Mai verso la rete interna del server o i servizi di metadati del provider
acl to_private dst 0.0.0.0/8 10.0.0.0/8 100.64.0.0/10 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 fc00::/7 fe80::/10 ::1

http_access deny !authenticated
$(squid_tor_access)
http_access deny !Safe_ports
http_access deny to_private
http_access allow authenticated
http_access deny all

# Privacy: nessuna traccia del tuo indirizzo, nessun registro, nessuna cache
forwarded_for delete
via off
request_header_access X-Forwarded-For deny all
request_header_access Via deny all
httpd_suppress_version_string on
access_log none
cache deny all
cache_mem 16 MB
dns_nameservers 1.1.1.1 9.9.9.9 8.8.8.8
shutdown_lifetime 2 seconds
max_filedescriptors 65536
EOF
  if ! squid -k parse >/tmp/varco-squid-parse.log 2>&1 || grep -qE "ERROR|FATAL" /tmp/varco-squid-parse.log; then
    grep -E "ERROR|FATAL" /tmp/varco-squid-parse.log >&2 || cat /tmp/varco-squid-parse.log >&2
    die "Configurazione del proxy non valida"
  fi
  if has_systemd; then
    systemctl enable squid >/dev/null 2>&1 || true
    systemctl restart squid
    sleep 1
    systemctl is-active --quiet squid || { journalctl -u squid -n 30 --no-pager >&2; die "Il proxy non si è avviato"; }
  else
    squid -k shutdown 2>/dev/null || true
    for _ in $(seq 1 20); do pgrep -x squid >/dev/null || break; sleep 1; done
    squid -f /etc/squid/squid.conf
  fi
  verify_proxy
  ok "Proxy attivo sulla porta $PROXY_PORT, password verificata"
}

# Porta "· Tor" del proxy: le connessioni HTTPS escono dalla rete Tor (solo HTTPS, come Tor Browser).
squid_tor_port() {
  [[ $WITH_TOR -eq 1 ]] || return 0
  echo "https_port $TOR_PROXY_PORT tls-cert=$SQUID_DIR/fullchain.pem tls-key=$SQUID_DIR/privkey.pem options=NO_SSLv3,NO_TLSv1,NO_TLSv1_1 name=torport"
  echo "acl torport myportname torport"
  echo "cache_peer 127.0.0.1 parent 9080 0 no-query no-digest name=tor"
  echo "cache_peer_access tor allow torport"
  echo "cache_peer_access tor deny all"
  echo "never_direct allow torport"
}
squid_tor_access() {
  [[ $WITH_TOR -eq 1 ]] || return 0
  echo "http_access allow torport CONNECT"
  echo "http_access deny torport"
}

# Prova reale: senza password il proxy deve rispondere 407, con la password 403
# (la destinazione di prova è interna, quindi bloccata di proposito: nessun traffico esce).
verify_proxy() {
  local code_no code_ok
  for _ in 1 2 3 4 5 6 7 8 9 10; do
    code_no=$(curl -s -o /dev/null -w '%{http_code}' --noproxy '' --max-time 5 --proxy-insecure --proxy "https://127.0.0.1:$PROXY_PORT" http://127.0.0.1/ || true)
    [[ $code_no == 407 ]] && break
    sleep 1
  done
  code_ok=$(curl -s -o /dev/null -w '%{http_code}' --noproxy '' --max-time 5 --proxy-insecure --proxy "https://127.0.0.1:$PROXY_PORT" \
    --proxy-user "$PROXY_USER:$PROXY_PASS" http://127.0.0.1/ || true)
  if [[ $code_no != 407 || $code_ok != 403 ]]; then
    tail -20 /var/log/squid/cache.log >&2 2>/dev/null || true
    die "Il proxy non risponde come previsto (senza password: $code_no, con password: $code_ok)"
  fi
}

# ----------------------------------------------------------------------------- WireGuard
setup_wireguard() {
  [[ $WITH_WG -eq 1 ]] || return 0
  say "Configuro WireGuard…"
  mkdir -p "$WG_DIR/clients"; chmod 700 "$WG_DIR"
  [[ -f $WG_DIR/server.key ]] || (umask 077; wg genkey >"$WG_DIR/server.key")
  wg pubkey <"$WG_DIR/server.key" >"$WG_DIR/server.pub"
  cat >/etc/sysctl.d/99-varco.conf <<EOF
net.ipv4.ip_forward=1
net.ipv6.conf.all.forwarding=1
EOF
  sysctl -q -p /etc/sysctl.d/99-varco.conf 2>/dev/null || warn "Non riesco ad attivare l'inoltro dei pacchetti (normale nei container di prova)"
  [[ -f $WG_DIR/clients/varco-1.conf ]] || add_client_quiet "varco-1"
  if [[ $WITH_TOR -eq 1 ]]; then [[ -f $WG_DIR/clients/tor-1.conf ]] || add_client_quiet "tor-1" tor; fi
  write_wg_conf
  svc_restart "wg-quick@$WG_IF"
  wg show "$WG_IF" >/dev/null || die "WireGuard non risulta attivo"
  ok "WireGuard attivo sulla porta $WG_PORT (UDP)"
  if [[ $WITH_TOR -eq 1 ]]; then
    svc_restart "wg-quick@$WGT_IF"
    wg show "$WGT_IF" >/dev/null || die "WireGuard per Tor non risulta attivo"
  elif [[ -f $WG_DIR/$WGT_IF.conf ]]; then
    # Tor disattivato con --no-tor: spengo l'interfaccia dedicata
    if has_systemd; then systemctl disable --now "wg-quick@$WGT_IF" >/dev/null 2>&1 || true; else wg-quick down "$WGT_IF" >/dev/null 2>&1 || true; fi
    rm -f "$WG_DIR/$WGT_IF.conf"
  fi
}

# Riscrive sempre i file di configurazione da zero: parte fissa + tutti i profili.
write_wg_conf() {
  local ifc; ifc=$(default_iface)
  [[ -n $ifc ]] || die "Interfaccia di rete principale non trovata"
  local up="iptables -t nat -A POSTROUTING -s $WG_NET4.0/24 -o $ifc -j MASQUERADE; iptables -I INPUT -i $WG_IF -p tcp --dport 8077 -j ACCEPT; iptables -A FORWARD -i $WG_IF -j ACCEPT; iptables -A FORWARD -o $WG_IF -m state --state RELATED,ESTABLISHED -j ACCEPT; ip6tables -t nat -A POSTROUTING -s $WG_NET6::/64 -o $ifc -j MASQUERADE || true; ip6tables -A FORWARD -i $WG_IF -j ACCEPT || true; ip6tables -A FORWARD -o $WG_IF -m state --state RELATED,ESTABLISHED -j ACCEPT || true"
  write_iface "$WG_IF" "$WG_NET4" "$WG_NET6" "$WG_PORT" "$WG_DIR/peers.conf" "$up"
  if [[ $WITH_TOR -eq 1 ]]; then
    # Tutto il TCP va nel proxy trasparente di Tor, il DNS nel DNS di Tor; il resto viene rifiutato (nessuna fuga).
    local tup="iptables -t nat -A PREROUTING -i $WGT_IF -p udp --dport 53 -j REDIRECT --to-ports 5353; iptables -t nat -A PREROUTING -i $WGT_IF -p tcp --syn -j REDIRECT --to-ports 9040; iptables -I INPUT -i $WGT_IF -p tcp --dport 9040 -j ACCEPT; iptables -I INPUT -i $WGT_IF -p udp --dport 5353 -j ACCEPT; iptables -A FORWARD -i $WGT_IF -j REJECT; ip6tables -A FORWARD -i $WGT_IF -j REJECT || true; iptables -t nat -I PREROUTING -i $WGT_IF -d $WGT_NET4.1 -p tcp --dport 8077 -j RETURN; iptables -I INPUT -i $WGT_IF -p tcp --dport 8077 -j ACCEPT"
    write_iface "$WGT_IF" "$WGT_NET4" "$WGT_NET6" "$WGT_PORT" "$WG_DIR/peers-tor.conf" "$tup"
  fi
}

# write_iface IF NET4 NET6 PORTA FILE_PROFILI POSTUP
write_iface() {
  local down=${6//-A /-D }
  down=${down//-I /-D }
  ( umask 077
    {
      echo "# Varco — generato da install.sh: i profili stanno in $(basename "$5")"
      echo "[Interface]"
      echo "Address = $2.1/24, $3::1/64"
      echo "ListenPort = $4"
      echo "PrivateKey = $(cat "$WG_DIR/server.key")"
      echo "PostUp = $6"
      echo "PostDown = $down"
      cat "$5" 2>/dev/null || true
    } >"$WG_DIR/$1.conf.new"
    mv "$WG_DIR/$1.conf.new" "$WG_DIR/$1.conf" )
}

# (ri)avvia un servizio, anche senza systemd (contenitori di prova)
svc_restart() {
  local svc=$1
  if has_systemd; then
    systemctl enable "$svc" >/dev/null 2>&1 || true
    systemctl restart "$svc" || { journalctl -u "$svc" -n 25 --no-pager >&2; die "Il servizio $svc non si è avviato"; }
    return 0
  fi
  case "$svc" in
    wg-quick@*) local i=${svc#wg-quick@}; wg-quick down "$i" >/dev/null 2>&1 || true; wg-quick up "$i" >/dev/null 2>&1 || die "WireGuard ($i) non si è avviato" ;;
    tor@default|tor) pkill -x tor 2>/dev/null || true; sleep 1
      install -d -o debian-tor -g debian-tor -m 2755 /run/tor
      tor --defaults-torrc /usr/share/tor/tor-service-defaults-torrc -f /etc/tor/torrc --RunAsDaemon 1 >/tmp/varco-tor.log 2>&1 || true
      sleep 2; pgrep -x tor >/dev/null || { tail -5 /tmp/varco-tor.log >&2; die "Tor non si è avviato"; } ;;
  esac
}

# add_client_quiet NOME [tor]
add_client_quiet() {
  local name=$1 kind=${2:-} n key pub psk
  local peers="$WG_DIR/peers.conf" net4=$WG_NET4 net6=$WG_NET6 port=$WG_PORT dns="1.1.1.1, 9.9.9.9"
  if [[ $kind == tor ]]; then
    peers="$WG_DIR/peers-tor.conf" net4=$WGT_NET4 net6=$WGT_NET6 port=$WGT_PORT dns="$WGT_NET4.1"
  fi
  [[ $name =~ ^[A-Za-z0-9_-]{1,32}$ ]] || die "Nome profilo non valido: usa lettere, numeri, - e _"
  [[ -f $WG_DIR/clients/$name.conf ]] && die "Il profilo $name esiste già"
  n=$(( $(grep -c '^\[Peer\]' "$peers" 2>/dev/null || true) + 2 ))
  (( n < 254 )) || die "Raggiunto il numero massimo di profili"
  local old_umask; old_umask=$(umask); umask 077
  key=$(wg genkey); pub=$(wg pubkey <<<"$key"); psk=$(wg genpsk)
  cat >>"$peers" <<EOF

[Peer]
# $name
PublicKey = $pub
PresharedKey = $psk
AllowedIPs = $net4.$n/32, $net6::$n/128
EOF
  local meta
  if [[ $kind == tor ]]; then
    meta=$(tor_meta)
  else
    meta=$(jq -cn --arg n "$NAME" --arg c "$COUNTRY" --arg ci "$CITY" '{n:$n,c:$c,ci:$ci}')
  fi
  cat >"$WG_DIR/clients/$name.conf" <<EOF
# Varco: $meta
[Interface]
PrivateKey = $key
Address = $net4.$n/32, $net6::$n/128
DNS = $dns

[Peer]
PublicKey = $(cat "$WG_DIR/server.pub")
PresharedKey = $psk
Endpoint = $PUBLIC_IP:$port
AllowedIPs = 0.0.0.0/0, ::/0
PersistentKeepalive = 25
EOF
  umask "$old_umask"
}

# add_client [tor]
add_client() {
  [[ -f $WG_DIR/$WG_IF.conf ]] || die "WireGuard non è installato su questo server"
  load_saved
  local iface=$WG_IF
  if [[ ${1:-} == tor ]]; then
    [[ $WITH_TOR -eq 1 ]] || die "Tor non è installato su questo server (rilancia lo script senza --no-tor)"
    iface=$WGT_IF
  fi
  add_client_quiet "$CLIENT" "${1:-}"
  write_wg_conf
  if wg show "$iface" >/dev/null 2>&1; then
    wg syncconf "$iface" <(wg-quick strip "$iface")
  fi
  ok "Profilo $CLIENT creato"
  show_wg_client "$CLIENT"
}

# ----------------------------------------------------------------------------- Tor
tor_exit_cc() { if [[ $TOR_EXIT =~ ^[A-Z]{2}$ ]]; then echo "$TOR_EXIT"; fi; }
tor_exit_label() { local c; c=$(tor_exit_cc); echo "${c:-automatica}"; }
tor_meta() { jq -cn --arg n "$NAME · Tor" --arg c "$(tor_exit_cc)" --arg ci "Uscita Tor: $(tor_exit_label)" '{n:$n,c:$c,ci:$ci,tor:true}'; }

setup_tor() {
  [[ $WITH_TOR -eq 1 ]] || return 0
  say "Configuro Tor sopra la VPN (uscita: $(tor_exit_label))…"
  local block
  block=$(
    echo "## >>> Varco (generato da install.sh: non modificare questo blocco)"
    echo "HTTPTunnelPort 127.0.0.1:9080"
    if [[ $WITH_WG -eq 1 ]]; then
      echo "VirtualAddrNetworkIPv4 10.192.0.0/10"
      echo "AutomapHostsOnResolve 1"
      echo "TransPort $WGT_NET4.1:9040 IsolateClientAddr IsolateDestAddr"
      echo "DNSPort $WGT_NET4.1:5353"
    fi
    local cc; cc=$(tor_exit_cc)
    if [[ -n $cc ]]; then
      echo "ExitNodes {${cc,,}}"
      echo "StrictNodes 1"
    fi
    echo "## <<< Varco"
  )
  touch /etc/tor/torrc
  awk '/^## >>> Varco/{skip=1} !skip{print} /^## <<< Varco/{skip=0}' /etc/tor/torrc >/etc/tor/torrc.new
  printf '%s\n' "$block" >>/etc/tor/torrc.new
  mv /etc/tor/torrc.new /etc/tor/torrc
  # All'avvio del server Tor deve partire dopo l'interfaccia WireGuard su cui ascolta.
  if has_systemd && [[ $WITH_WG -eq 1 ]]; then
    mkdir -p /etc/systemd/system/tor@default.service.d
    printf '[Unit]\nAfter=wg-quick@%s.service\nWants=wg-quick@%s.service\n' "$WGT_IF" "$WGT_IF" >/etc/systemd/system/tor@default.service.d/varco.conf
    systemctl daemon-reload
  fi
  # i profili Tor già creati mostrano il paese di uscita aggiornato
  local f meta; meta=$(tor_meta)
  for f in "$WG_DIR"/clients/*.conf; do
    [[ -f $f ]] && grep -q '"tor":true' "$f" && sed -i "1s|^# Varco: .*|# Varco: ${meta//|/}|" "$f"
  done
  tor --verify-config -f /etc/tor/torrc >/tmp/varco-tor-check.log 2>&1 || { tail -5 /tmp/varco-tor-check.log >&2; die "Configurazione di Tor non valida"; }
  if has_systemd; then systemctl enable tor >/dev/null 2>&1 || true; svc_restart tor@default; else svc_restart tor; fi
  say "Attendo che Tor si colleghi alla sua rete (di solito meno di un minuto)…"
  local i out=""
  for i in $(seq 1 24); do
    out=$(curl -s --noproxy '' --max-time 15 --proxy http://127.0.0.1:9080 https://check.torproject.org/api/ip 2>/dev/null || true)
    grep -q '"IsTor":true' <<<"$out" && break
    sleep 5
  done
  if grep -q '"IsTor":true' <<<"$out"; then
    ok "Tor attivo: uscita $(jq -r .IP <<<"$out" 2>/dev/null) (paese di uscita: $(tor_exit_label))"
  else
    warn "Tor non è ancora collegato. Può servire qualche minuto in più (o la rete Tor è bloccata dal provider)."
  fi
}

# Pannello di controllo per l'app (solo dentro i tunnel): scelta del paese di uscita Tor senza comandi.
setup_ctl() {
  [[ $WITH_TOR -eq 1 && $WITH_WG -eq 1 ]] || return 0
  install -d -m 0755 /usr/local/lib/varco
  cat >/usr/local/lib/varco/varco-ctl.py <<'PY'
#!/usr/bin/env python3
"""Varco — pannello di controllo del server, raggiungibile SOLO dentro i tunnel WireGuard.
Permette all'app di scegliere il paese di uscita di Tor senza comandi.

GET  /tor            -> {"exit": "DE" | "", "running": true}
GET  /tor/countries  -> {"countries": {"DE": 412, "NL": 230, ...}}  (nodi di uscita Tor attivi per paese)
POST /tor?exit=DE    -> cambia paese di uscita ("auto" = qualunque)
"""
import json, os, re, subprocess, sys, threading, time, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

TORRC = "/etc/tor/torrc"
ENV = "/etc/varco/server.env"
CLIENTS = "/etc/wireguard/clients"
PORT = 8077
_cache = {"t": 0, "data": None}
_lock = threading.Lock()


def current_exit():
    try:
        for line in open(TORRC):
            m = re.match(r"^ExitNodes \{([a-z]{2})\}", line.strip())
            if m:
                return m.group(1).upper()
    except OSError:
        pass
    return ""


def set_exit(cc):
    with _lock:
        lines = open(TORRC).read().splitlines()
        out, inside = [], False
        for l in lines:
            if l.startswith("## >>> Varco"):
                inside = True
            if inside and (l.startswith("ExitNodes ") or l.startswith("StrictNodes ")):
                continue
            if inside and l.startswith("## <<< Varco"):
                if cc:
                    out += ["ExitNodes {%s}" % cc.lower(), "StrictNodes 1"]
                inside = False
            out.append(l)
        tmp = TORRC + ".new"
        open(tmp, "w").write("\n".join(out) + "\n")
        os.replace(tmp, TORRC)
        # memoria della scelta (rilanci di install.sh) ed etichette dei profili
        try:
            env = open(ENV).read()
            env = re.sub(r"(?m)^TOR_EXIT=.*$", "TOR_EXIT=" + cc, env) if "TOR_EXIT=" in env else env + "TOR_EXIT=%s\n" % cc
            open(ENV, "w").write(env)
        except OSError:
            pass
        label = cc or "automatica"
        for f in os.listdir(CLIENTS) if os.path.isdir(CLIENTS) else []:
            p = os.path.join(CLIENTS, f)
            try:
                t = open(p).read()
                if '"tor":true' in t:
                    t = re.sub(r'"c":"[A-Z]*"', '"c":"%s"' % cc, t, count=1)
                    t = re.sub(r'"ci":"Uscita Tor: [^"]*"', '"ci":"Uscita Tor: %s"' % label, t, count=1)
                    open(p, "w").write(t)
            except OSError:
                pass
        # Tor rilegge la configurazione senza fermarsi (i nuovi percorsi usano subito il paese scelto,
        # nessuna interruzione per chi è collegato); se non è in funzione, lo avvio.
        if os.path.isdir("/run/systemd/system"):
            if subprocess.run(["systemctl", "reload", "tor@default"], check=False).returncode != 0:
                subprocess.run(["systemctl", "restart", "tor@default"], check=False)
        elif subprocess.run(["pkill", "-HUP", "-x", "tor"], check=False).returncode != 0:
            time.sleep(1)
            os.makedirs("/run/tor", exist_ok=True)
            subprocess.run(["chown", "debian-tor:debian-tor", "/run/tor"], check=False)
            subprocess.run(["tor", "--defaults-torrc", "/usr/share/tor/tor-service-defaults-torrc", "-f", TORRC, "--RunAsDaemon", "1"], check=False)


def exit_countries():
    if _cache["data"] and time.time() - _cache["t"] < 6 * 3600:
        return _cache["data"]
    url = "https://onionoo.torproject.org/details?flag=Exit&running=true&fields=country"
    req = urllib.request.Request(url, headers={"User-Agent": "Varco"})
    data = json.load(urllib.request.urlopen(req, timeout=40))
    counts = {}
    for r in data.get("relays", []):
        c = (r.get("country") or "").upper()
        if len(c) == 2:
            counts[c] = counts.get(c, 0) + 1
    _cache.update(t=time.time(), data=counts)
    return counts


class H(BaseHTTPRequestHandler):
    def _send(self, code, obj):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def log_message(self, *a):
        pass  # nessun registro

    def do_GET(self):
        u = urlparse(self.path)
        if u.path == "/tor":
            running = subprocess.run(["pgrep", "-x", "tor"], capture_output=True).returncode == 0
            return self._send(200, {"exit": current_exit(), "running": running})
        if u.path == "/tor/countries":
            try:
                return self._send(200, {"countries": exit_countries()})
            except Exception as e:
                return self._send(502, {"error": "elenco dei nodi Tor non disponibile: %s" % e})
        self._send(404, {"error": "sconosciuto"})

    def do_POST(self):
        u = urlparse(self.path)
        if u.path != "/tor":
            return self._send(404, {"error": "sconosciuto"})
        cc = (parse_qs(u.query).get("exit") or [""])[0].upper()
        if cc == "AUTO":
            cc = ""
        if cc and not re.fullmatch(r"[A-Z]{2}", cc):
            return self._send(400, {"error": "paese non valido"})
        set_exit(cc)
        self._send(200, {"exit": cc})


def main():
    addrs = sys.argv[1:] or ["10.66.66.1", "10.67.67.1"]
    servers = []
    for a in addrs:
        for _ in range(30):  # l'interfaccia WireGuard può arrivare qualche secondo dopo
            try:
                s = ThreadingHTTPServer((a, PORT), H)
                servers.append(s)
                break
            except OSError:
                time.sleep(2)
    if not servers:
        sys.exit("nessun indirizzo disponibile")
    for s in servers[1:]:
        threading.Thread(target=s.serve_forever, daemon=True).start()
    servers[0].serve_forever()


if __name__ == "__main__":
    main()
PY
  chmod 0755 /usr/local/lib/varco/varco-ctl.py
  if has_systemd; then
    cat >/etc/systemd/system/varco-ctl.service <<EOF
[Unit]
Description=Varco - controllo dall'app (solo dentro i tunnel WireGuard)
After=wg-quick@$WG_IF.service wg-quick@$WGT_IF.service
Wants=wg-quick@$WG_IF.service wg-quick@$WGT_IF.service

[Service]
ExecStart=/usr/bin/python3 /usr/local/lib/varco/varco-ctl.py $WG_NET4.1 $WGT_NET4.1
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
    systemctl daemon-reload
    svc_restart varco-ctl
  else
    pkill -f varco-ctl.py 2>/dev/null || true
    nohup python3 /usr/local/lib/varco/varco-ctl.py "$WG_NET4.1" "$WGT_NET4.1" >/dev/null 2>&1 &
  fi
  ok "Controllo dall'app attivo (paese di uscita Tor scelto dal telefono o dal PC)"
}

# ----------------------------------------------------------------------------- firewall
open_firewall() {
  if command -v ufw >/dev/null && grep -q "Status: active" <<<"$(ufw status 2>/dev/null)"; then
    say "Apro le porte nel firewall (ufw)…"
    ufw allow 80/tcp >/dev/null; ufw allow "$PROXY_PORT"/tcp >/dev/null
    if [[ $WITH_WG -eq 1 ]]; then
      ufw allow "$WG_PORT"/udp >/dev/null
      ufw route allow in on "$WG_IF" out on "$(default_iface)" >/dev/null
    fi
    if [[ $WITH_TOR -eq 1 ]]; then
      ufw allow "$TOR_PROXY_PORT"/tcp >/dev/null
      [[ $WITH_WG -eq 1 ]] && ufw allow "$WGT_PORT"/udp >/dev/null
    fi
    ok "Porte aperte"
  fi
}

# ----------------------------------------------------------------------------- riepilogo
show_wg_client() {
  local f="$WG_DIR/clients/$1.conf"
  [[ -f $f ]] || return 0
  echo
  if [[ $1 == tor* ]] || grep -q '"tor":true' "$f"; then
    echo "${c_b}Tor sopra la VPN — profilo \"$1\"${c_0} (uscita Tor: $(tor_exit_label))"
  else
    echo "${c_b}VPN completa (WireGuard) — profilo \"$1\"${c_0}"
  fi
  echo "Inquadra il QR con l'app WireGuard (o Varco) sul telefono, oppure importa il file $f"
  command -v qrencode >/dev/null && qrencode -t ansiutf8 <"$f"
}

summary() {
  echo
  echo "${c_ok}${c_b}════════════════  SERVER VARCO PRONTO  ════════════════${c_0}"
  echo "Server:  $NAME  ($CITY, $COUNTRY)   Indirizzo: $DOMAIN"
  echo
  echo "${c_b}Per l'estensione del browser${c_0} — incolla questo codice in Varco (+ Aggiungi server):"
  echo
  echo "  $(import_code)"
  echo
  echo "Tienilo privato: contiene la password del server."
  if [[ $WITH_TOR -eq 1 ]]; then
    echo
    echo "${c_b}Per l'estensione, Tor sopra la VPN${c_0} (uscita Tor: $(tor_exit_label)) — secondo codice:"
    echo
    echo "  $(import_code "$TOR_PROXY_PORT" "$NAME · Tor" "$(tor_exit_cc)")"
  fi
  if [[ $WITH_WG -eq 1 ]]; then
    for f in "$WG_DIR"/clients/*.conf; do [[ -f $f ]] && show_wg_client "$(basename "$f" .conf)"; done
    echo "Per un altro dispositivo:  sudo bash $0 --add-client telefono"
    [[ $WITH_TOR -eq 1 ]] && echo "Profilo Tor in più:        sudo bash $0 --add-tor-client telefono-tor"
  fi
  [[ $WITH_TOR -eq 1 ]] && echo "Il paese di uscita di Tor si sceglie dall'app Varco (o qui: sudo bash $0 --tor-exit DE)"
  echo
  echo "Per rivedere tutto:        sudo bash $0 --show"
  local ports="TCP 80, TCP $PROXY_PORT"
  [[ $WITH_WG -eq 1 ]] && ports="$ports, UDP $WG_PORT"
  [[ $WITH_TOR -eq 1 ]] && ports="$ports, TCP $TOR_PROXY_PORT"
  [[ $WITH_TOR -eq 1 && $WITH_WG -eq 1 ]] && ports="$ports, UDP $WGT_PORT"
  echo "Ricorda: se il provider ha un firewall (AWS, Oracle, Google Cloud…), apri $ports."
}

load_saved() {
  [[ -f $VARCO_DIR/server.env ]] || die "Nessuna installazione Varco trovata"
  DOMAIN=$(conf_get DOMAIN); PUBLIC_IP=$(conf_get PUBLIC_IP); NAME=$(conf_get NAME)
  COUNTRY=$(conf_get COUNTRY); CITY=$(conf_get CITY); PROXY_USER=$(conf_get PROXY_USER)
  PROXY_PASS=$(conf_get PROXY_PASS); WITH_WG=$(conf_get WITH_WG)
  WITH_TOR=$(conf_get WITH_TOR); TOR_EXIT=$(conf_get TOR_EXIT)
  [[ -n $WITH_TOR ]] || WITH_TOR=0
}

uninstall() {
  say "Rimuovo Varco…"
  if has_systemd; then
    systemctl disable --now "wg-quick@$WG_IF" 2>/dev/null || true
    systemctl disable --now "wg-quick@$WGT_IF" 2>/dev/null || true
    systemctl disable --now varco-ctl 2>/dev/null || true
    rm -f /etc/systemd/system/varco-ctl.service
    rm -rf /etc/systemd/system/tor@default.service.d/varco.conf
    systemctl disable --now squid 2>/dev/null || true
  fi
  [[ -f /etc/squid/squid.conf.orig ]] && mv /etc/squid/squid.conf.orig /etc/squid/squid.conf
  rm -rf "$SQUID_DIR" "$VARCO_DIR" /usr/local/lib/varco /etc/sysctl.d/99-varco.conf /etc/letsencrypt/renewal-hooks/deploy/varco.sh
  rm -f "$WG_DIR/$WG_IF.conf" "$WG_DIR/$WGT_IF.conf" "$WG_DIR/peers.conf" "$WG_DIR/peers-tor.conf" "$WG_DIR/server.key" "$WG_DIR/server.pub"
  if [[ -f /etc/tor/torrc ]]; then
    awk '/^## >>> Varco/{skip=1} !skip{print} /^## <<< Varco/{skip=0}' /etc/tor/torrc >/etc/tor/torrc.new && mv /etc/tor/torrc.new /etc/tor/torrc
    if has_systemd; then systemctl restart tor 2>/dev/null || true; fi
  fi
  rm -rf "$WG_DIR/clients"
  ok "Fatto. I pacchetti (squid, wireguard, tor, certbot) restano installati."
}

# ----------------------------------------------------------------------------- main
case "$ACTION" in
  show) load_saved; summary; exit 0 ;;
  uninstall) uninstall; exit 0 ;;
  add-client) [[ -n $CLIENT ]] || die "Indica un nome: --add-client telefono"; add_client; exit 0 ;;
  add-tor-client) [[ -n $CLIENT ]] || die "Indica un nome: --add-tor-client telefono-tor"; add_client tor; exit 0 ;;
esac

mkdir -p "$VARCO_DIR"; chmod 700 "$VARCO_DIR"
if ! command -v curl >/dev/null || ! command -v openssl >/dev/null; then
  apt-get update -qq; apt-get install -y -qq curl openssl >/dev/null
fi

# Tor: attivo di default; una scelta fatta in un'installazione precedente resta valida
[[ -n $WITH_TOR ]] || WITH_TOR=$(conf_get WITH_TOR)
[[ -n $WITH_TOR ]] || WITH_TOR=1
[[ -n $TOR_EXIT ]] || TOR_EXIT=$(conf_get TOR_EXIT)
TOR_EXIT=$(tr '[:lower:]' '[:upper:]' <<<"${TOR_EXIT:-}")
[[ $TOR_EXIT =~ ^[A-Z]{2}$ ]] || TOR_EXIT=""

say "Rilevo l'indirizzo pubblico del server…"
PUBLIC_IP=${VARCO_PUBLIC_IP:-$(public_ip)} || die "Indirizzo pubblico non rilevato: il server è connesso a internet?"
ok "Indirizzo: $PUBLIC_IP"

install_packages

if [[ -z $COUNTRY || -z $CITY ]]; then
  geo=$(curl -fsS --max-time 6 "https://ipinfo.io/$PUBLIC_IP/json" 2>/dev/null || echo '{}')
  [[ -n $COUNTRY ]] || COUNTRY=$(jq -r '.country // empty' <<<"$geo")
  [[ -n $CITY ]] || CITY=$(jq -r '.city // empty' <<<"$geo")
fi
COUNTRY=$(tr '[:lower:]' '[:upper:]' <<<"${COUNTRY:-}")
[[ $COUNTRY =~ ^[A-Z]{2}$ ]] || COUNTRY=""
[[ -n $DOMAIN ]] || DOMAIN=$(conf_get DOMAIN)
[[ -n $DOMAIN ]] || DOMAIN="${PUBLIC_IP//./-}.sslip.io"
[[ -n $NAME ]] || NAME=$(conf_get NAME)
[[ -n $NAME ]] || NAME="${CITY:-Server} ${COUNTRY:-}"
NAME=$(echo "$NAME" | xargs)
PROXY_USER=$(conf_get PROXY_USER); PROXY_PASS=$(conf_get PROXY_PASS)
[[ -n $PROXY_USER ]] || PROXY_USER="v$(rand 12 | tr '[:upper:]' '[:lower:]')"
[[ -n $PROXY_PASS ]] || PROXY_PASS=$(rand 28)
save_env

open_firewall
obtain_cert
setup_wireguard
setup_tor
setup_ctl
setup_proxy
summary
