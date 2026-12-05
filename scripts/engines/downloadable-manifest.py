#!/usr/bin/env python3
"""Hash the downloadable engine programs into the manifest the signed APK carries, and stage them as release assets.

The app trusts only this manifest (bundled in the APK, so covered by its signature): it downloads an engine from
the listed GitHub release URL and refuses it unless its size and SHA-256 match. No remote manifest is read.

Since the release after V1.0.6 the engine assets live on a companion release, tag engines-<tag> (a prerelease that is
never "Latest"), so the app release itself carries only the APKs, the Windows installers and the checksums. The URLs
pinned here point there. APKs of V1.0.6 and earlier pin URLs on the app release itself; those assets stay untouched.

Usage:
  downloadable-manifest.py --tag V1.0.5 --build 123 --repo drfxai/MAXIMUS-VPN \
      [--jnilibs app/src/main/jniLibs] [--manifest app/build/generated/engine-manifest/engines/downloadable.json] \
      [--assets dist/engines]

Each program is published gzip-compressed (about a third of its size). Release asset names carry a hash prefix
(MaximusEngine-<name>-<abi>-<sha12>.so.gz), so a rebuild of the same tag never overwrites a file an earlier APK of
that tag pins. The manifest pins both the compressed download (download_size, download_sha256) and the program it
must unpack to (size, sha256).
"""
import argparse
import gzip
import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ELF = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}
NAME = re.compile(r"^[a-z0-9_]{1,32}$")
TAG = re.compile(r"^V[0-9]+\.[0-9]+\.[0-9]+$|^dry-run[A-Za-z0-9._-]*$")
REPO = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
SCHEMA = 1
ENGINES_PREFIX = "engines-"


def read_list(path: Path) -> list[str]:
    items = []
    for line in path.read_text().splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            items.append(line)
    return items


def downloadable(root: Path = ROOT) -> list[str]:
    names = read_list(root / "scripts/engines/downloadable.txt")
    assert names and all(NAME.match(n) for n in names), names
    assert len(set(names)) == len(names), "duplicate engine in downloadable.txt"
    return names


def engine_abis(root: Path = ROOT) -> list[str]:
    abis = read_list(root / "scripts/engine-abis.txt")
    assert abis and all(a in ELF for a in abis), abis
    return abis


def check_elf(path: Path, abi: str) -> None:
    header = path.read_bytes()[:20]
    assert len(header) == 20 and header[:4] == b"\x7fELF" and header[5] == 1, f"not a little-endian ELF: {path}"
    assert (header[4], int.from_bytes(header[18:20], "little")) == ELF[abi], f"wrong ELF ABI for {abi}: {path}"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def asset_name(name: str, abi: str, digest: str) -> str:
    return f"MaximusEngine-{name}-{abi}-{digest[:12]}.so.gz"


def engines_release(tag: str) -> str:
    """The companion release that carries the engine assets of app release [tag] (engines-V1.0.7 for V1.0.7)."""
    assert TAG.match(tag), f"bad tag {tag}"
    return f"{ENGINES_PREFIX}{tag}"


def compress(path: Path) -> bytes:
    """Deterministic gzip (no name, mtime 0), so the same program always gives the same asset."""
    return gzip.compress(path.read_bytes(), compresslevel=9, mtime=0)


def build(tag: str, build_number: int, repo: str, jnilibs: Path, names: list[str], abis: list[str]) -> tuple[dict, dict]:
    """Returns (manifest, {asset file name: compressed bytes})."""
    assert TAG.match(tag), f"bad tag {tag}"
    assert REPO.match(repo), f"bad repo {repo}"
    assert build_number >= 0
    engines, files = [], {}
    release = engines_release(tag)
    for name in names:
        for abi in abis:
            path = jnilibs / abi / f"lib{name}.so"
            assert path.is_file() and not path.is_symlink(), f"missing engine program {path}"
            check_elf(path, abi)
            # A downloaded program runs from the app's private folder. The only non-system library an engine may
            # need is libc++_shared.so, which then stays in the APK (MatrixTransportSidecar adds the APK's library
            # folder to LD_LIBRARY_PATH).
            if b"libc++_shared.so" in path.read_bytes():
                assert (jnilibs / abi / "libc++_shared.so").is_file(), f"{path} needs libc++_shared.so, which is missing"
            digest = sha256(path)
            asset = asset_name(name, abi, digest)
            packed = compress(path)
            assert gzip.decompress(packed) == path.read_bytes()
            files[asset] = packed
            engines.append({
                "name": name,
                "version": f"{tag}+{build_number}",
                "abi": abi,
                "size": path.stat().st_size,
                "sha256": digest,
                "download_size": len(packed),
                "download_sha256": hashlib.sha256(packed).hexdigest(),
                "url": f"https://github.com/{repo}/releases/download/{release}/{asset}",
            })
    manifest = {"schema": SCHEMA, "release": tag, "build": build_number, "engines": engines}
    return manifest, files


def verify(manifest_path: Path, assets: Path) -> int:
    """Checks that the staged assets are exactly the manifest's downloads, with the pinned sizes and hashes."""
    manifest = json.loads(manifest_path.read_text())
    assert manifest["schema"] == SCHEMA
    by_name = {e["url"].rsplit("/", 1)[1]: e for e in manifest["engines"]}
    staged = {p.name for p in assets.iterdir()}
    assert set(by_name) == staged, sorted(set(by_name) ^ staged)
    for name, e in by_name.items():
        packed = (assets / name).read_bytes()
        assert len(packed) == e["download_size"] and hashlib.sha256(packed).hexdigest() == e["download_sha256"], name
        program = gzip.decompress(packed)
        assert len(program) == e["size"] and hashlib.sha256(program).hexdigest() == e["sha256"], name
    print(f"{len(by_name)} engine assets match their pins")
    return 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--verify", nargs=2, type=Path, metavar=("MANIFEST", "ASSETS"),
                   help="only check staged assets against a manifest")
    p.add_argument("--tag")
    p.add_argument("--build", type=int)
    p.add_argument("--repo")
    p.add_argument("--jnilibs", type=Path, default=ROOT / "app/src/main/jniLibs")
    p.add_argument("--manifest", type=Path, default=ROOT / "app/build/generated/engine-manifest/engines/downloadable.json")
    p.add_argument("--assets", type=Path, default=None, help="directory to copy the release assets to")
    a = p.parse_args(argv)
    if a.verify:
        return verify(*a.verify)
    if a.tag is None or a.build is None or a.repo is None:
        p.error("--tag, --build and --repo are required")
    manifest, files = build(a.tag, a.build, a.repo, a.jnilibs, downloadable(), engine_abis())
    a.manifest.parent.mkdir(parents=True, exist_ok=True)
    a.manifest.write_text(json.dumps(manifest, indent=1, sort_keys=True) + "\n")
    if a.assets is not None:
        a.assets.mkdir(parents=True, exist_ok=True)
        for asset, packed in files.items():
            (a.assets / asset).write_bytes(packed)
    total = sum(e["size"] for e in manifest["engines"])
    packed_total = sum(e["download_size"] for e in manifest["engines"])
    print(f"{len(manifest['engines'])} downloadable engine files: {total / 1e6:.1f} MB unpacked, "
          f"{packed_total / 1e6:.1f} MB to download -> {a.manifest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
