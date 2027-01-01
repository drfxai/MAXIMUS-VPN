#!/bin/sh
# MAXIMUS autopilot carriers: additive installer.
#   sh install.sh iran     on the Iran relay  (frps + paqet client + maximus-autopilot)
#   sh install.sh abroad   on the exit server (frpc TLS + frpc QUIC + paqet server + maximus-rv-guard)
# Reads /etc/maximus/ap/ap.env (see ap.env.example). Binaries come from ./bin next to this script
# or are downloaded and checked against the pinned SHA-256 below. Nothing existing is changed:
# new files live under /usr/local/lib/maximus/ap and /etc/maximus/ap, new units are maximus-ap-*,
# maximus-autopilot and maximus-rv-guard. Undo with rollback.sh <role>.
set -eu
ROLE=${1:?usage: install.sh iran|abroad}
HERE=$(cd "$(dirname "$0")" && pwd)
L=/usr/local/lib/maximus/ap
E=/etc/maximus/ap
ENVF=$E/ap.env
[ -f "$ENVF" ] || { echo "missing $ENVF (copy ap.env.example and fill it)" >&2; exit 2; }
. "$ENVF"
FRP_VER=0.73.0
FRP_SHA=9fdf16309634dcee8ef9158de71384a923b7d0ddaa9a20bce86bcbab4d79a32e
PAQET_VER=v1.0.0-alpha.22
PAQET_SHA=2c391dc4eb3627f6a0e9794063324ba2f2b4cf7145cd6c5f085a5dd7a00c33c7
mkdir -p "$L" "$E"
chmod 750 "$E"; chmod 600 "$ENVF"
getent group maximus >/dev/null || groupadd --system maximus
getent passwd maximus >/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin -g maximus maximus
chgrp maximus "$E"

fetch() { # name url sha -> $L/name (from ./bin when present)
  if [ -x "$HERE/bin/$1" ]; then install -m 755 "$HERE/bin/$1" "$L/$1"; return; fi
  t=$(mktemp -d); curl -fsSL -o "$t/a.tgz" "$2"
  echo "$3  $t/a.tgz" | sha256sum -c - >/dev/null || { echo "checksum mismatch for $2" >&2; rm -rf "$t"; exit 3; }
  tar xzf "$t/a.tgz" -C "$t"; f=$(find "$t" -type f -name "$4" | head -n1)
  install -m 755 "$f" "$L/$1"; rm -rf "$t"
}
[ -x "$L/frps" ] && [ -x "$L/frpc" ] || {
  fetch frps "https://github.com/fatedier/frp/releases/download/v$FRP_VER/frp_${FRP_VER}_linux_amd64.tar.gz" "$FRP_SHA" frps
  fetch frpc "https://github.com/fatedier/frp/releases/download/v$FRP_VER/frp_${FRP_VER}_linux_amd64.tar.gz" "$FRP_SHA" frpc; }
[ -x "$L/paqet" ] || fetch paqet "https://github.com/hanselime/paqet/releases/download/$PAQET_VER/paqet-linux-amd64-$PAQET_VER.tar.gz" "$PAQET_SHA" 'paqet_linux_amd64'
for f in ap-paqet-fw maximus-autopilot rv-guard; do [ -f "$HERE/$f" ] && install -m 755 "$HERE/$f" "$L/$f"; done

IFACE=$(ip route show default | awk '{for(i=1;i<NF;i++) if($i=="dev"){print $(i+1); exit}}')
GW=$(ip route show default | awk '{print $3; exit}')
ping -c1 -W1 "$GW" >/dev/null 2>&1 || true
GWMAC=$(ip neigh show "$GW" | awk '{for(i=1;i<NF;i++) if($i=="lladdr"){print $(i+1); exit}}')
[ -n "$GWMAC" ] || { echo "could not find the gateway MAC" >&2; exit 4; }

unit() { # name, then the unit text on stdin
  cat > "/etc/systemd/system/$1"
}
# Crash-loop hardening: restarts back off and stop after StartLimitBurst starts in StartLimitIntervalSec
# (maximus-autopilot then marks the path crash-looping, keeps the last fatal line and retries later).
# RestartSteps/RestartMaxDelaySec need systemd >= 254; older systemd gets a fixed 15 s delay.
SDV=$(systemctl --version 2>/dev/null | awk 'NR==1{print $2+0}')
if [ "${SDV:-0}" -ge 254 ]; then
  RESTART='Restart=always
RestartSec=5
RestartSteps=6
RestartMaxDelaySec=120'
else
  RESTART='Restart=always
RestartSec=15'
fi
LIMITS='StartLimitIntervalSec=300
StartLimitBurst=10'
hard="NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
LimitNOFILE=65535
$RESTART"

paqet_cfg() { # role local_ip local_port peer_ip peer_port
  {
    echo "role: \"$1\""
    echo 'log:'; echo '  level: "warn"'
    if [ "$1" = server ]; then echo 'listen:'; echo "  addr: \":$3\""; fi
    if [ "$1" = client ]; then
      echo 'socks5:'; echo "  - listen: \"127.0.0.1:$PAQET_SOCKS\""
      echo "    username: \"$AP_SOCKS_USER\""; echo "    password: \"$AP_SOCKS_PASS\""
    fi
    echo 'network:'; echo "  interface: \"$IFACE\""
    echo '  ipv4:'; echo "    addr: \"$2:$3\""; echo "    router_mac: \"$GWMAC\""
    if [ "$1" = client ]; then echo 'server:'; echo "  addr: \"$4:$5\""; fi
    # one KCP connection: paqet requires it when the client port is fixed (it is, for the RST rules)
    echo 'transport:'; echo '  protocol: "kcp"'; echo '  conn: 1'; echo "  key: \"$PAQET_KEY\""
    # windows sized for ~200 ms RTT: 2048 x 1350 B / 0.2 s is ~13 MB/s (the defaults cap at ~3.5 MB/s)
    echo '  kcp:'; echo '    mode: "fast"'; echo '    rcvwnd: 2048'; echo '    sndwnd: 2048'
  } > "$E/paqet.yaml"
  chmod 640 "$E/paqet.yaml"; chgrp maximus "$E/paqet.yaml"
}

if [ "$ROLE" = iran ]; then
  cat > "$E/frps.toml" <<EOF
bindAddr = "0.0.0.0"
bindPort = $FRP_PORT
quicBindPort = $FRP_PORT
proxyBindAddr = "127.0.0.1"
allowPorts = [ { start = $FRP_TLS_SOCKS, end = ${FRP_QUIC_SOCKS:-$FRP_TLS_SOCKS} } ]
auth.method = "token"
auth.token = "$FRP_TOKEN"
transport.tls.force = true
transport.tcpMux = false
transport.maxPoolCount = 16
transport.tcpKeepalive = 15
log.level = "warn"
log.to = "console"
EOF
  chmod 640 "$E/frps.toml"; chgrp maximus "$E/frps.toml"
  unit maximus-ap-frps.service <<EOF
[Unit]
Description=MAXIMUS autopilot: frp server for the abroad->Iran reverse carriers (TLS/TCP + QUIC)
After=network-online.target
Wants=network-online.target
$LIMITS
[Service]
User=maximus
Group=maximus
ExecStart=$L/frps -c $E/frps.toml
$hard
[Install]
WantedBy=multi-user.target
EOF
  paqet_cfg client "$IRAN_IP" "$PAQET_CLIENT_PORT" "$ABROAD_IP" "$PAQET_PORT"
  PQPORT=$PAQET_CLIENT_PORT
elif [ "$ROLE" = abroad ]; then
  # QUIC only when FRP_QUIC_SOCKS is set: many Iran data centres drop inbound UDP from abroad.
  for kind in tls ${FRP_QUIC_SOCKS:+quic}; do
    if [ $kind = tls ]; then proto=tcp; rp=$FRP_TLS_SOCKS; else proto=quic; rp=$FRP_QUIC_SOCKS; fi
    cat > "$E/frpc-$kind.toml" <<EOF
serverAddr = "$IRAN_HOST"
serverPort = $FRP_PORT
loginFailExit = false
auth.method = "token"
auth.token = "$FRP_TOKEN"
transport.protocol = "$proto"
transport.tls.enable = true
transport.tls.serverName = "$IRAN_HOST"
transport.tls.disableCustomTLSFirstByte = true
transport.tcpMux = false
transport.poolCount = 8
transport.dialServerTimeout = 8
transport.heartbeatInterval = 10
transport.heartbeatTimeout = 30
transport.quic.keepalivePeriod = 10
transport.quic.maxIdleTimeout = 30
log.level = "warn"
log.to = "console"

[[proxies]]
name = "ap-socks-$kind"
type = "tcp"
remotePort = $rp
[proxies.plugin]
type = "socks5"
username = "$AP_SOCKS_USER"
password = "$AP_SOCKS_PASS"
EOF
    chmod 640 "$E/frpc-$kind.toml"; chgrp maximus "$E/frpc-$kind.toml"
    unit "maximus-ap-frpc-$kind.service" <<EOF
[Unit]
Description=MAXIMUS autopilot: frp reverse carrier to the Iran relay over $kind
After=network-online.target
Wants=network-online.target
$LIMITS
[Service]
User=maximus
Group=maximus
ExecStart=$L/frpc -c $E/frpc-$kind.toml
$hard
[Install]
WantedBy=multi-user.target
EOF
  done
  paqet_cfg server "$ABROAD_IP" "$PAQET_PORT"
  PQPORT=$PAQET_PORT
else
  echo "role must be iran or abroad" >&2; exit 2
fi

# paqet needs raw sockets (root or CAP_NET_RAW) and its iptables rules, set and removed with the unit.
unit maximus-ap-paqet.service <<EOF
[Unit]
Description=MAXIMUS autopilot: paqet carrier (KCP in raw TCP packets, port $PQPORT)
After=network-online.target
Wants=network-online.target
$LIMITS
[Service]
ExecStartPre=$L/ap-paqet-fw add $PQPORT
ExecStart=$L/paqet run -c $E/paqet.yaml
ExecStopPost=$L/ap-paqet-fw del $PQPORT
AmbientCapabilities=CAP_NET_RAW CAP_NET_ADMIN
$hard
[Install]
WantedBy=multi-user.target
EOF

if [ "$ROLE" = iran ]; then
  [ -f "$E/autopilot.env" ] || install -m 640 "$HERE/autopilot.env" "$E/autopilot.env"
  unit maximus-autopilot.service <<EOF
[Unit]
Description=MAXIMUS autopilot: bulk-tested path ranking and make-before-break failover for the pool
After=maximus-pool.service
Wants=maximus-pool.service
$LIMITS
[Service]
ExecStart=/usr/bin/python3 $L/maximus-autopilot
$RESTART
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
ReadWritePaths=/run /etc/maximus/pool
RuntimeDirectory=maximus-autopilot
RuntimeDirectoryPreserve=yes
StateDirectory=maximus-autopilot
[Install]
WantedBy=multi-user.target
EOF
else
  [ -f "$E/rv-guard.env" ] || install -m 640 "$HERE/rv-guard.env" "$E/rv-guard.env"
  unit maximus-rv-guard.service <<EOF
[Unit]
Description=MAXIMUS reverse-link guard: resets reverse sockets that are open but stalled
After=maximus-tunnel.service
$LIMITS
[Service]
ExecStart=/usr/bin/python3 $L/rv-guard
$RESTART
NoNewPrivileges=yes
StateDirectory=maximus-rv-guard
[Install]
WantedBy=multi-user.target
EOF
fi
systemctl daemon-reload
echo "installed role $ROLE; start with: systemctl enable --now <units>"
