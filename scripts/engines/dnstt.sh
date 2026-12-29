#!/usr/bin/env bash
# Builds dnstt-client for Android as $OUT/libdnstt.so.
#
#   ABI=arm64-v8a OUT=build/engines/arm64-v8a scripts/engines/dnstt.sh
#
# dnstt is dedicated to the public domain (CC0 1.0, see COPYING in the module).
#
# dnstt-query-rate.patch adds a query rate cap to the client (-qps, default 4 per second, data and
# polls together): some networks block a client that sends more than about 5 DNS queries a second.
#
# dnstt-multipath.patch lets the client use several resolvers (-doh/-dot/-udp repeated; -qps counted over
# all of them, or per resolver with -qps-per-resolver), rests a resolver that stops answering (never over
# NXDOMAIN answers alone), and moves to a backup tunnel domain (-domains) when the current one stops
# answering. The session carries on when the server answers every domain (dnstt-server-domains.patch).
#
# dnstt-alphabet.patch adds -alphabet: query names in a custom 32-character alphabet (a-z, 0-9) behind a marker
# character instead of base32, in random-length labels, because Iran cuts plain-UDP DNS flows whose names look
# like base32 (Xray-core PR #7457). Default stays base32. Servers with dnstt-server-alphabet.patch answer both;
# against an older server the client goes back to base32 after a run of NXDOMAIN answers, for a while (2 min,
# doubling to 32 min), then tries the custom alphabet again; one good custom answer keeps it for good.
#
# dnstt-session-watch.patch (applied last) makes the client exit with a DNSTT_SESSION_DEAD log line when its smux
# session dies or the server never answers the handshake (-handshake-timeout, default 90s), instead of keeping a
# dead local port open; keeps -doh/-dot/-udp in command-line order (first = preferred, takes 3 of 4 queries with a
# shared rate limit); and rests a resolver that failed before after 3 queries/5s instead of 8/10s.
set -euo pipefail
. "$(dirname "$0")/common.sh"

MODULE=www.bamsoftware.com/git/dnstt.git
VERSION=v1.20260501.0   # tag commit 0c5c52a57d899c05428c116898941761a2ed83c2
SUM="h1:8i4tQWwBCrhsn6+c8fpjSIyaa+u0MOvdOa1FIxNOz6M="

SRC="$(fetch_module "$MODULE" "$VERSION" "$SUM")"
trap 'rm -rf "$SRC"' EXIT
patch -d "$SRC" -p1 --forward --batch --silent < "$(dirname "$0")/dnstt-query-rate.patch"
patch -d "$SRC" -p1 --forward --batch --silent < "$(dirname "$0")/dnstt-multipath.patch"

patch -d "$SRC" -p1 --forward --batch --silent < "$(dirname "$0")/dnstt-timing-jitter.patch"
patch -d "$SRC" -p1 --forward --batch --silent < "$(dirname "$0")/dnstt-alphabet.patch"
patch -d "$SRC" -p1 --forward --batch --silent < "$(dirname "$0")/dnstt-session-watch.patch"

build_main "$SRC" ./dnstt-client dnstt
