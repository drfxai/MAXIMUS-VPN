#!/usr/bin/env bash
# Live check (CI, Linux): a local VLESS REALITY + xtls-rprx-vision server (sing-box), and core's generated client for
# a share link to it, then the real-path preflight through it (RealityPreflightLiveTest).
# Usage: reality-preflight-live.sh <path to sing-box>
set -euo pipefail
SB="$1"
work="$(mktemp -d)"
trap 'kill "${srv:-0}" 2>/dev/null || true; rm -rf "$work"' EXIT
keys="$("$SB" generate reality-keypair)"
priv="$(printf '%s\n' "$keys" | awk '/PrivateKey/ {print $2}')"
pub="$(printf '%s\n' "$keys" | awk '/PublicKey/ {print $2}')"
uuid="$("$SB" generate uuid)"
sid="$("$SB" generate rand --hex 8)"
port=24443
cat > "$work/server.json" <<JSON
{"log":{"level":"warn"},
 "inbounds":[{"type":"vless","tag":"in","listen":"127.0.0.1","listen_port":$port,
  "users":[{"uuid":"$uuid","flow":"xtls-rprx-vision"}],
  "tls":{"enabled":true,"server_name":"www.microsoft.com",
   "reality":{"enabled":true,"handshake":{"server":"www.microsoft.com","server_port":443},"private_key":"$priv","short_id":["$sid"]}}}],
 "outbounds":[{"type":"direct","tag":"direct"}]}
JSON
"$SB" check -c "$work/server.json"
"$SB" run -c "$work/server.json" -D "$work" --disable-color > "$work/server.log" 2>&1 &
srv=$!
sleep 2
kill -0 "$srv"
export MAXIMUS_SINGBOX="$SB"
export MAXIMUS_LIVE_REALITY_LINK="vless://$uuid@127.0.0.1:$port?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com&fp=chrome&pbk=$pub&sid=$sid&type=tcp#live"
bash gradlew --no-daemon -p core test --tests '*RealityPreflightLiveTest*'
grep -q 'tests="1" skipped="0" failures="0" errors="0"' core/build/test-results/test/TEST-com.drfxai.maximus.core.RealityPreflightLiveTest.xml
echo "REALITY preflight live check passed"
