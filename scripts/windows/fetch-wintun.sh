#!/usr/bin/env bash
# wintun.dll (amd64) from wintun.net, pinned to the SHA-256 of the 0.14.1 release zip. Redistributed unmodified
# under the Wintun Prebuilt Binaries License, alongside sing-box which uses it only through its API (wintun.h);
# the license text ships next to the DLL. See THIRD_PARTY_NOTICES.md.
#   OUT=desktop/resources/windows bash scripts/windows/fetch-wintun.sh
set -euo pipefail
: "${OUT:?set output directory}"
version=0.14.1
sha=07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 --connect-timeout 20 --max-time 120 \
  "https://www.wintun.net/builds/wintun-$version.zip" -o "$work/wintun.zip"
printf '%s  %s\n' "$sha" "$work/wintun.zip" | sha256sum --check --status
unzip -q -o "$work/wintun.zip" -d "$work"
mkdir -p "$OUT"
install -m 0644 "$work/wintun/bin/amd64/wintun.dll" "$OUT/wintun.dll"
install -m 0644 "$work/wintun/LICENSE.txt" "$OUT/wintun-LICENSE.txt"
echo "wintun $version (amd64) in $OUT"
