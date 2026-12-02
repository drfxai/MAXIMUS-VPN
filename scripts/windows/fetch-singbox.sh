#!/usr/bin/env bash
# The official sing-box Windows x64 release, pinned to its release-asset SHA-256 (same version as the Android pin in
# scripts/engines/singbox.sh). Separate GPL-3.0-or-later program; see THIRD_PARTY_NOTICES.md.
#   OUT=desktop/resources/windows bash scripts/windows/fetch-singbox.sh
set -euo pipefail
: "${OUT:?set output directory}"
version="${SINGBOX_VERSION:-1.14.7}"
case "$version" in
  # https://github.com/SagerNet/sing-box/releases/tag/v1.14.7 (asset digest published by GitHub, verified locally)
  1.14.7) sha=61b1041bf371c8c275fca15987419110a1a4f4fae3221d89b40c6b4b84cb9924 ;;
  # https://github.com/SagerNet/sing-box/releases/tag/v1.14.5 (previous, rollback target)
  1.14.5) sha=b935f7b38bffcc1f600165e79e5d0c2d58b547942ac1b6cf61a27b5447c089e7 ;;
  *) echo "No pinned sing-box $version for windows-amd64 (pinned: 1.14.7, 1.14.5)" >&2; exit 2 ;;
esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
archive="sing-box-$version-windows-amd64"
curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 --connect-timeout 20 --max-time 300 \
  "https://github.com/SagerNet/sing-box/releases/download/v$version/$archive.zip" -o "$work/engine.zip"
printf '%s  %s\n' "$sha" "$work/engine.zip" | sha256sum --check --status
mkdir -p "$OUT"
unzip -q -o "$work/engine.zip" -d "$work"
install -m 0755 "$work/$archive/sing-box.exe" "$OUT/sing-box.exe"
# Loaded by sing-box for its naive outbound; shipped as released.
install -m 0644 "$work/$archive/libcronet.dll" "$OUT/libcronet.dll"
install -m 0644 "$work/$archive/LICENSE" "$OUT/sing-box-LICENSE.txt"
echo "sing-box $version for windows-amd64 in $OUT"
