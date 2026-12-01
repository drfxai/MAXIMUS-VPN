#!/usr/bin/env bash
# Build Radiance (Lantern) for the Windows desktop app as $OUT/radiance.exe, from the same pinned commit and with the
# same source patches as build-android.sh (authenticated loopback mixed listener; novpn mode, so Radiance never
# creates a TUN of its own; the desktop app's sing-box owns the wintun adapter).
#   OUT=desktop/resources/windows bash scripts/radiance/build-windows.sh
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export GOTOOLCHAIN=go1.26.11
export ENGINE_TARGET=windows-amd64
. "$root/scripts/engines/common.sh"

rev=051b4de9077337cd81fea5b6c1ab50e602959387
source_dir="$(mktemp -d)"
trap 'rm -rf "$source_dir"' EXIT
git -C "$source_dir" init -q
git -C "$source_dir" fetch --depth=1 https://github.com/getlantern/radiance.git "$rev"
git -C "$source_dir" checkout --detach FETCH_HEAD
test "$(git -C "$source_dir" rev-parse HEAD)" = "$rev"
mkdir -p "$source_dir/cmd/maximus"
cp "$root/scripts/radiance/main.go" "$source_dir/cmd/maximus/main.go"

# Same patch as build-android.sh: the mixed listener requires the credentials the parent process supplies.
# (The Android-only AutoDetectInterface change is not needed: off Android upstream already detects the interface.)
python3 - "$source_dir/vpn/boxoptions_novpn.go" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
needle = 'Options: &O.HTTPMixedInboundOptions{'
assert source.count(needle) == 1
source = source.replace('import (', 'import (\n\t"os"\n\t"github.com/sagernet/sing/common/auth"', 1)
source = source.replace(needle, needle + '\n\t\t\t\tUsers: []auth.User{{Username: os.Getenv("MAXIMUS_SOCKS_USER"), Password: os.Getenv("MAXIMUS_SOCKS_PASS")}},')
path.write_text(source)
PY

# Windows only: a remote rule-set from Lantern's server config (geoip-ir and others, downloaded "direct") uses the
# app's bundled <tag>.srs from $MAXIMUS_RULESET_DIR instead, so routing does not break on a filtered network where
# that download fails; a rule-set with no bundled file stays remote (scripts/radiance/maximus_rulesets.go).
cp "$root/scripts/radiance/maximus_rulesets.go" "$source_dir/vpn/maximus_rulesets.go"
python3 - "$source_dir/vpn/boxoptions.go" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
needle = '\topts, err := jsonRoundTrip(bOptions.BasePath, opts)\n'
assert source.count(needle) == 1
source = source.replace(needle, '\topts.Route.RuleSet = maximusLocalRuleSets(opts.Route.RuleSet)\n' + needle)
path.write_text(source)
PY
mkdir -p "$OUT"
output="$(cd "$OUT" && pwd)"
(
    cd "$source_dir"
    go build -mod=readonly -trimpath -buildvcs=false \
        -tags novpn,with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme \
        -ldflags '-s -w -buildid= -checklinkname=0' \
        -o "$output/radiance.exe" ./cmd/maximus
)
echo "Built $output/radiance.exe ($(wc -c < "$output/radiance.exe") bytes) for windows/amd64"

# The rule-set swap's own test, on the build host, in a small module with Radiance's pinned dependencies (the vpn
# package itself needs cgo to build for Linux).
rs_test="$(mktemp -d)"
cp "$source_dir/go.mod" "$source_dir/go.sum" "$rs_test/"
sed -i '1s#^module .*#module maximus.local/rulesets#' "$rs_test/go.mod"
mkdir -p "$rs_test/vpn"
cp "$root/scripts/radiance/maximus_rulesets.go" "$root/scripts/radiance/maximus_rulesets_test.go" "$rs_test/vpn/"
(cd "$rs_test" && env -u GOOS -u GOARCH CGO_ENABLED=0 GOFLAGS=-mod=mod go test -count=1 ./vpn/)
rm -rf "$rs_test"

# Corresponding source for the Windows build (GPL-3.0), next to the binary.
if [[ -n "${RADIANCE_SOURCE_OFFER:-}" ]]; then
    mkdir -p "$RADIANCE_SOURCE_OFFER"
    source_offer="$(cd "$RADIANCE_SOURCE_OFFER" && pwd)"
    (cd "$source_dir" && go mod vendor)
    mkdir -p "$source_dir/maximus-build/scripts/engines" "$source_dir/maximus-build/scripts/radiance"
    cp "$root/scripts/engines/common.sh" "$source_dir/maximus-build/scripts/engines/"
    cp "$root/scripts/radiance/"{build-windows.sh,main.go,maximus_rulesets.go,maximus_rulesets_test.go} "$source_dir/maximus-build/scripts/radiance/"
    printf '%s\n' "$rev" > "$source_dir/MAXIMUS_UPSTREAM_REVISION"
    tar --exclude=.git -czf "$source_offer/Radiance-windows-source.tar.gz" -C "$source_dir" .
fi
