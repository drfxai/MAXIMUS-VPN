#!/usr/bin/env bash
# The official Tor Expert Bundle (tor + lyrebird with Snowflake, WebTunnel, obfs4 and meek), pinned to its SHA-256.
# Published by the Tor Project with Tor Browser: https://dist.torproject.org/torbrowser/<version>/
# Unpacked as released (tor/, tor/pluggable_transports/, data/geoip*, docs/ licences); nothing is rebuilt.
#   bash scripts/engines/tor-expert-bundle.sh windows-x86_64|linux-x86_64|linux-aarch64 <out dir>
# tor: BSD-3-Clause; lyrebird: BSD-3-Clause with GPL-3.0 parts; OpenSSL, libevent, zlib: see docs/ in the bundle.
set -euo pipefail
platform="${1:?platform}"; out="${2:?out dir}"
version="${TOR_BUNDLE_VERSION:-16.0.4}"
case "$version:$platform" in
  # SHA-256 of the release files, checked against the Tor Project's sha256sums-signed-build.txt on 2026-12-08.
  16.0.4:windows-x86_64) sha=a604c095282582fb7a466a47c945715f0ea148cbe8bbfe71a070970c702dbbd9 ;;
  16.0.4:linux-x86_64)   sha=a5ac5838df392c793e98170ff86b4de01d85e9ac11a6471e5c8b6b60c83fc6c7 ;;
  # Older pins stay valid: dist.torproject.org drops old releases, archive.torproject.org keeps them.
  16.0.3:windows-x86_64) sha=b70cabe2b93b5b1fd144466e42afaabe7a1a470228912657b3b5776e9cb7a9f1 ;;
  16.0.3:linux-x86_64)   sha=a3fae0d3c263b81ba09e3446bd2af92bc9f8f6edf5bd8f16ab666c6140dc29f7 ;;
  *) echo "No pinned Tor Expert Bundle $version for $platform" >&2; exit 2 ;;
esac
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
file="tor-expert-bundle-$platform-$version.tar.gz"
fetch() { curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 --connect-timeout 20 --max-time 300 -o "$work/teb.tgz" "$1"; }
fetch "https://dist.torproject.org/torbrowser/$version/$file" \
  || fetch "https://archive.torproject.org/tor-package-archive/torbrowser/$version/$file"
printf '%s  %s\n' "$sha" "$work/teb.tgz" | sha256sum --check --status
mkdir -p "$out"
tar xzf "$work/teb.tgz" -C "$out" tor data docs
echo "Tor Expert Bundle $version ($platform) in $out"
