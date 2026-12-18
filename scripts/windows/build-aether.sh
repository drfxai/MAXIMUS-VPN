#!/usr/bin/env bash
# Aether 2.5.2 for Windows x64 (the downloadable engine "aether"), on a windows-latest runner (Git Bash, MSVC):
#
#   OUT=build/aether-windows bash scripts/windows/build-aether.sh
#
# The same pinned upstream revision and the same MAXIMUS hardening as the Android engine (scripts/engines/aether.sh:
# REV, scripts/connections/harden-aether.py and scripts/connections/aether/*.rs), so Windows runs exactly the Aether
# whose source the release offers as Aether-source.tar.gz: authenticated WARP registration, mandatory gateway pins,
# per-session SOCKS credentials, the MAXIMUS_AETHER_SOCKS_READY line and the negotiated-group line the post-quantum
# badge reads. Upstream's own aether-windows-x86_64.zip (v2.5.2) is not used: it has none of these.
#
# Toolchain as upstream's release workflow builds Windows (MSVC + CMake + NASM for BoringSSL), with Android's pinned Rust.
# The C runtime is linked statically (+crt-static), so aether.exe needs no Visual C++ redistributable on the PC.
# Output: $OUT/aether.exe, LICENSE.txt (AGPL-3.0), TRADEMARK.md, SOURCE.txt and the MAXIMUS patch (MAXIMUS_PATCH.py,
# MAXIMUS_PATCH_FILES/aether/*.rs), which go into the engine ZIP as they are.
set -euo pipefail
: "${OUT:?}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
REV=$(sed -n 's/^REV=\([0-9a-f]\{40\}\)$/\1/p' "$root/scripts/engines/aether.sh")
test -n "$REV"
VERSION=2.5.2
TARGET=x86_64-pc-windows-msvc
PY=$(command -v python3 || command -v python)

src="$root/build/aether-windows-source"
rm -rf "$src"; mkdir -p "$src"
git -C "$src" init -q
git -C "$src" fetch -q --depth=1 https://github.com/patterniha/Aether.git "$REV"
git -C "$src" checkout -q --detach FETCH_HEAD
test "$(git -C "$src" rev-parse HEAD)" = "$REV"
"$PY" "$root/scripts/connections/harden-aether.py" "$src"

export RUSTUP_TOOLCHAIN=1.99.0
rustup toolchain install "$RUSTUP_TOOLCHAIN" --profile minimal
rustup target add "$TARGET" --toolchain "$RUSTUP_TOOLCHAIN"
rustup component add rustfmt --toolchain "$RUSTUP_TOOLCHAIN"
export RUSTFLAGS="${RUSTFLAGS:-} -C target-feature=+crt-static"
(cd "$src/aether" && cargo build --locked --release --target "$TARGET" --bin aether)

mkdir -p "$OUT/MAXIMUS_PATCH_FILES/aether"
OUT="$(cd "$OUT" && pwd)"
cp "$src/aether/target/$TARGET/release/aether.exe" "$OUT/aether.exe"
cp "$src/LICENSE" "$OUT/LICENSE.txt"
cp "$src/TRADEMARK.md" "$OUT/TRADEMARK.md"
cp "$root/scripts/connections/harden-aether.py" "$OUT/MAXIMUS_PATCH.py"
cp "$root"/scripts/connections/aether/*.rs "$OUT/MAXIMUS_PATCH_FILES/aether/"
cat > "$OUT/SOURCE.txt" <<TXT
Aether $VERSION for Windows x64 in MAXIMUS VPN (AGPL-3.0-only, see LICENSE.txt and TRADEMARK.md).
Upstream: https://github.com/patterniha/Aether at $REV (tag v$VERSION), modified by MAXIMUS_PATCH.py with the
files in MAXIMUS_PATCH_FILES/ (authenticated WARP registration, mandatory gateway pins, per-session SOCKS credentials,
status lines). Built with Rust $RUSTUP_TOOLCHAIN for $TARGET: cargo build --locked --release --bin aether.
The complete corresponding source (with vendored crates) is Aether-source.tar.gz on the same companion release
(engines-<tag>) as this engine, and https://github.com/drfxai/MAXIMUS-VPN (scripts/engines/aether.sh).
TXT
ls -l "$OUT"
