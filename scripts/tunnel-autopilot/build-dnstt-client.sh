#!/usr/bin/env bash
# Builds this project's hardened dnstt-client for the Iran relay (linux/amd64 or linux/arm64) into ./bin/dnstt-client,
# for the DNS-tunnel carrier of install-hardening.sh. Same pinned module and the same five patches as the Android engine
# (scripts/engines/dnstt.sh): query-rate cap, several resolvers with rest/backup domains, timing jitter, custom query-name
# alphabet, session watch. The module comes through the Go proxy and is checked against the Go checksum database and the
# hash pinned in scripts/engines/dnstt.sh.
#   GOARCH=amd64 bash scripts/tunnel-autopilot/build-dnstt-client.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
ENG="$ROOT/scripts/engines"
MODULE=$(sed -n 's/^MODULE=//p' "$ENG/dnstt.sh")
VERSION=$(sed -n 's/^VERSION=\([^ ]*\).*/\1/p' "$ENG/dnstt.sh")
SUM=$(sed -n 's/^SUM="\(.*\)"/\1/p' "$ENG/dnstt.sh")
export GOTOOLCHAIN="${GOTOOLCHAIN:-go1.26.12}"
if [ "${GONOSUMDB:-}${GOPRIVATE:-}${GOINSECURE:-}" != "" ] || [ "${GOSUMDB:-}" = "off" ]; then
  echo "Refusing to build with the Go checksum database turned off" >&2; exit 2
fi
json="$(cd / && GOFLAGS= GOOS= GOARCH= go mod download -json "$MODULE@$VERSION")"
dir="$(printf '%s' "$json" | sed -n 's/^[[:space:]]*"Dir": "\(.*\)",$/\1/p')"
sum="$(printf '%s' "$json" | sed -n 's/^[[:space:]]*"Sum": "\(.*\)",$/\1/p')"
[ "$sum" = "$SUM" ] || { echo "Hash mismatch for $MODULE@$VERSION: got $sum, pinned $SUM" >&2; exit 1; }
src="$(mktemp -d)"; trap 'rm -rf "$src"' EXIT
cp -R "$dir/." "$src/"; chmod -R u+w "$src"
for p in dnstt-query-rate dnstt-multipath dnstt-timing-jitter dnstt-alphabet dnstt-session-watch; do
  patch -d "$src" -p1 --forward --batch --silent < "$ENG/$p.patch"
done
mkdir -p "$HERE/bin"
(cd "$src" && CGO_ENABLED=0 GOOS=linux GOARCH="${GOARCH:-amd64}" GOFLAGS=-mod=mod \
  go build -trimpath -buildvcs=false -ldflags "-s -w -buildid=" -o "$HERE/bin/dnstt-client" ./dnstt-client)
sha256sum "$HERE/bin/dnstt-client"
