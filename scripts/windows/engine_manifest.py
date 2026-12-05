#!/usr/bin/env python3
"""Packs the Windows app's downloadable engines and writes their pinned manifest.

  engine_manifest.py pack <stage dir> <out dir> <id>=<version> ...
  engine_manifest.py check <manifest> <dir with the ZIPs>

<stage dir>/<id>/ holds each engine's files exactly as the app unpacks them into its engines/<id>/ folder. Each
becomes MAXIMUS-VPN-Windows-engine-<id>-<version>-<sha12>.zip (sorted names, fixed times, so the same files give the
same ZIP), and windows-engines.json lists for every engine its version, the ZIP's name, size and SHA-256, and every
file inside with its size and SHA-256. The app is built with that manifest and accepts nothing that differs.
"""
import hashlib
import io
import json
import os
import re
import sys
import zipfile

SCHEMA = "maximus-windows-engines/1"
SAFE_PATH = re.compile(r"^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")
ENGINE_ID = re.compile(r"^[a-z][a-z0-9-]{1,31}$")
VERSION = re.compile(r"^[0-9A-Za-z.+-]{1,40}$")
FIXED_TIME = (2026, 1, 1, 0, 0, 0)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def files_of(folder: str):
    out = []
    for base, dirs, names in os.walk(folder):
        dirs.sort()
        for name in sorted(names):
            full = os.path.join(base, name)
            rel = os.path.relpath(full, folder).replace(os.sep, "/")
            if not SAFE_PATH.match(rel) or ".." in rel.split("/"):
                raise SystemExit(f"unsafe file name in {folder}: {rel!r}")
            out.append((rel, full))
    out.sort()
    return out


def pack(stage: str, out: str, pins):
    engines = []
    for pin in pins:
        eid, _, version = pin.partition("=")
        if not ENGINE_ID.match(eid) or not VERSION.match(version):
            raise SystemExit(f"bad engine pin {pin!r}")
        listed = []
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
            for rel, full in files_of(os.path.join(stage, eid)):
                data = open(full, "rb").read()
                info = zipfile.ZipInfo(rel, FIXED_TIME)
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o644 << 16
                z.writestr(info, data)
                listed.append({"path": rel, "size": len(data), "sha256": sha256(data)})
        if not listed:
            raise SystemExit(f"engine {eid} has no files")
        blob = buf.getvalue()
        digest = sha256(blob)
        asset = f"MAXIMUS-VPN-Windows-engine-{eid}-{version}-{digest[:12]}.zip"
        with open(os.path.join(out, asset), "wb") as f:
            f.write(blob)
        engines.append({"id": eid, "version": version, "asset": asset, "size": len(blob), "sha256": digest, "files": listed})
        print(f"{asset}: {len(blob)} bytes, {len(listed)} files")
    manifest = {"schema": SCHEMA, "engines": engines}
    with open(os.path.join(out, "windows-engines.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=1, sort_keys=True)
        f.write("\n")


def check(manifest_path: str, folder: str):
    manifest = json.load(open(manifest_path, encoding="utf-8"))
    assert manifest["schema"] == SCHEMA, manifest.get("schema")
    for e in manifest["engines"]:
        blob = open(os.path.join(folder, e["asset"]), "rb").read()
        assert len(blob) == e["size"] and sha256(blob) == e["sha256"], e["asset"]
        with zipfile.ZipFile(io.BytesIO(blob)) as z:
            names = sorted(z.namelist())
            assert names == sorted(f["path"] for f in e["files"]), e["asset"]
            for f in e["files"]:
                data = z.read(f["path"])
                assert len(data) == f["size"] and sha256(data) == f["sha256"], f["path"]
        print(f"ok {e['asset']}")


if __name__ == "__main__":
    if len(sys.argv) >= 4 and sys.argv[1] == "pack":
        pack(sys.argv[2], sys.argv[3], sys.argv[4:])
    elif len(sys.argv) == 4 and sys.argv[1] == "check":
        check(sys.argv[2], sys.argv[3])
    else:
        raise SystemExit(__doc__)
