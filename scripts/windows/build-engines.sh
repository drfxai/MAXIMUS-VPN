#!/usr/bin/env bash
# Everything the Windows desktop app bundles, into desktop/resources/windows (or $OUT):
# Lantern/Radiance and Psiphon cross-built for windows/amd64 from their pinned sources, sing-box and wintun from
# pinned upstream releases, and the public Psiphon network settings. Runs on Linux (CI: ubuntu-latest) with Go.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${OUT:-$root/desktop/resources/windows}"
export OUT
mkdir -p "$OUT/psiphon"
# Every Go engine of the Windows build uses Go 1.26.12 (GO-2026-6607 crypto/tls fix; Radiance 7c7c116d requires >= 1.26.12), also when built outside CI.
export GOTOOLCHAIN=go1.26.12
ENGINE_TARGET=windows-amd64 bash "$root/scripts/engines/psiphon.sh"
bash "$root/scripts/radiance/build-windows.sh"
# Shir o Khorshid (community Psiphon fork, GPL-3.0) as shirokhorshid.exe, with the fork's go1.26 line raised to
# go1.26.9+ for GO-2026-6607 (the fork pins go1.26.8; same line, so its psiphon-tls start-up check still holds).
ENGINE_TARGET=windows-amd64 SOK_GO_TOOLCHAIN="${SOK_GO_TOOLCHAIN:-go1.26.12}" SOK_SOURCE_OFFER="${RADIANCE_SOURCE_OFFER:-$root/build/windows-source}" \
  bash "$root/scripts/engines/shirokhorshid.sh"
bash "$root/scripts/windows/fetch-singbox.sh"
bash "$root/scripts/windows/fetch-wintun.sh"
bash "$root/scripts/windows/fetch-rulesets.sh"
install -m 0644 "$root/app/src/main/assets/psiphon/public-config.json" "$OUT/psiphon/public-config.json"
python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$OUT/psiphon/public-config.json"
ls -l "$OUT"
