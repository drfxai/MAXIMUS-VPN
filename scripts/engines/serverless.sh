#!/usr/bin/env bash
# Patterniha's separate Xray fork: v26.12.20 (ee532fc; Decoy222 rewritten: methods hello|swap|hex|get|post|embed, the drop word is
# optional, Windows support with an embedded WinDivert 2.2.2 driver (windows/amd64 and 386 builds only); hellostart, hostname and
# auto-ipopt are gone. v26.12.14 added Decoy222, v26.12.1 the ttl dialMode; v65 profiles need >= v26.11.23 for TCP fallback semantics).
# Still carries 65e506d (early merge of XTLS/Xray-core#7510, the VLESS Encryption handshake deadline for #7508).
# Since v26.12.1 the fork accepts only the flat outbound form (no settings.vnext / settings.servers): app/.../vpn/sidecar/ForkConfigFormat.kt converts every config the app writes for it.
set -euo pipefail
export GOTOOLCHAIN=go1.27.0
source "$(dirname "$0")/common.sh"
TASK_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
REV=0ede5d30e0907e4c3a922daf79ebcaf1e8118040   # tag v26.12.30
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
