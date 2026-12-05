#!/usr/bin/env python3
"""Writes the Windows update manifest (windows-update.json) that the app's in-app updater checks.

  update_manifest.py <dist dir> <version X.Y.Z> <release tag> [notes file]

Lists the MSI, Setup.exe and portable ZIP of MAXIMUS-VPN-V<version>-Windows-x64 in <dist dir> with their size and
SHA-256, for release <tag>. The publish job signs "MAXIMUS-WINDOWS-UPDATE-V1\\n" + these exact bytes with ECDSA P-256
(HUB_SIGNING_KEY) into windows-update.json.sig; the app refuses the manifest without a matching signature.
The project has no Authenticode certificate yet, so "authenticode" says the files are unsigned (a file that does carry
a signature must still be valid); when one is added, list its SHA-1 thumbprints here with "signed": true.
"""
import hashlib
import json
import os
import re
import sys


def main():
    if len(sys.argv) not in (4, 5):
        raise SystemExit(__doc__)
    dist, version, tag = sys.argv[1:4]
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise SystemExit(f"bad version {version!r}")
    if not re.fullmatch(r"V\d+\.\d+\.\d+", tag):
        raise SystemExit(f"bad tag {tag!r}")
    notes = ""
    if len(sys.argv) == 5 and os.path.isfile(sys.argv[4]):
        notes = open(sys.argv[4], encoding="utf-8").read()
        notes = re.sub(r"<!--.*?-->", "", notes, flags=re.S).replace("\r\n", "\n").strip()[:4000]
    base = f"MAXIMUS-VPN-V{version}-Windows-x64"
    files = []
    for name in (f"{base}.msi", f"{base}-Setup.exe", f"{base}-Portable.zip"):
        data = open(os.path.join(dist, name), "rb").read()
        files.append({"name": name, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()})
    manifest = {
        "schema": "maximus-windows-update/1",
        "version": version,
        "tag": tag,
        "files": files,
        "authenticode": {"signed": False, "thumbprints": []},
        "notes": notes,
    }
    sys.stdout.write(json.dumps(manifest, sort_keys=True, separators=(",", ":"), ensure_ascii=False))


if __name__ == "__main__":
    main()
