#!/usr/bin/env bash
# End-to-end DNS tunnel on loopback, with the exact pinned dnstt and every patch the app and the servers ship:
#   curl -> dnstt-client (custom alphabet) -> UDP DNS -> dnstt-server -> maximus-socks (login) -> the internet.
# Also checks that a wrong SOCKS login is refused and that the client exits (DNSTT_SESSION_DEAD) when the server
# never answers, instead of keeping a dead port open.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
work=$(mktemp -d)
pids=()
cleanup() { for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done; rm -rf "$work"; }
trap cleanup EXIT
module=www.bamsoftware.com/git/dnstt.git@v1.20260501.0
go mod download -json "$module" > "$work/module.json"
dir=$(python3 -c 'import json,sys; m=json.load(open(sys.argv[1])); assert m["Sum"]=="h1:8i4tQWwBCrhsn6+c8fpjSIyaa+u0MOvdOa1FIxNOz6M=", "checksum"; print(m["Dir"])' "$work/module.json")
cp -R "$dir" "$work/src"; chmod -R u+w "$work/src"
for p in dnstt-query-rate dnstt-multipath dnstt-timing-jitter dnstt-alphabet dnstt-session-watch; do
  patch -d "$work/src" -p1 --batch --silent < "$root/scripts/engines/$p.patch"
done
for p in dnstt-server-domains dnstt-server-alphabet; do
  patch -d "$work/src" -p1 --batch --silent < "$root/scripts/server-tools/$p.patch"
done
(cd "$work/src" && GOFLAGS=-mod=mod go build -o "$work/client" ./dnstt-client && GOFLAGS=-mod=mod go build -o "$work/server" ./dnstt-server)
(cd "$root/tools/server-tools/socks" && go build -o "$work/socks" .)

"$work/server" -gen-key -privkey-file "$work/key" -pubkey-file "$work/pub" >/dev/null 2>&1
printf 'ue2etest00001:%s\n' "$(od -An -N20 -tx1 /dev/urandom | tr -d ' \n')" > "$work/auth"
user=$(cut -d: -f1 "$work/auth"); pass=$(cut -d: -f2 "$work/auth")

"$work/socks" -listen 127.0.0.1:18080 -auth-file "$work/auth" > "$work/socks.log" 2>&1 & pids+=($!)
"$work/server" -udp 127.0.0.1:15300 -privkey-file "$work/key" t.example.com 127.0.0.1:18080 > "$work/server.log" 2>&1 & pids+=($!)
"$work/client" -udp 127.0.0.1:15300 -pubkey-file "$work/pub" -alphabet default -handshake-timeout 20s \
  t.example.com 127.0.0.1:17000 > "$work/client.log" 2>&1 & client=$!; pids+=($client)

for _ in $(seq 1 60); do grep -q 'session ready' "$work/client.log" && break; sleep 0.5; done
grep -q 'session ready' "$work/client.log" || { cat "$work/client.log" "$work/server.log"; echo "no session" >&2; exit 1; }

code=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 60 --socks5-hostname "$user:$pass@127.0.0.1:17000" http://1.1.1.1/ || true)
case "$code" in 2??|3??) echo "through the tunnel: HTTP $code";; *)
  cat "$work/client.log" "$work/server.log" "$work/socks.log"; echo "tunnel request failed: '$code'" >&2; exit 1;; esac
if curl -sS -o /dev/null --max-time 30 --socks5-hostname "$user:wrong@127.0.0.1:17000" http://1.1.1.1/ 2>/dev/null; then
  echo "a wrong SOCKS login was accepted" >&2; exit 1
fi
if curl -sS -o /dev/null --max-time 30 --socks5-hostname 127.0.0.1:17000 http://1.1.1.1/ 2>/dev/null; then
  echo "a client without a SOCKS login was accepted" >&2; exit 1
fi
echo "SOCKS login enforced"

# A server that never answers: the client must exit on its own.
set +e
timeout 30 "$work/client" -udp 127.0.0.1:15399 -pubkey-file "$work/pub" -handshake-timeout 3s t.example.com 127.0.0.1:17001 > "$work/dead.log" 2>&1
rc=$?
set -e
if [ "$rc" = 0 ] || [ "$rc" = 124 ] || ! grep -q DNSTT_SESSION_DEAD "$work/dead.log"; then
  cat "$work/dead.log"; echo "client did not exit on a silent server (rc=$rc)" >&2; exit 1
fi
echo "client exits on a silent server"
