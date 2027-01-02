#!/usr/bin/env bash
# Builds Shir o Khorshid's tunnel core (the community Psiphon fork for Iran) as $OUT/libshirokhorshid.so.
#
#   ABI=arm64-v8a OUT=build/engines/arm64-v8a scripts/engines/shirokhorshid.sh
#
# Source: https://github.com/shirokhorshid/psiphon-tunnel-core, branch `shirokhorshid`, pinned to $REV below.
# License: GPL-3.0 (THIRD_PARTY_NOTICES.md). The program runs as its own process and the app only talks to it over
# a local SOCKS port. The fork keeps upstream's module path (github.com/Psiphon-Labs/psiphon-tunnel-core), so it
# cannot be fetched through the Go proxy: the exact commit is fetched with git and checked, and it is built from the
# repository's own vendor/ directory (go.sum still checks every vendored module). The corresponding source, with the
# one MAXIMUS patch, is staged as build/transport-offer/Shirokhorshid-source.tar.gz for the release.
set -euo pipefail
. "$(dirname "$0")/common.sh"
TASK_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

REPO=https://github.com/shirokhorshid/psiphon-tunnel-core.git
REV=8d6342ec68dd6d6926939347d3372a28874a15c4   # release 2026.12.28: pinned/avoided servers, protocol compatibility report (on top of "cdn gates relaxed"); merges upstream 4d6eb0e8
PATCH="$TASK_ROOT/scripts/engines/psiphon-link-dns.py"
patch_hash=$(sha256sum "$PATCH" | cut -c1-12)
source_dir="$TASK_ROOT/build/shirokhorshid-source-${REV:0:12}-$patch_hash"
# The Windows desktop build (ENGINE_TARGET=windows-amd64) uses Windows' own resolver, like psiphon.sh: no DNS patch.
WINDOWS=""
if [[ "${ENGINE_TARGET:-}" == windows-amd64 ]]; then
  WINDOWS=1
  source_dir="$TASK_ROOT/build/shirokhorshid-source-${REV:0:12}-windows"
fi

if [[ ! -f "$source_dir/UPSTREAM_REVISION" ]]; then
  rm -rf "$source_dir"
  mkdir -p "$source_dir"
  git -C "$source_dir" init -q
  fetched=""
  for attempt in 1 2 3; do
    if git -C "$source_dir" fetch -q --depth=1 "$REPO" "$REV"; then fetched=1; break; fi
    sleep $((attempt * 5))
  done
  [[ -n "$fetched" ]] || { echo "Could not fetch $REPO at $REV" >&2; exit 1; }
  git -C "$source_dir" checkout -q --detach FETCH_HEAD
  test "$(git -C "$source_dir" rev-parse HEAD)" = "$REV"
  test -f "$source_dir/vendor/modules.txt"
  grep -q '^module github.com/Psiphon-Labs/psiphon-tunnel-core$' "$source_dir/go.mod"
  if [[ -z "$WINDOWS" ]]; then
    python3 "$PATCH" "$source_dir/ConsoleClient/main.go"
    cp "$PATCH" "$source_dir/MAXIMUS_PATCH.py"
  fi
  printf '%s\n%s\n' "$REV" "$REPO" > "$source_dir/UPSTREAM_REVISION"
fi

# V1.0.5 (Build 184 device test): every start exited with code 2 before main, printing
#   panic: tls: ConnectionState is not equal to tls.ConnectionState: struct field count mismatch: 18 vs 17
# The fork's vendored psiphon-tls (4944f00a8304) checks at start-up that its ConnectionState matches the Go standard
# library's crypto/tls field by field, and Go 1.27 added a field. The release runner's setup-go exports
# GOTOOLCHAIN=local, so common.sh's go1.26.8 default never applied and the program was linked with Go 1.27.0 (the host
# check in .github/workflows/shirokhorshid-engine.yml forced go1.26.8, which is why it passed). The fork is built with
# the toolchain its own go.mod pins, whatever Go is installed, and the result is checked.
SOK_TOOLCHAIN="$(sed -n 's/^toolchain \(go1\.[0-9][0-9]*\.[0-9][0-9]*\)[[:space:]]*$/\1/p' "$source_dir/go.mod")"
[[ "$SOK_TOOLCHAIN" =~ ^go1\.[0-9]+\.[0-9]+$ ]] || { echo "The fork's go.mod pins no toolchain (go1.X.Y)" >&2; exit 1; }
# SOK_GO_TOOLCHAIN (Windows build) may raise the PATCH release only, within the fork's own go1.X line, for security
# fixes (e.g. go1.26.9+ for GO-2026-6607): psiphon-tls checks crypto/tls field by field, which is stable within a line.
if [[ -n "${SOK_GO_TOOLCHAIN:-}" ]]; then
  pin_line="${SOK_TOOLCHAIN%.*}"; want_line="${SOK_GO_TOOLCHAIN%.*}"
  pin_patch="${SOK_TOOLCHAIN##*.}"; want_patch="${SOK_GO_TOOLCHAIN##*.}"
  if [[ "$want_line" == "$pin_line" && "$want_patch" -ge "$pin_patch" ]]; then
    SOK_TOOLCHAIN="$SOK_GO_TOOLCHAIN"
  else
    echo "SOK_GO_TOOLCHAIN=$SOK_GO_TOOLCHAIN is not a later patch of the fork's $SOK_TOOLCHAIN; keeping the pin" >&2
  fi
fi
export GOTOOLCHAIN="$SOK_TOOLCHAIN"

# github.com/wlynxg/anet reaches into net.zoneCache with //go:linkname (see scripts/engines/psiphon.sh).
BI=github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon/common/buildinfo
mkdir -p "$OUT"
out="$(cd "$OUT" && pwd)/libshirokhorshid.so"
[[ -n "$WINDOWS" ]] && out="$(cd "$OUT" && pwd)/shirokhorshid.exe"
(cd "$source_dir" && GOFLAGS=-mod=vendor go build -trimpath -buildvcs=false \
  -ldflags "-s -w -buildid= -checklinkname=0 -X $BI.buildRepo=https://github.com/shirokhorshid/psiphon-tunnel-core -X $BI.buildRev=$REV" \
  -o "$out" ./ConsoleClient)
built_with="$(cd / && GOFLAGS= GOOS= GOARCH= GOARM= go version "$out" | awk '{print $NF}')"
if [[ "$built_with" != "$SOK_TOOLCHAIN" ]]; then
  echo "libshirokhorshid.so was linked with $built_with, not the fork's $SOK_TOOLCHAIN" >&2
  exit 1
fi
echo "Built $out ($(wc -c < "$out") bytes) for $ABI with $built_with"

offer_dir="${SOK_SOURCE_OFFER:-$TASK_ROOT/build/transport-offer}"
offer_name=Shirokhorshid-source.tar.gz
[[ -n "$WINDOWS" ]] && offer_name=Shirokhorshid-windows-source.tar.gz
mkdir -p "$offer_dir"
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --exclude=.git -C "$source_dir" \
  -czf "$offer_dir/$offer_name" .
