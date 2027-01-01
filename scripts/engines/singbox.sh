#!/usr/bin/env bash
# Official Android executables, pinned to each upstream release-asset SHA-256.
# Separate GPL-3.0-or-later program; source and license: THIRD_PARTY_NOTICES.md.
#
# Pinned releases: 1.14.13 (current), 1.14.7 (previous). Every ABI must be pinned for every
# listed release; add the version to docs/PINS.md in the same change. A rollback builds the
# previous pin without editing this file:
#   SINGBOX_VERSION=1.14.7 bash scripts/build-engines.sh
set -euo pipefail
: "${ABI:?set Android ABI}"
: "${OUT:?set output directory}"
version="${SINGBOX_VERSION:-1.14.13}"
case "$ABI" in
  arm64-v8a) arch=arm64 ;;
  armeabi-v7a) arch=arm ;;
  x86_64) arch=amd64 ;;
  *) echo "Unsupported Android ABI: $ABI (engine ABIs: arm64-v8a, armeabi-v7a, x86_64; see scripts/engine-abis.txt)" >&2; exit 2 ;;
esac
case "$version:$ABI" in
  # 1.14.13 (current) - https://github.com/SagerNet/sing-box/releases/tag/v1.14.13
  1.14.13:arm64-v8a) sha=32852688bbb4ca8cd093b3c3137591e9f9266f112de5eeb6c9c4386846a25e19 ;;
  1.14.13:armeabi-v7a) sha=f2c21ae020a70f1dbbff107c103e1df62980dea3cc244121b8555fd3c2a36a7d ;;
  1.14.13:x86_64) sha=45d1ecf8d74f17496012ff43c796474e0b4c78701cd202d8dcf8a533d6c61b97 ;;
  # 1.14.7 (previous) - rollback target, https://github.com/SagerNet/sing-box/releases/tag/v1.14.7
  1.14.7:arm64-v8a) sha=e0d981727db9714441caab2e4d08e70a00a98184bd7b75701270a0b85b34b2e3 ;;
  1.14.7:armeabi-v7a) sha=fd0e7cbdd4a03f0be3719cdb2894506c6a86a34ee4065aed9d24f97e1c5fd925 ;;
  1.14.7:x86_64) sha=5a52cc25b0968699f4af73a0f9cd0f3a3f75de3c158df3ecda33bfdf9a44b990 ;;
  *) echo "No pinned sing-box $version for ABI $ABI. Pinned versions: 1.14.13 (current), 1.14.7 (previous); see docs/PINS.md." >&2; exit 2 ;;
esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
archive="sing-box-$version-android-$arch"
curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 --connect-timeout 20 --max-time 300 \
  "https://github.com/SagerNet/sing-box/releases/download/v$version/$archive.tar.gz" -o "$work/engine.tar.gz"
printf '%s  %s\n' "$sha" "$work/engine.tar.gz" | sha256sum --check --status
tar -xOzf "$work/engine.tar.gz" "$archive/sing-box" > "$work/libsingbox.so"
test -s "$work/libsingbox.so"
mkdir -p "$OUT"
install -m 0755 "$work/libsingbox.so" "$OUT/libsingbox.so"
