"""Fail a release if its supposedly standalone APK has missing/wrong native ABIs.

Usage: check-apk.py APK (arm64-v8a|universal) [standard|full]
A standard APK leaves out the downloadable engines (scripts/engines/downloadable.txt) and instead carries the
manifest that pins them (assets/engines/downloadable.json, covered by the APK signature); a full APK (built with
-PallEngines=true) carries every engine program.
"""
import json
import sys
from pathlib import Path
import zipfile
path, requested, *rest = sys.argv[1:]
kind = rest[0] if rest else "standard"
assert kind in ("standard", "full"), kind
repo_root = Path(__file__).resolve().parents[1]
assets_root = repo_root / "app/src/main/assets"
downloadable = {line.split("#", 1)[0].strip() for line in (repo_root / "scripts/engines/downloadable.txt").read_text().splitlines()} - {""}
expected_elf = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}
with zipfile.ZipFile(path) as apk:
    assert apk.testzip() is None, "Corrupt ZIP entry"
    assert {"AndroidManifest.xml", "classes.dex", "resources.arsc"} <= set(apk.namelist())
    for part in range(1, 7):
        asset = f"assets/resolvers/part_{part}.txt"
        expected = Path(__file__).resolve().parents[1] / "app/src/main" / asset
        assert apk.read(asset) == expected.read_bytes(), f"Resolver asset differs: {asset}"
    unlock_asset = "assets/unlock/dns.txt"
    assert apk.read(unlock_asset) == (assets_root / "unlock/dns.txt").read_bytes(), f"Unlock DNS asset differs: {unlock_asset}"
    abis = {name.split("/")[1] for name in apk.namelist() if name.startswith("lib/") and name.endswith(".so")}
    assert abis == {"arm64-v8a"} if requested == "arm64-v8a" else {"arm64-v8a", "armeabi-v7a", "x86_64"} <= abis, abis
    psiphon_asset = "psiphon/public-config.json"
    assert apk.read(f"assets/{psiphon_asset}") == (assets_root / psiphon_asset).read_bytes(), "Bundled public Psiphon profile differs"
    # Check both the packaged path and the ELF header for each shipped engine.
    for abi in (["arm64-v8a"] if requested == "arm64-v8a" else ["arm64-v8a", "armeabi-v7a", "x86_64"]):
        for engine in ("aether", "serverless", "byedpi", "mihomo", "singbox", "psiphon", "shirokhorshid", "dnstt", "cottendns", "soar", "vaydns", "slipstream", "lyrebird", "tor", "usque", "matrixtransport", "radiance", "amneziawg", "amneziawg_android"):
            entry = f"lib/{abi}/lib{engine}.so"
            if kind == "standard" and engine in downloadable:
                assert entry not in apk.namelist(), f"{engine} is downloadable but still packaged for {abi}"
                continue
            assert entry in apk.namelist(), f"{engine} engine missing for {abi}"
            with apk.open(entry) as library:
                header = library.read(20)
            assert len(header) == 20 and header[:4] == b"\x7fELF" and header[5] == 1, f"Invalid ELF: {entry}"
            assert (header[4], int.from_bytes(header[18:20], "little")) == expected_elf[abi], f"Wrong ELF ABI: {entry}"
    assert all(item.compress_type == zipfile.ZIP_DEFLATED for item in apk.infolist() if item.filename.endswith(".so")), "Expected extracted native libraries"
    manifest_entry = "assets/engines/downloadable.json"
    if kind == "standard":
        # The pins the app trusts: every downloadable engine, for every engine ABI, with sizes and hashes.
        manifest = json.loads(apk.read(manifest_entry))
        assert manifest["schema"] == 1, manifest.get("schema")
        pinned = {(e["name"], e["abi"]) for e in manifest["engines"]}
        abis_needed = ["arm64-v8a", "armeabi-v7a", "x86_64"]
        assert pinned == {(n, a) for n in downloadable for a in abis_needed}, sorted(pinned)
        for e in manifest["engines"]:
            assert e["url"].startswith("https://github.com/") and "/releases/download/" in e["url"], e["url"]
            assert len(e["sha256"]) == 64 and len(e["download_sha256"]) == 64, e
            assert 0 < e["download_size"] and 0 < e["size"], e
    print(path, kind, "verified native ABIs:", sorted(abis))

