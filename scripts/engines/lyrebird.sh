#!/usr/bin/env bash
# Builds lyrebird, Tor's pluggable transports (obfs4, Snowflake, WebTunnel, meek), for Android as
# $OUT/liblyrebird.so. Tor itself comes from the tor-android library (BSD-3-Clause).
#
#   ABI=arm64-v8a OUT=build/engines/arm64-v8a scripts/engines/lyrebird.sh
#
# License: BSD-3-Clause, with GPL-3.0 parts (see THIRD_PARTY_NOTICES.md). It runs as its own process,
# started by Tor. Source: https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird
set -euo pipefail
# lyrebird 0.10.2 needs go >= 1.26.10 (its go.mod); common.sh's default (go1.26.11) is newer.
export GOTOOLCHAIN=go1.26.10
. "$(dirname "$0")/common.sh"

MODULE=gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird
VERSION=v0.0.0-20261217175654-0b5d00a0abb2   # tag 0.10.2, commit 0b5d00a0abb2 (2026-12-17)
SUM="h1:LQ0pTVc/fiew9r4Q4QQ/VJFp3ltScfU9Nw30ZijAluE="

SRC="$(fetch_module "$MODULE" "$VERSION" "$SUM")"
trap 'rm -rf "$SRC"' EXIT
# The WebRTC code (Snowflake) pulls in github.com/wlynxg/anet for Android, which reaches into
# net.zoneCache with //go:linkname; Go 1.23+ needs -checklinkname=0 for it (as for Psiphon).
build_main "$SRC" ./cmd/lyrebird lyrebird "-checklinkname=0"
