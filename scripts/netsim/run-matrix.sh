#!/usr/bin/env bash
# Engine x profile matrix inside the filtered-network simulator (netsim.sh). Root, Linux.
#
#   SB=/path/to/sing-box [TOR_DIR=/path/to/tor-expert-bundle] [NETSIM_INTERNET=1] [OUT=build/netsim] \
#     sudo -E bash scripts/netsim/run-matrix.sh
#
# Engines:
#   personal-*   the Phase 3 personal-server profiles (TCP only), each against a local sing-box server on the
#                simulator's internet side, through the client's own sing-box (the core both apps already ship):
#                VLESS REALITY, VLESS over WebSocket+TLS, Trojan over gRPC+TLS, plus three variants that a filter is
#                expected to break (server on a Cloudflare-range IP, a test-list SNI, a poisoned server name).
#   ref-hysteria2  a UDP profile, for reference only: why personal servers refuse UDP profiles.
#   tor-snowflake / tor-webtunnel  (NETSIM_INTERNET=1 and TOR_DIR set) the official Tor Expert Bundle's tor + lyrebird
#                with the built-in Snowflake bridges and the app's public WebTunnel bridges, over the real internet.
#   hook:*       every executable scripts/netsim/hooks/*.sh, and $NETSIM_SELFTEST_CMD, run inside the client namespace
#                with NETSIM_PROFILE set; exit 0 = pass. TODO(netsim): the apps' headless selftest/classifier CLIs.
#
# Writes $OUT/results.jsonl, $OUT/classifier.jsonl and $OUT/netsim-matrix.md. Exit 0 unless the simulator itself
# could not start; a failing cell is a result, not an error (the CI job is non-blocking at first).
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"
: "${SB:?set SB to a sing-box binary}"
OUT="${OUT:-$root/build/netsim}"
NS="$here/netsim.sh"
BUDGET="${NETSIM_BUDGET:-25}"
TOR_BUDGET="${NETSIM_TOR_BUDGET:-150}"
PROFILES_RUN="${NETSIM_PROFILES:-baseline udp-block cf-block sni-reset dns-poison lossy combined}"
TOR_PROFILES="${NETSIM_TOR_PROFILES:-baseline udp-block combined}"
mkdir -p "$OUT"
work="$(mktemp -d)"
: > "$OUT/results.jsonl"; : > "$OUT/classifier.jsonl"
R_IP=10.200.1.1 CF_SIM_IP=104.16.250.10

cleanup() { bash "$NS" down >/dev/null 2>&1 || true; rm -rf "$work"; }
trap cleanup EXIT

bash "$NS" up || { echo "netsim could not start" >&2; exit 1; }
rex() { ip netns exec msim-r "$@"; }
cex() { ip netns exec msim-c "$@"; }

# --- Local servers on the internet side ---
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=Maximus netsim CA" \
  -keyout "$work/ca.key" -out "$work/ca.pem" >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes -subj "/CN=cdn.maximus.test" -keyout "$work/srv.key" -out "$work/srv.csr" >/dev/null 2>&1
printf 'subjectAltName=DNS:cdn.maximus.test,DNS:sni-blocked.maximus.test,DNS:dns-blocked.maximus.test\n' > "$work/san.ext"
openssl x509 -req -in "$work/srv.csr" -CA "$work/ca.pem" -CAkey "$work/ca.key" -CAcreateserial -days 2 \
  -extfile "$work/san.ext" -out "$work/srv.pem" >/dev/null 2>&1
keys="$("$SB" generate reality-keypair)"
priv="$(printf '%s\n' "$keys" | awk '/PrivateKey/ {print $2}')"
pub="$(printf '%s\n' "$keys" | awk '/PublicKey/ {print $2}')"
uuid="$("$SB" generate uuid)"
sid="$("$SB" generate rand --hex 8)"
pw="$("$SB" generate rand --hex 16)"
tls_srv="{\"enabled\":true,\"certificate_path\":\"$work/srv.pem\",\"key_path\":\"$work/srv.key\"}"
cat > "$work/server.json" <<JSON
{"log":{"level":"warn"},
 "inbounds":[
  {"type":"vless","tag":"reality","listen":"0.0.0.0","listen_port":24443,"users":[{"uuid":"$uuid","flow":"xtls-rprx-vision"}],
   "tls":{"enabled":true,"server_name":"cdn.maximus.test",
    "reality":{"enabled":true,"handshake":{"server":"127.0.0.1","server_port":24444},"private_key":"$priv","short_id":["$sid"]}}},
  {"type":"vless","tag":"ws","listen":"0.0.0.0","listen_port":24444,"users":[{"uuid":"$uuid"}],"tls":$tls_srv,
   "transport":{"type":"ws","path":"/ws"}},
  {"type":"trojan","tag":"grpc","listen":"0.0.0.0","listen_port":24445,"users":[{"password":"$pw"}],"tls":$tls_srv,
   "transport":{"type":"grpc","service_name":"netsim"}},
  {"type":"hysteria2","tag":"hy2","listen":"0.0.0.0","listen_port":24446,"users":[{"password":"$pw"}],"tls":$tls_srv}
 ],
 "outbounds":[{"type":"direct","tag":"direct"}]}
JSON
"$SB" check -c "$work/server.json" || { echo "server config rejected" >&2; exit 1; }
rex "$SB" run -c "$work/server.json" -D "$work" --disable-color > "$OUT/server.log" 2>&1 &
# The target every tunnel fetches: only reachable from the internet side's own loopback, so a pass means the
# request really went through the tunnel.
mkdir -p "$work/www"; echo maximus-netsim-ok > "$work/www/index.html"
rex python3 -m http.server 18080 --bind 127.0.0.1 --directory "$work/www" > /dev/null 2>&1 &
sleep 2

# --- Client outbounds (sing-box), one per personal-server case ---
tls_cli() { echo "{\"enabled\":true,\"server_name\":\"$1\",\"certificate_path\":\"$work/ca.pem\"}"; }
outbound() {
  case "$1" in
    personal-vless-reality-tcp) echo "{\"type\":\"vless\",\"server\":\"$R_IP\",\"server_port\":24443,\"uuid\":\"$uuid\",\"flow\":\"xtls-rprx-vision\",
      \"tls\":{\"enabled\":true,\"server_name\":\"cdn.maximus.test\",\"utls\":{\"enabled\":true,\"fingerprint\":\"chrome\"},
      \"reality\":{\"enabled\":true,\"public_key\":\"$pub\",\"short_id\":\"$sid\"}}}" ;;
    personal-vless-ws-tls) echo "{\"type\":\"vless\",\"server\":\"cdn.maximus.test\",\"server_port\":24444,\"uuid\":\"$uuid\",
      \"tls\":$(tls_cli cdn.maximus.test),\"transport\":{\"type\":\"ws\",\"path\":\"/ws\",\"headers\":{\"Host\":\"cdn.maximus.test\"}}}" ;;
    personal-trojan-grpc-tls) echo "{\"type\":\"trojan\",\"server\":\"$R_IP\",\"server_port\":24445,\"password\":\"$pw\",
      \"tls\":$(tls_cli cdn.maximus.test),\"transport\":{\"type\":\"grpc\",\"service_name\":\"netsim\"}}" ;;
    personal-vless-ws-on-cloudflare-ip) echo "{\"type\":\"vless\",\"server\":\"$CF_SIM_IP\",\"server_port\":24444,\"uuid\":\"$uuid\",
      \"tls\":$(tls_cli cdn.maximus.test),\"transport\":{\"type\":\"ws\",\"path\":\"/ws\"}}" ;;
    personal-vless-ws-listed-sni) echo "{\"type\":\"vless\",\"server\":\"$R_IP\",\"server_port\":24444,\"uuid\":\"$uuid\",
      \"tls\":$(tls_cli sni-blocked.maximus.test),\"transport\":{\"type\":\"ws\",\"path\":\"/ws\"}}" ;;
    personal-vless-ws-poisoned-name) echo "{\"type\":\"vless\",\"server\":\"dns-blocked.maximus.test\",\"server_port\":24444,\"uuid\":\"$uuid\",
      \"tls\":$(tls_cli cdn.maximus.test),\"transport\":{\"type\":\"ws\",\"path\":\"/ws\"}}" ;;
    ref-hysteria2) echo "{\"type\":\"hysteria2\",\"server\":\"$R_IP\",\"server_port\":24446,\"password\":\"$pw\",\"tls\":$(tls_cli cdn.maximus.test)}" ;;
  esac
}
CASES=(personal-vless-reality-tcp personal-vless-ws-tls personal-trojan-grpc-tls personal-vless-ws-on-cloudflare-ip
  personal-vless-ws-listed-sni personal-vless-ws-poisoned-name ref-hysteria2)

# Which (engine, profile) cells are expected to fail; everything else is expected to pass. "?" = informational.
expect() {
  local e="$1" p="$2"
  case "$e:$p" in
    personal-vless-ws-on-cloudflare-ip:cf-block|personal-vless-ws-on-cloudflare-ip:combined) echo fail ;;
    personal-vless-ws-listed-sni:sni-reset|personal-vless-ws-listed-sni:combined) echo fail ;;
    personal-vless-ws-poisoned-name:dns-poison|personal-vless-ws-poisoned-name:combined) echo fail ;;
    ref-hysteria2:udp-block|ref-hysteria2:combined) echo fail ;;
    tor-snowflake:udp-block|tor-snowflake:combined) echo fail ;;
    tor-*:*|hook*:*) echo "?" ;;
    *) echo pass ;;
  esac
}

record() { # engine profile ok seconds detail
  python3 - "$@" "$(expect "$1" "$2")" >> "$OUT/results.jsonl" <<'PY'
import json, sys
e, p, ok, s, d, x = sys.argv[1:7]
print(json.dumps({"engine": e, "profile": p, "ok": ok == "1", "seconds": float(s) if s else None, "detail": d[:200], "expected": x}))
PY
}

now() { date +%s.%N; }
elapsed() { python3 -c "import sys; print(round(float(sys.argv[2]) - float(sys.argv[1]), 1))" "$1" "$2"; }

run_case() { # case profile
  local c="$1" p="$2" port=$((30000 + RANDOM % 20000)) cfg="$work/client-$1.json"
  local budget="$BUDGET"; [ "$p" = lossy ] || [ "$p" = combined ] && budget=$((BUDGET + 15))
  printf '{"log":{"level":"warn"},"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":%s}],"outbounds":[%s]}\n' "$port" "$(outbound "$c")" > "$cfg"
  if ! "$SB" check -c "$cfg" >/dev/null 2>"$work/check.err"; then record "$c" "$p" 0 "" "client config rejected: $(head -c 150 "$work/check.err")"; return; fi
  local t0; t0=$(now)
  cex "$SB" run -c "$cfg" -D "$work" --disable-color > "$work/client-$c-$p.log" 2>&1 &
  local pid=$! ok=0 detail="no answer in ${budget}s"
  local deadline=$(( $(date +%s) + budget ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if body="$(cex curl -s -m 5 --socks5-hostname "127.0.0.1:$port" http://127.0.0.1:18080/ 2>/dev/null)" && [ "$body" = maximus-netsim-ok ]; then ok=1; break; fi
    sleep 0.5
  done
  local t; t=$(elapsed "$t0" "$(now)")
  [ "$ok" = 1 ] && detail="fetched through the tunnel" || detail="$detail; $(grep -v '^$' "$work/client-$c-$p.log" | tail -n1 | tr -d '"' | head -c 140)"
  kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
  record "$c" "$p" "$ok" "$t" "$detail"
}

# --- Tor (official Tor Expert Bundle: tor + lyrebird), over the real internet ---
tor_case() { # snowflake|webtunnel profile
  local kind="$1" p="$2" port=$((30000 + RANDOM % 20000)) d="$work/tor-$1-$2"
  mkdir -p "$d"; chmod 700 "$d"
  {
    echo "SocksPort 127.0.0.1:$port"; echo "DataDirectory $d"; echo "ClientOnly 1"; echo "UseBridges 1"; echo "Log notice stdout"
    echo "GeoIPFile $TOR_DIR/data/geoip"; echo "GeoIPv6File $TOR_DIR/data/geoip6"
    echo "ClientTransportPlugin snowflake,webtunnel exec $TOR_DIR/tor/pluggable_transports/lyrebird"
    if [ "$kind" = snowflake ]; then
      python3 -c 'import json,sys; [print("Bridge "+b) for b in json.load(open(sys.argv[1]))["bridges"]["snowflake"]]' \
        "$TOR_DIR/tor/pluggable_transports/pt_config.json"
    else
      grep '^webtunnel ' "$root/app/src/main/assets/tor/webtunnel-seeds.txt" | head -n 8 | sed 's/^/Bridge /'
    fi
  } > "$d/torrc"
  local t0; t0=$(now)
  cex env LD_LIBRARY_PATH="$TOR_DIR/tor" "$TOR_DIR/tor/tor" -f "$d/torrc" > "$d/tor.log" 2>&1 &
  local pid=$! ok=0
  local deadline=$(( $(date +%s) + TOR_BUDGET ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if grep -q 'Bootstrapped 100%' "$d/tor.log" 2>/dev/null && \
       cex curl -s -o /dev/null -w '%{http_code}' -m 15 --socks5-hostname "127.0.0.1:$port" https://www.gstatic.com/generate_204 2>/dev/null | grep -q 204; then ok=1; break; fi
    kill -0 "$pid" 2>/dev/null || break
    sleep 2
  done
  local t; t=$(elapsed "$t0" "$(now)")
  local last; last="$(grep -o 'Bootstrapped [0-9]*%[^"]*' "$d/tor.log" | tail -n1 | head -c 120)"
  kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null
  record "tor-$kind" "$p" "$ok" "$t" "${last:-no bootstrap line}"
}

hooks() { # profile
  local p="$1" h
  for h in "$here"/hooks/*.sh; do
    [ -x "$h" ] || continue
    local t0; t0=$(now)
    if cex env NETSIM_PROFILE="$p" timeout 240 "$h" > "$work/hook.log" 2>&1; then ok=1; else ok=0; fi
    record "hook:$(basename "$h" .sh)" "$p" "$ok" "$(elapsed "$t0" "$(now)")" "$(tail -n1 "$work/hook.log" | head -c 150)"
  done
  if [ -n "${NETSIM_SELFTEST_CMD:-}" ]; then
    local t0; t0=$(now)
    if cex env NETSIM_PROFILE="$p" timeout 240 bash -c "$NETSIM_SELFTEST_CMD" > "$work/hook.log" 2>&1; then ok=1; else ok=0; fi
    record "hook:selftest" "$p" "$ok" "$(elapsed "$t0" "$(now)")" "$(tail -n1 "$work/hook.log" | head -c 150)"
  fi
}

# The SNI probe's target: the local TLS server on the internet side (it completes a handshake for any name), so the
# listed and the control name differ only in the SNI the filter matches.
truth="$R_IP"

for p in $PROFILES_RUN; do
  echo "== profile $p"
  if ! bash "$NS" apply "$p" > "$work/apply.log" 2>&1; then
    # A filter this kernel lacks (xt_string, sch_netem): the profile is reported as not applied, never as a pass.
    python3 -c 'import json,sys; print(json.dumps({"profile": sys.argv[1], "error": "profile not applied: " + sys.argv[2][:160]}))' \
      "$p" "$(grep -v '^$' "$work/apply.log" | tail -n1)" >> "$OUT/classifier.jsonl"
    continue
  fi
  sleep 1
  cls="$(cex timeout 60 python3 "$here/classifier.py" "$truth" 24444 2>/dev/null || echo '{}')"
  python3 -c 'import json,sys; d=json.loads(sys.argv[2] or "{}"); d["profile"]=sys.argv[1]; print(json.dumps(d))' "$p" "$cls" >> "$OUT/classifier.jsonl"
  for c in "${CASES[@]}"; do run_case "$c" "$p"; done
  if [ "${NETSIM_INTERNET:-0}" = 1 ] && [ -n "${TOR_DIR:-}" ] && [[ " $TOR_PROFILES " == *" $p "* ]]; then
    tor_case webtunnel "$p"
    tor_case snowflake "$p"
  fi
  hooks "$p"
done

python3 "$here/report.py" "$OUT" > "$OUT/netsim-matrix.md"
cat "$OUT/netsim-matrix.md"
exit 0
