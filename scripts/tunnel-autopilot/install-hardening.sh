#!/bin/sh
# MAXIMUS tunnel hardening (2027-01-02, docs/tunnel-hardening-2027.md): additive carriers and the tier detector.
#   sh install-hardening.sh iran      frps-mux (TLS+yamux and WebSocket on FRP_MUX_PORT), dnstt client, maximus-tier
#   sh install-hardening.sh abroad    frpc-mux (TLS+yamux), frpc-ws (WebSocket, or WSS through a CDN), dnstt server
#   sh install-hardening.sh uninstall-iran | uninstall-abroad
# Reads /etc/maximus/ap/ap.env (see ap.env.example, section "Hardening"). Every carrier is opt-in: it is set up only
# when its variables are set. Nothing existing is changed: new units are maximus-hd-* and maximus-tier; the pool
# picks the new members up through pool-gen (m-frmux, m-frws, m-dns). Needs frps/frpc from install.sh.
#
# Test hooks (CI renders the files without root): AP_ETC, AP_LIB, AP_UNITS, AP_NO_SYSTEMD=1, AP_SKIP_FETCH=1.
set -eu
ROLE=${1:?usage: install-hardening.sh iran|abroad|uninstall-iran|uninstall-abroad}
HERE=$(cd "$(dirname "$0")" && pwd)
E=${AP_ETC:-/etc/maximus/ap}
L=${AP_LIB:-/usr/local/lib/maximus/ap}
U=${AP_UNITS:-/etc/systemd/system}
ENVF=$E/ap.env
REPO_ROOT=$(cd "$HERE/../.." 2>/dev/null && pwd || true)
# Server tools release for dnstt-server and the SOCKS helper (same files and hashes the app installs).
ST_TAG=server-tools-v8
ST_BASE=https://github.com/drfxai/MAXIMUS-VPN/releases/download/$ST_TAG
sysd() { [ "${AP_NO_SYSTEMD:-0}" = 1 ] || systemctl "$@"; }
own() { [ "${AP_NO_SYSTEMD:-0}" = 1 ] || chgrp maximus "$@"; }

case "$ROLE" in
  uninstall-iran|uninstall-abroad)
    for u in maximus-hd-frps-mux maximus-hd-dnstt-client maximus-tier maximus-hd-frpc-mux maximus-hd-frpc-ws \
             maximus-hd-dnstt-server maximus-hd-dns-socks; do
      sysd disable --now "$u.service" 2>/dev/null || true
      rm -f "$U/$u.service"
    done
    [ -x "$L/hd-dns53" ] && "$L/hd-dns53" del || true
    sysd daemon-reload || true
    echo "hardening ($ROLE) removed; settings stay in $E"
    exit 0 ;;
  iran|abroad) ;;
  *) echo "role must be iran, abroad, uninstall-iran or uninstall-abroad" >&2; exit 2 ;;
esac

[ -f "$ENVF" ] || { echo "missing $ENVF (copy ap.env.example and fill it)" >&2; exit 2; }
. "$ENVF"
mkdir -p "$E" "$L" "$U"
: "${FRP_MUX_PORT:=}" "${FRP_MUX_SOCKS:=}" "${FRP_WS_SOCKS:=}" "${FRP_CDN_HOST:=}" "${FRP_WS_PATH_HOST:=}"
: "${DNS_DOMAIN:=}" "${DNS_SOCKS:=}" "${DNS_RESOLVERS:=}" "${DNS_PUBKEY:=}" "${DNS_LOCAL_PORT:=5300}" "${DNS_UPSTREAM:=18107}"

hard='NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
LimitNOFILE=65535
Restart=always
RestartSec=3
StartLimitIntervalSec=0'
unit() { cat > "$U/$1"; }
installed=""

if [ "$ROLE" = iran ]; then
  if [ -n "$FRP_MUX_PORT" ] && { [ -n "$FRP_MUX_SOCKS" ] || [ -n "$FRP_WS_SOCKS" ]; }; then
    lo=${FRP_MUX_SOCKS:-$FRP_WS_SOCKS}; hi=${FRP_WS_SOCKS:-$FRP_MUX_SOCKS}
    [ "$lo" -le "$hi" ] || { t=$lo; lo=$hi; hi=$t; }
    # One frps with yamux: frpc over TLS (m-frmux) and frpc over WebSocket (m-frws) both land here. frps takes plain
    # WebSocket upgrades (/~!frp) on bindPort; frpc still wraps everything in its own TLS inside (tls.force), so a CDN
    # in front only sees WebSocket frames of TLS records.
    cat > "$E/frps-mux.toml" <<EOF
bindAddr = "0.0.0.0"
bindPort = $FRP_MUX_PORT
proxyBindAddr = "127.0.0.1"
allowPorts = [ { start = $lo, end = $hi } ]
auth.method = "token"
auth.token = "$FRP_TOKEN"
transport.tls.force = true
transport.tcpMux = true
transport.tcpMuxKeepaliveInterval = 20
transport.maxPoolCount = 8
transport.tcpKeepalive = 15
transport.heartbeatTimeout = 45
log.level = "warn"
log.to = "console"
EOF
    chmod 640 "$E/frps-mux.toml"; own "$E/frps-mux.toml"
    unit maximus-hd-frps-mux.service <<EOF
[Unit]
Description=MAXIMUS hardening: frp server for the multiplexed TCP carriers (TLS+yamux, WebSocket) on $FRP_MUX_PORT
After=network-online.target
Wants=network-online.target
[Service]
User=maximus
Group=maximus
ExecStart=$L/frps -c $E/frps-mux.toml
$hard
[Install]
WantedBy=multi-user.target
EOF
    installed="$installed maximus-hd-frps-mux"
  fi
  if [ -n "$DNS_DOMAIN" ] && [ -n "$DNS_SOCKS" ] && [ -n "$DNS_RESOLVERS" ] && [ -n "$DNS_PUBKEY" ]; then
    [ -x "$L/dnstt-client" ] || [ -x "$HERE/bin/dnstt-client" ] || [ "${AP_SKIP_FETCH:-0}" = 1 ] || {
      echo "no dnstt-client: build it with scripts/tunnel-autopilot/build-dnstt-client.sh and put it in $HERE/bin" >&2; exit 3; }
    [ -x "$HERE/bin/dnstt-client" ] && install -m 755 "$HERE/bin/dnstt-client" "$L/dnstt-client"
    args=""
    for r in $DNS_RESOLVERS; do args="$args -udp $r"; done
    # Hardened client (this repo's patches): -alphabet default writes names Iran does not cut like base32 ones,
    # -qps keeps under the rate some networks block, and the client exits when its session dies (systemd restarts it).
    unit maximus-hd-dnstt-client.service <<EOF
[Unit]
Description=MAXIMUS hardening: DNS-tunnel carrier to the server abroad through domestic resolvers (last resort)
After=network-online.target
Wants=network-online.target
[Service]
User=maximus
Group=maximus
ExecStart=$L/dnstt-client$args -pubkey $DNS_PUBKEY -alphabet default -qps ${DNS_QPS:-4} -handshake-timeout 45s $DNS_DOMAIN 127.0.0.1:$DNS_SOCKS
$hard
[Install]
WantedBy=multi-user.target
EOF
    installed="$installed maximus-hd-dnstt-client"
  fi
  install -m 755 "$HERE/maximus-tier" "$L/maximus-tier"
  [ -f "$E/tier.env" ] || install -m 640 "$HERE/tier.env" "$E/tier.env"
  unit maximus-tier.service <<EOF
[Unit]
Description=MAXIMUS tier detector: normal / heavy / udp-dead / throttled / nin, read by maximus-autopilot
After=network-online.target
Wants=network-online.target
[Service]
ExecStart=/usr/bin/python3 $L/maximus-tier
Restart=always
RestartSec=5
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
ReadWritePaths=/run
RuntimeDirectory=maximus-tier
RuntimeDirectoryPreserve=yes
StateDirectory=maximus-tier
[Install]
WantedBy=multi-user.target
EOF
  installed="$installed maximus-tier"
else
  if [ -n "$FRP_MUX_PORT" ]; then
    for kind in mux ws; do
      if [ $kind = mux ]; then rp=$FRP_MUX_SOCKS; proto=tcp; addr=$IRAN_HOST; port=$FRP_MUX_PORT; sni=$IRAN_HOST
      else
        rp=$FRP_WS_SOCKS
        if [ -n "$FRP_CDN_HOST" ]; then proto=wss; addr=$FRP_CDN_HOST; port=443; sni=$FRP_CDN_HOST
        else proto=websocket; addr=$IRAN_HOST; port=$FRP_MUX_PORT; sni=$IRAN_HOST; fi
      fi
      [ -n "$rp" ] || continue
      # Backhaul/rathole-style: a warm pool of multiplexed TCP connections (few flows, many streams), short heartbeats
      # so a silently dropped flow is replaced within ~30 s; standard TLS first byte so it looks like any TLS client.
      cat > "$E/frpc-$kind.toml" <<EOF
serverAddr = "$addr"
serverPort = $port
loginFailExit = false
auth.method = "token"
auth.token = "$FRP_TOKEN"
transport.protocol = "$proto"
transport.tls.enable = true
transport.tls.serverName = "$sni"
transport.tls.disableCustomTLSFirstByte = true
transport.tcpMux = true
transport.tcpMuxKeepaliveInterval = 20
transport.poolCount = 4
transport.dialServerTimeout = 8
transport.heartbeatInterval = 10
transport.heartbeatTimeout = 30
log.level = "warn"
log.to = "console"

[[proxies]]
name = "hd-socks-$kind"
type = "tcp"
remotePort = $rp
[proxies.plugin]
type = "socks5"
username = "$AP_SOCKS_USER"
password = "$AP_SOCKS_PASS"
EOF
      chmod 640 "$E/frpc-$kind.toml"; own "$E/frpc-$kind.toml"
      unit "maximus-hd-frpc-$kind.service" <<EOF
[Unit]
Description=MAXIMUS hardening: multiplexed frp carrier to the Iran relay ($proto)
After=network-online.target
Wants=network-online.target
[Service]
User=maximus
Group=maximus
ExecStart=$L/frpc -c $E/frpc-$kind.toml
$hard
[Install]
WantedBy=multi-user.target
EOF
      installed="$installed maximus-hd-frpc-$kind"
    done
  fi
  if [ -n "$DNS_DOMAIN" ]; then
    arch=$(uname -m); case "$arch" in x86_64|amd64) arch=amd64 ;; aarch64|arm64) arch=arm64 ;; esac
    for prog in dnstt-server maximus-socks; do
      [ -x "$L/$prog" ] && continue
      [ "${AP_SKIP_FETCH:-0}" = 1 ] && continue
      sha=$(awk -v n="$prog-linux-$arch" '$2==n{print $1}' "$HERE/server-tools.SHA256SUMS" 2>/dev/null || true)
      [ -n "$sha" ] || sha=$(awk -v n="$prog-linux-$arch" '$2==n{print $1}' "$REPO_ROOT/tools/server-tools/SHA256SUMS")
      t=$(mktemp); curl -fsSL -o "$t" "$ST_BASE/$prog-linux-$arch"
      echo "$sha  $t" | sha256sum -c - >/dev/null || { echo "checksum mismatch for $prog" >&2; rm -f "$t"; exit 3; }
      install -m 755 "$t" "$L/$prog"; rm -f "$t"
    done
    if [ ! -f "$E/dnstt.key" ] && [ "${AP_SKIP_FETCH:-0}" != 1 ]; then
      "$L/dnstt-server" -gen-key -privkey-file "$E/dnstt.key" -pubkey-file "$E/dnstt.pub" >/dev/null
      chmod 640 "$E/dnstt.key"; own "$E/dnstt.key"
    fi
    printf '%s:%s\n' "$AP_SOCKS_USER" "$AP_SOCKS_PASS" > "$E/dns-socks.auth"; chmod 640 "$E/dns-socks.auth"; own "$E/dns-socks.auth"
    install -m 755 "$HERE/hd-dns53" "$L/hd-dns53"
    unit maximus-hd-dns-socks.service <<EOF
[Unit]
Description=MAXIMUS hardening: loopback SOCKS behind the DNS-tunnel server
[Service]
User=maximus
Group=maximus
ExecStart=$L/maximus-socks -listen 127.0.0.1:$DNS_UPSTREAM -auth-file $E/dns-socks.auth
$hard
[Install]
WantedBy=multi-user.target
EOF
    unit maximus-hd-dnstt-server.service <<EOF
[Unit]
Description=MAXIMUS hardening: DNS-tunnel server for $DNS_DOMAIN (UDP 53 redirected to $DNS_LOCAL_PORT)
After=network-online.target maximus-hd-dns-socks.service
Wants=network-online.target maximus-hd-dns-socks.service
[Service]
User=maximus
Group=maximus
ExecStartPre=+$L/hd-dns53 add $DNS_LOCAL_PORT
ExecStart=$L/dnstt-server -udp :$DNS_LOCAL_PORT -privkey-file $E/dnstt.key $DNS_DOMAIN 127.0.0.1:$DNS_UPSTREAM
ExecStopPost=+$L/hd-dns53 del $DNS_LOCAL_PORT
$hard
[Install]
WantedBy=multi-user.target
EOF
    installed="$installed maximus-hd-dns-socks maximus-hd-dnstt-server"
    [ -f "$E/dnstt.pub" ] && echo "DNS tunnel public key (DNS_PUBKEY on the Iran relay): $(cat "$E/dnstt.pub")"
  fi
fi
sysd daemon-reload
echo "installed:${installed:- nothing (no hardening variables set)}"
echo "start with: systemctl enable --now$installed"
[ "$ROLE" = iran ] && echo "then re-run pool-gen and restart maximus-pool so m-frmux / m-frws / m-dns join the pool"
exit 0
