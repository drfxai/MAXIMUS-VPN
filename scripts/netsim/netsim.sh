#!/usr/bin/env bash
# Filtered-network simulator (Linux, root): two network namespaces and the filters of a heavily filtered network.
#
#   msim-c  the "phone/PC": every filter of a profile is applied here (iptables OUTPUT, tc netem on its link).
#   msim-r  the "internet side": router to the host's internet (NAT), dnsmasq resolver, local test servers.
#
# Profiles (one at a time, `netsim.sh apply <profile>`):
#   baseline    nothing filtered
#   udp-block   all UDP dropped except DNS to the simulator's resolver (QUIC, WireGuard, WebRTC/STUN die)
#   cf-block    Cloudflare's published IPv4 ranges dropped (TCP and UDP)
#   sni-reset   TLS ClientHellos naming a test-list SNI get a TCP reset
#   dns-poison  every DNS query is hijacked to the simulator's resolver, which answers test-list names with a bogus IP
#   lossy       60 ms +/- 20 ms delay and 1 % loss on the client link
#   combined    all of the above together
#
# The test lists are synthetic names plus one public site; nothing here targets or evades a real provider's controls.
# Only the simulator's own namespaces get filters; the host gets one NAT + FORWARD rule pair, removed by `down`.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
C=msim-c R=msim-r
C_IP=10.200.1.2 R_IP=10.200.1.1 RH_IP=10.200.2.2 H_IP=10.200.2.1
# A server address inside Cloudflare's 104.16.0.0/13 range, owned by the simulator (emulates a Cloudflare-hosted server).
CF_SIM_IP=104.16.250.10
POISON_IP=10.10.34.36
TEST_SNI=(sni-blocked.maximus.test blocked.example)
TEST_DNS=(dns-blocked.maximus.test www.wikipedia.org)
STATE=${NETSIM_STATE:-/tmp/netsim}
PROFILES=(baseline udp-block cf-block sni-reset dns-poison lossy combined)

# nft-based iptables where the kernel has it (CI runners), the legacy one otherwise.
IPT=${IPTABLES:-iptables}
if ! "$IPT" -w -L -n >/dev/null 2>&1 && command -v iptables-legacy >/dev/null; then IPT=iptables-legacy; fi

cex() { ip netns exec "$C" "$@"; }
rex() { ip netns exec "$R" "$@"; }

up() {
  down >/dev/null 2>&1 || true
  mkdir -p "$STATE" "/etc/netns/$C"
  ip netns add "$C"; ip netns add "$R"
  ip link add mc0 type veth peer name mr0
  ip link set mc0 netns "$C"; ip link set mr0 netns "$R"
  ip link add mh1 type veth peer name mr1
  ip link set mr1 netns "$R"
  cex ip addr add "$C_IP/24" dev mc0; cex ip link set mc0 up; cex ip link set lo up
  cex ip route add default via "$R_IP"
  # IPv4 only, like many filtered mobile networks; no IPv6 path around the filters.
  cex sysctl -qw net.ipv6.conf.all.disable_ipv6=1
  rex ip addr add "$R_IP/24" dev mr0; rex ip link set mr0 up; rex ip link set lo up
  rex ip addr add "$RH_IP/24" dev mr1; rex ip link set mr1 up
  rex ip addr add "$CF_SIM_IP/32" dev lo
  rex ip route add default via "$H_IP"
  rex sysctl -qw net.ipv4.ip_forward=1
  rex "$IPT" -t nat -A POSTROUTING -s 10.200.1.0/24 -o mr1 -j MASQUERADE
  ip addr add "$H_IP/24" dev mh1; ip link set mh1 up
  sysctl -qw net.ipv4.ip_forward=1
  "$IPT" -t nat -A POSTROUTING -s 10.200.2.0/24 ! -o mh1 -j MASQUERADE
  "$IPT" -I FORWARD -i mh1 -j ACCEPT
  "$IPT" -I FORWARD -o mh1 -j ACCEPT
  echo "nameserver $R_IP" > "/etc/netns/$C/resolv.conf"
  upstream_dns > "$STATE/upstream"
  start_dns clean
  echo "netsim up: client $C ($C_IP) -> router $R ($R_IP)"
}

upstream_dns() {
  # The host's own resolver when it is a plain address; otherwise a public one.
  local ns
  ns="$(awk '/^nameserver/ {print $2; exit}' /etc/resolv.conf 2>/dev/null || true)"
  case "$ns" in ""|127.*|::1) echo 8.8.8.8 ;; *) echo "$ns" ;; esac
}

start_dns() {
  local mode="$1" conf="$STATE/dnsmasq.conf"
  [ -f "$STATE/dnsmasq.pid" ] && kill "$(cat "$STATE/dnsmasq.pid")" 2>/dev/null || true
  {
    echo "listen-address=$R_IP"; echo "bind-interfaces"; echo "no-resolv"; echo "no-hosts"
    echo "server=$(cat "$STATE/upstream")"
    echo "pid-file=$STATE/dnsmasq.pid"; echo "cache-size=0"
    # Names of the simulator's own servers.
    echo "address=/cdn.maximus.test/$R_IP"
    if [ "$mode" = poison ]; then
      for n in "${TEST_DNS[@]}"; do echo "address=/$n/$POISON_IP"; done
    else
      # The synthetic test name is one of the simulator's servers while DNS is clean.
      echo "address=/dns-blocked.maximus.test/$R_IP"
    fi
  } > "$conf"
  rex dnsmasq --conf-file="$conf"
}

reset_filters() {
  cex "$IPT" -F OUTPUT; cex "$IPT" -t nat -F OUTPUT
  cex tc qdisc del dev mc0 root 2>/dev/null || true
  start_dns clean
}

f_udp() {
  cex "$IPT" -A OUTPUT -o lo -j ACCEPT
  cex "$IPT" -A OUTPUT -p udp -d "$R_IP" --dport 53 -j ACCEPT
  cex "$IPT" -A OUTPUT -p udp -j DROP
}
f_cf() {
  # Cloudflare's published IPv4 list, the same pinned list the apps use (CloudflareRanges.kt).
  # Plus the public resolver's 1.1.1.0/24 and 1.0.0.0/24, which that list leaves out but the apps' cf probe uses.
  local r
  for r in $(python3 "$here/cf_ranges.py") 1.1.1.0/24 1.0.0.0/24; do cex "$IPT" -A OUTPUT -d "$r" -j DROP; done
}
f_sni() {
  modprobe xt_string 2>/dev/null || true
  local n
  for n in "${TEST_SNI[@]}"; do
    cex "$IPT" -A OUTPUT -p tcp ! -o lo -m string --algo bm --string "$n" -j REJECT --reject-with tcp-reset
  done
}
f_dns() {
  start_dns poison
  cex "$IPT" -t nat -A OUTPUT -p udp --dport 53 ! -d "$R_IP" -j DNAT --to-destination "$R_IP:53"
  cex "$IPT" -t nat -A OUTPUT -p tcp --dport 53 ! -d "$R_IP" -j DNAT --to-destination "$R_IP:53"
}
f_lossy() { modprobe sch_netem 2>/dev/null || true; cex tc qdisc add dev mc0 root netem delay 60ms 20ms loss 1%; }

apply() {
  local p="$1"
  reset_filters
  set -e
  case "$p" in
    baseline) ;;
    udp-block) f_udp ;;
    cf-block) f_cf ;;
    sni-reset) f_sni ;;
    dns-poison) f_dns ;;
    lossy) f_lossy ;;
    # DNS hijack first (nat), then the drops; lo stays open for local proxies.
    combined) f_dns; f_udp; f_cf; f_sni; f_lossy ;;
    *) echo "unknown profile $p (${PROFILES[*]})" >&2; return 2 ;;
  esac
  echo "$p" > "$STATE/profile"
}

down() {
  [ -f "$STATE/dnsmasq.pid" ] && kill "$(cat "$STATE/dnsmasq.pid")" 2>/dev/null || true
  ip netns pids "$C" 2>/dev/null | xargs -r kill 2>/dev/null || true
  ip netns pids "$R" 2>/dev/null | xargs -r kill 2>/dev/null || true
  ip netns del "$C" 2>/dev/null || true
  ip netns del "$R" 2>/dev/null || true
  ip link del mh1 2>/dev/null || true
  while "$IPT" -t nat -D POSTROUTING -s 10.200.2.0/24 ! -o mh1 -j MASQUERADE 2>/dev/null; do :; done
  while "$IPT" -D FORWARD -i mh1 -j ACCEPT 2>/dev/null; do :; done
  while "$IPT" -D FORWARD -o mh1 -j ACCEPT 2>/dev/null; do :; done
  rm -rf "/etc/netns/$C"
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  apply) apply "${2:?profile}" ;;
  profiles) printf '%s\n' "${PROFILES[@]}" ;;
  *) echo "usage: $0 up|down|apply <profile>|profiles" >&2; exit 2 ;;
esac
