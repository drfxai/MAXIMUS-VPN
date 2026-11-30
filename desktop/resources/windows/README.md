# Engines bundled with the Windows build

CI (`.github/workflows/windows-desktop.yml`) fills this folder before packaging; nothing here is committed
except this note:

| File | From | License |
| --- | --- | --- |
| `radiance.exe` | `scripts/radiance/build-windows.sh` (getlantern/radiance, pinned commit) | GPL-3.0 |
| `psiphon.exe` | `TARGET=windows-amd64 scripts/engines/psiphon.sh` (psiphon-tunnel-core, pinned) | GPL-3.0 |
| `psiphon/public-config.json` | `app/src/main/assets/psiphon/public-config.json` | network settings |
| `sing-box.exe`, `libcronet.dll` | `scripts/windows/fetch-singbox.sh` (upstream release, SHA-256 pinned) | GPL-3.0-or-later |
| `wintun.dll` | `scripts/windows/fetch-wintun.sh` (wintun.net 0.14.1, SHA-256 pinned) | Wintun Prebuilt Binaries License |

See THIRD_PARTY_NOTICES.md.
