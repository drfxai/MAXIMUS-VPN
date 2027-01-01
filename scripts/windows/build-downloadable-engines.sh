#!/usr/bin/env bash
# The lower-use engines the Windows app downloads on demand (Settings > Engine updates), as one ZIP each, plus the
# pinned manifest the app is built with (windows-engines.json: version, size and SHA-256 of every ZIP and of every
# file inside it). The app accepts a downloaded ZIP only when it matches this manifest exactly; the elevated helper
# unpacks it into an administrators-only folder (%ProgramData%\MAXIMUS VPN\engines). Nothing here is bundled in the MSI.
#
#   OUT=build/windows-downloadable bash scripts/windows/build-downloadable-engines.sh
#
# Engines (every source or upstream release pinned):
#   tor        Tor Expert Bundle (tor + lyrebird: Snowflake, obfs4, WebTunnel, meek), scripts/engines/tor-expert-bundle.sh
#   masque     usque (Cloudflare WARP over MASQUE), scripts/engines/usque.sh cross-built for windows/amd64
#   xray       official Xray-core Windows x64 release (same version as the Android libXray pin)
#   serverless patterniha's Xray fork (Serverless), scripts/engines/serverless.sh cross-built for windows/amd64
#   mihomo     MetaCubeX mihomo, scripts/engines/mihomo.sh cross-built for windows/amd64
#   dnstt      dnstt-client with the Android patches, scripts/engines/dnstt.sh cross-built for windows/amd64
#   aether     Aether 2.5.2 (Rust/BoringSSL, MSVC): built on a Windows runner by scripts/windows/build-aether.sh, whose
#              output folder is passed here as AETHER_WINDOWS_DIR (required)
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${OUT:-$root/build/windows-downloadable}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
export GOTOOLCHAIN="${GOTOOLCHAIN:-go1.26.11}"

# --- Tor Expert Bundle (official, pinned SHA-256) ---
# The manifest label and the bundle that is fetched come from this one value (they had drifted: 16.0.3 vs 16.0.4).
TOR_VERSION=16.0.4
TOR_BUNDLE_VERSION="$TOR_VERSION" bash "$root/scripts/engines/tor-expert-bundle.sh" windows-x86_64 "$stage/tor"
test -s "$stage/tor/tor/tor.exe"
test -s "$stage/tor/tor/pluggable_transports/lyrebird.exe"

# --- usque (MASQUE), built from the pinned tag commit ---
USQUE_VERSION=4.2.1
mkdir -p "$stage/masque"
(ENGINE_TARGET=windows-amd64 OUT="$stage/masque-build" bash "$root/scripts/engines/usque.sh")
mv "$stage/masque-build/libusque.so" "$stage/masque/usque.exe"

# --- Xray-core (official release, pinned SHA-256; the GitHub asset digest, checked locally) ---
XRAY_VERSION=26.12.31
XRAY_SHA=541f954e95784443e84a0fe5fd09d636d139e155273b095cd810adc008bcd4b3
curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 --connect-timeout 20 --max-time 300 \
  -o "$stage/xray.zip" "https://github.com/XTLS/Xray-core/releases/download/v$XRAY_VERSION/Xray-windows-64.zip"
printf '%s  %s\n' "$XRAY_SHA" "$stage/xray.zip" | sha256sum --check --status
mkdir -p "$stage/xray"
unzip -q -o "$stage/xray.zip" xray.exe geoip.dat geosite.dat LICENSE -d "$stage/xray"

# --- Serverless (patterniha Xray fork), built from the pinned commit ---
SERVERLESS_VERSION=26.12.30
mkdir -p "$stage/serverless"
(ENGINE_TARGET=windows-amd64 OUT="$stage/serverless-build" bash "$root/scripts/engines/serverless.sh")
mv "$stage/serverless-build/libserverless.so" "$stage/serverless/xray-serverless.exe"

# --- Mihomo, built from the pinned module ---
MIHOMO_VERSION=1.19.36
(ENGINE_TARGET=windows-amd64 OUT="$stage/mihomo" bash "$root/scripts/engines/mihomo.sh")

# --- dnstt-client, built from the pinned module with the Android patches ---
DNSTT_VERSION=1.20260501.0
(ENGINE_TARGET=windows-amd64 OUT="$stage/dnstt" bash "$root/scripts/engines/dnstt.sh")

# --- Aether (the pinned, hardened source; built on Windows by scripts/windows/build-aether.sh) ---
AETHER_VERSION=2.5.2
: "${AETHER_WINDOWS_DIR:?AETHER_WINDOWS_DIR must name the folder scripts/windows/build-aether.sh wrote}"
for f in aether.exe LICENSE.txt TRADEMARK.md SOURCE.txt MAXIMUS_PATCH.py; do test -s "$AETHER_WINDOWS_DIR/$f"; done
mkdir -p "$stage/aether"
cp -R "$AETHER_WINDOWS_DIR"/. "$stage/aether/"

# Every program must be a Windows x64 executable.
for f in tor/tor/tor.exe tor/tor/pluggable_transports/lyrebird.exe masque/usque.exe xray/xray.exe \
         serverless/xray-serverless.exe mihomo/mihomo.exe dnstt/dnstt.exe aether/aether.exe; do
  file "$stage/$f" | grep -q 'PE32+ executable.*x86-64' || { echo "$f is not a Windows x64 program" >&2; file "$stage/$f" >&2; exit 1; }
done

# Deterministic ZIPs (sorted names, fixed times) and the pinned manifest.
python3 "$root/scripts/windows/engine_manifest.py" pack "$stage" "$OUT" \
  "tor=$TOR_VERSION" "masque=$USQUE_VERSION" "xray=$XRAY_VERSION" "serverless=$SERVERLESS_VERSION" \
  "mihomo=$MIHOMO_VERSION" "dnstt=$DNSTT_VERSION" "aether=$AETHER_VERSION"
ls -l "$OUT"
