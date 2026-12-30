#!/bin/sh
# Undo the MAXIMUS autopilot install (2026-12-30). Removes only what install.sh added.
#   sh rollback.sh iran     stops maximus-autopilot + carriers, restores pool-gen, re-enables pool-watch
#   sh rollback.sh abroad   stops frpc carriers, paqet server and rv-guard
# Existing tunnels (maximus-tunnel*, fast-yt*, edge-relay, backpack, Hiddify) are never touched.
set -u
ROLE=${1:?usage: rollback.sh iran|abroad}
L=/usr/local/lib/maximus/ap
PAQET_PORT=17391; PAQET_CLIENT_PORT=17392
[ -f /etc/maximus/ap/ap.env ] && . /etc/maximus/ap/ap.env
if [ "$ROLE" = iran ]; then
  systemctl disable --now maximus-autopilot.service maximus-ap-frps.service maximus-ap-paqet.service 2>/dev/null
  rm -f /etc/systemd/system/maximus-autopilot.service /etc/systemd/system/maximus-ap-frps.service
  # pool-gen without the autopilot members, then drop them from the running pool live (no restart)
  if [ -f /usr/local/lib/maximus/pool-gen.bak-autopilot ]; then
    cp -p /usr/local/lib/maximus/pool-gen.bak-autopilot /usr/local/lib/maximus/pool-gen
    /usr/local/lib/maximus/pool-gen
  fi
  for t in m-frtls m-frquic m-paqet; do
    /usr/local/lib/maximus/tunnel/xray api rmo --server=127.0.0.1:18091 "$t" >/dev/null 2>&1 || true
  done
  systemctl enable --now maximus-pool-watch.timer
  rm -rf /run/maximus-autopilot
elif [ "$ROLE" = abroad ]; then
  systemctl disable --now maximus-ap-frpc-tls.service maximus-ap-frpc-quic.service maximus-ap-paqet.service maximus-rv-guard.service 2>/dev/null
  rm -f /etc/systemd/system/maximus-ap-frpc-tls.service /etc/systemd/system/maximus-ap-frpc-quic.service /etc/systemd/system/maximus-rv-guard.service
else
  echo "role must be iran or abroad" >&2; exit 2
fi
# paqet: the unit's ExecStopPost already removed its iptables rules; make sure.
[ -x "$L/ap-paqet-fw" ] && for p in $PAQET_PORT $PAQET_CLIENT_PORT; do "$L/ap-paqet-fw" del "$p"; done
rm -f /etc/systemd/system/maximus-ap-paqet.service
systemctl daemon-reload
echo "autopilot ($ROLE) removed. Binaries and settings stay in $L and /etc/maximus/ap (delete by hand if wanted)."
