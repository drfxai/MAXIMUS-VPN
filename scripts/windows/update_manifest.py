#!/usr/bin/env python3
"""Writes the Windows update manifest (windows-update.json) that the app's in-app updater checks.

  update_manifest.py [--build N] <dist dir> <version X.Y.Z> <release tag> [notes file]

Lists the MSI, Setup.exe and portable ZIP of MAXIMUS-VPN-V<version>-Windows-x64 in <dist dir> with their size and
SHA-256, for release <tag>. --build N records the Windows build number (windows-desktop.yml's run number, the one
built into the app as BuildInfo.BUILD) so the app offers a rebuild of the same version with a higher build; the
number is covered by the signature like the rest. The publish job signs "MAXIMUS-WINDOWS-UPDATE-V1\\n" + these exact bytes with ECDSA P-256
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
    args = sys.argv[1:]
    build = None
    if args[:1] == ["--build"]:
        if len(args) < 2 or not re.fullmatch(r"[1-9][0-9]{0,7}", args[1]):
            raise SystemExit(f"bad build number {args[1:2]!r}")
        build = int(args[1])
        args = args[2:]
    if len(args) not in (3, 4):
        raise SystemExit(__doc__)
    dist, version, tag = args[0:3]
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise SystemExit(f"bad version {version!r}")
    if not re.fullmatch(r"V\d+\.\d+\.\d+", tag):
        raise SystemExit(f"bad tag {tag!r}")
    notes = ""
    if len(args) == 4 and os.path.isfile(args[3]):
        notes = open(args[3], encoding="utf-8").read()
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
    if build is not None:
        manifest["build"] = build
    sys.stdout.write(json.dumps(manifest, sort_keys=True, separators=(",", ":"), ensure_ascii=False))


if __name__ == "__main__":
    main()
