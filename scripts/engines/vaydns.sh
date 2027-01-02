#!/usr/bin/env bash
# Builds vaydns-client (net2share/vaydns, CC0-1.0) for Android as $OUT/libvaydns.so.
#
#   ABI=arm64-v8a OUT=build/engines/arm64-v8a scripts/engines/vaydns.sh
#
# VayDNS started as a fork of dnstt and has its own wire format since v0.3 (this app runs it without -dnstt-compat).
# Unlike the MAXIMUS-patched dnstt client it spreads queries over many resolvers at once (UDP, TCP/53, DoH, DoT mixed),
# rests a silent resolver by itself and has no query cap unless -rps asks for one (VaydnsSidecar). Unpatched.
set -euo pipefail
. "$(dirname "$0")/common.sh"
# vaydns v0.4.1's go.mod says go 1.27.0; the same pinned 1.27 patch release as the server-tools Xray build.
export GOTOOLCHAIN=go1.27.5

MODULE=github.com/net2share/vaydns
VERSION=v0.4.1   # 2027-01-01
SUM="h1:nGvlL8hH20nRYI2gUXCAoQnzmxB9msip1sR+70C7GI4="

SRC="$(fetch_module "$MODULE" "$VERSION" "$SUM")"
trap 'rm -rf "$SRC"' EXIT
build_main "$SRC" ./vaydns-client vaydns
