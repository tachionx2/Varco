#!/usr/bin/env bash
# =============================================================================
#  Varco — installazione del tuo server VPN personale
#  Per VPS con Ubuntu 22.04/24.04 o Debian 12/13 (da root).
#
#  Crea due servizi sullo stesso server:
#   1) Proxy HTTPS cifrato con password  -> per l'estensione Varco nel browser
#   2) WireGuard                          -> VPN completa per PC e telefono
#                                            (app Varco o app ufficiale WireGuard)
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
#    --add-client NOME  crea un altro profilo WireGuard (un dispositivo = un profilo)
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

DOMAIN="" EMAIL="" NAME="" COUNTRY="" CITY="" WITH_WG=1 ACTION=install CLIENT=""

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
    --add-client) ACTION=add-client; CLIENT="${2:-}"; shift 2 ;;
    --show) ACTION=show; shift ;;
    --uninstall) ACTION=uninstall; shift ;;
    -h|--help) sed -n '2,26p' "$0"; exit 0 ;;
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
EOF
  )
}

import_code() {
  jq -cn --arg n "$NAME" --arg c "$COUNTRY" --arg ci "$CITY" --arg h "$DOMAIN" \
    --arg u "$PROXY_USER" --arg pw "$PROXY_PASS" --argjson p "$PROXY_PORT" \
    '{n:$n,c:$c,ci:$ci,t:"https",h:$h,p:$p,u:$u,pw:$pw}' | b64url | sed 's/^/varco1:/'
}

# ----------------------------------------------------------------------------- pacchetti
install_packages() {
  say "Installo i pacchetti necessari…"
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  local pkgs=(curl jq openssl apache2-utils certbot iptables iproute2 ca-certificates)
  [[ $WITH_WG -eq 1 ]] && pkgs+=(wireguard-tools qrencode)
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
  write_wg_conf
  if has_systemd; then
    systemctl enable "wg-quick@$WG_IF" >/dev/null 2>&1
    systemctl restart "wg-quick@$WG_IF" || { journalctl -u "wg-quick@$WG_IF" -n 20 --no-pager >&2; die "WireGuard non si è avviato"; }
    wg show "$WG_IF" >/dev/null || die "WireGuard non risulta attivo"
  else
    warn "systemd assente: avvia WireGuard a mano con 'wg-quick up $WG_IF'"
  fi
  ok "WireGuard attivo sulla porta $WG_PORT (UDP)"
}

# Riscrive sempre wg0.conf da zero: parte fissa + tutti i profili in peers.conf.
write_wg_conf() {
  local ifc; ifc=$(default_iface)
  [[ -n $ifc ]] || die "Interfaccia di rete principale non trovata"
  local up="iptables -t nat -A POSTROUTING -s $WG_NET4.0/24 -o $ifc -j MASQUERADE; iptables -A FORWARD -i $WG_IF -j ACCEPT; iptables -A FORWARD -o $WG_IF -m state --state RELATED,ESTABLISHED -j ACCEPT; ip6tables -t nat -A POSTROUTING -s $WG_NET6::/64 -o $ifc -j MASQUERADE || true; ip6tables -A FORWARD -i $WG_IF -j ACCEPT || true; ip6tables -A FORWARD -o $WG_IF -m state --state RELATED,ESTABLISHED -j ACCEPT || true"
  local down=${up//-A /-D }
  ( umask 077
    {
      echo "# Varco — generato da install.sh: i profili stanno in peers.conf"
      echo "[Interface]"
      echo "Address = $WG_NET4.1/24, $WG_NET6::1/64"
      echo "ListenPort = $WG_PORT"
      echo "PrivateKey = $(cat "$WG_DIR/server.key")"
      echo "PostUp = $up"
      echo "PostDown = $down"
      cat "$WG_DIR/peers.conf" 2>/dev/null || true
    } >"$WG_DIR/$WG_IF.conf.new"
    mv "$WG_DIR/$WG_IF.conf.new" "$WG_DIR/$WG_IF.conf" )
}

add_client_quiet() {
  local name=$1 n key pub psk
  [[ $name =~ ^[A-Za-z0-9_-]{1,32}$ ]] || die "Nome profilo non valido: usa lettere, numeri, - e _"
  [[ -f $WG_DIR/clients/$name.conf ]] && die "Il profilo $name esiste già"
  n=$(( $(grep -c '^\[Peer\]' "$WG_DIR/peers.conf" 2>/dev/null || true) + 2 ))
  (( n < 254 )) || die "Raggiunto il numero massimo di profili"
  local old_umask; old_umask=$(umask); umask 077
  key=$(wg genkey); pub=$(wg pubkey <<<"$key"); psk=$(wg genpsk)
  cat >>"$WG_DIR/peers.conf" <<EOF

[Peer]
# $name
PublicKey = $pub
PresharedKey = $psk
AllowedIPs = $WG_NET4.$n/32, $WG_NET6::$n/128
EOF
  local meta
  meta=$(jq -cn --arg n "$NAME" --arg c "$COUNTRY" --arg ci "$CITY" '{n:$n,c:$c,ci:$ci}')
  cat >"$WG_DIR/clients/$name.conf" <<EOF
# Varco: $meta
[Interface]
PrivateKey = $key
Address = $WG_NET4.$n/32, $WG_NET6::$n/128
DNS = 1.1.1.1, 9.9.9.9

[Peer]
PublicKey = $(cat "$WG_DIR/server.pub")
PresharedKey = $psk
Endpoint = $PUBLIC_IP:$WG_PORT
AllowedIPs = 0.0.0.0/0, ::/0
PersistentKeepalive = 25
EOF
  umask "$old_umask"
}

add_client() {
  [[ -f $WG_DIR/$WG_IF.conf ]] || die "WireGuard non è installato su questo server"
  load_saved
  add_client_quiet "$CLIENT"
  write_wg_conf
  if has_systemd && systemctl is-active --quiet "wg-quick@$WG_IF"; then
    wg syncconf "$WG_IF" <(wg-quick strip "$WG_IF")
  fi
  ok "Profilo $CLIENT creato"
  show_wg_client "$CLIENT"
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
    ok "Porte aperte"
  fi
}

# ----------------------------------------------------------------------------- riepilogo
show_wg_client() {
  local f="$WG_DIR/clients/$1.conf"
  [[ -f $f ]] || return 0
  echo
  echo "${c_b}VPN completa (WireGuard) — profilo \"$1\"${c_0}"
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
  if [[ $WITH_WG -eq 1 ]]; then
    for f in "$WG_DIR"/clients/*.conf; do [[ -f $f ]] && show_wg_client "$(basename "$f" .conf)"; done
    echo "Per un altro dispositivo:  sudo bash $0 --add-client telefono"
  fi
  echo
  echo "Per rivedere tutto:        sudo bash $0 --show"
  echo "Ricorda: se il provider ha un firewall (AWS, Oracle, Google Cloud…), apri TCP 80, TCP $PROXY_PORT e UDP $WG_PORT."
}

load_saved() {
  [[ -f $VARCO_DIR/server.env ]] || die "Nessuna installazione Varco trovata"
  DOMAIN=$(conf_get DOMAIN); PUBLIC_IP=$(conf_get PUBLIC_IP); NAME=$(conf_get NAME)
  COUNTRY=$(conf_get COUNTRY); CITY=$(conf_get CITY); PROXY_USER=$(conf_get PROXY_USER)
  PROXY_PASS=$(conf_get PROXY_PASS); WITH_WG=$(conf_get WITH_WG)
}

uninstall() {
  say "Rimuovo Varco…"
  if has_systemd; then
    systemctl disable --now "wg-quick@$WG_IF" 2>/dev/null || true
    systemctl disable --now squid 2>/dev/null || true
  fi
  [[ -f /etc/squid/squid.conf.orig ]] && mv /etc/squid/squid.conf.orig /etc/squid/squid.conf
  rm -rf "$SQUID_DIR" "$VARCO_DIR" /etc/sysctl.d/99-varco.conf /etc/letsencrypt/renewal-hooks/deploy/varco.sh
  rm -f "$WG_DIR/$WG_IF.conf" "$WG_DIR/peers.conf" "$WG_DIR/server.key" "$WG_DIR/server.pub"
  rm -rf "$WG_DIR/clients"
  ok "Fatto. I pacchetti (squid, wireguard, certbot) restano installati."
}

# ----------------------------------------------------------------------------- main
case "$ACTION" in
  show) load_saved; summary; exit 0 ;;
  uninstall) uninstall; exit 0 ;;
  add-client) [[ -n $CLIENT ]] || die "Indica un nome: --add-client telefono"; add_client; exit 0 ;;
esac

mkdir -p "$VARCO_DIR"; chmod 700 "$VARCO_DIR"
if ! command -v curl >/dev/null || ! command -v openssl >/dev/null; then
  apt-get update -qq; apt-get install -y -qq curl openssl >/dev/null
fi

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
setup_proxy
setup_wireguard
summary
