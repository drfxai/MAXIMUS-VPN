#!/usr/bin/env bash
# Build Radiance (Lantern) for the Windows desktop app as $OUT/radiance.exe, from the same pinned commit and with the
# same source patches as build-android.sh (authenticated loopback mixed listener; novpn mode, so Radiance never
# creates a TUN of its own; the desktop app's sing-box owns the wintun adapter).
#   OUT=desktop/resources/windows bash scripts/radiance/build-windows.sh
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export GOTOOLCHAIN=go1.26.10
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

# Corresponding source for the Windows build (GPL-3.0), next to the binary.
if [[ -n "${RADIANCE_SOURCE_OFFER:-}" ]]; then
    mkdir -p "$RADIANCE_SOURCE_OFFER"
    source_offer="$(cd "$RADIANCE_SOURCE_OFFER" && pwd)"
    (cd "$source_dir" && go mod vendor)
    mkdir -p "$source_dir/maximus-build/scripts/engines" "$source_dir/maximus-build/scripts/radiance"
    cp "$root/scripts/engines/common.sh" "$source_dir/maximus-build/scripts/engines/"
    cp "$root/scripts/radiance/"{build-windows.sh,main.go} "$source_dir/maximus-build/scripts/radiance/"
    printf '%s\n' "$rev" > "$source_dir/MAXIMUS_UPSTREAM_REVISION"
    tar --exclude=.git -czf "$source_offer/Radiance-windows-source.tar.gz" -C "$source_dir" .
fi
