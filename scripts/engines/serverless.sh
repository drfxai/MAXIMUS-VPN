#!/usr/bin/env bash
# Patterniha's separate Xray fork: v26.12.1 (15494e0; ttl dialMode, TLS record and race fixes; v65 profiles need >= v26.11.23 for TCP fallback semantics).
# v26.12.1 accepts only the flat outbound form (no settings.vnext / settings.servers): app/.../vpn/sidecar/ForkConfigFormat.kt converts every config the app writes for it.
set -euo pipefail
export GOTOOLCHAIN=go1.27.0
source "$(dirname "$0")/common.sh"
TASK_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
REV=15494e07126ff81ca9fbd898aabfeabb9690aa4e
source_dir="$TASK_ROOT/build/serverless-source-$REV"
if [[ ! -f "$source_dir/UPSTREAM_REVISION" ]]; then
 mkdir -p "$source_dir"
 git -C "$source_dir" init -q
 git -C "$source_dir" fetch --depth=1 https://github.com/patterniha/Xray-core.git "$REV"
 git -C "$source_dir" checkout --detach FETCH_HEAD
 test "$(git -C "$source_dir" rev-parse HEAD)" = "$REV"
 printf '%s\n' "$REV" > "$source_dir/UPSTREAM_REVISION"
fi
mkdir -p "$OUT" "$TASK_ROOT/build/transport-offer"
(cd "$source_dir" && go build -mod=readonly -trimpath -buildmode=pie -ldflags='-s -w -buildid= -checklinkname=0' -o "$OUT/libserverless.so" ./main)
# Include dependency sources for a reproducible corresponding-source offer.
if [[ ! -d "$source_dir/vendor" ]]; then (cd "$source_dir" && go mod vendor); fi
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --exclude=.git -C "$source_dir" \
 -czf "$TASK_ROOT/build/transport-offer/Serverless-source.tar.gz" .
