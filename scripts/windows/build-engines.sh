#!/usr/bin/env bash
# Everything the Windows desktop app bundles, into desktop/resources/windows (or $OUT):
# Lantern/Radiance and Psiphon cross-built for windows/amd64 from their pinned sources, sing-box and wintun from
# pinned upstream releases, and the public Psiphon network settings. Runs on Linux (CI: ubuntu-latest) with Go.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${OUT:-$root/desktop/resources/windows}"
export OUT
mkdir -p "$OUT/psiphon"
ENGINE_TARGET=windows-amd64 bash "$root/scripts/engines/psiphon.sh"
bash "$root/scripts/radiance/build-windows.sh"
bash "$root/scripts/windows/fetch-singbox.sh"
bash "$root/scripts/windows/fetch-wintun.sh"
install -m 0644 "$root/app/src/main/assets/psiphon/public-config.json" "$OUT/psiphon/public-config.json"
python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$OUT/psiphon/public-config.json"
ls -l "$OUT"
