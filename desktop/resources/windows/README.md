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

Lower-use engines are **not** bundled: `scripts/windows/build-downloadable-engines.sh` packs Tor, MASQUE (usque),
Xray, Serverless, Mihomo, dnstt and Aether (built on a Windows runner by `scripts/windows/build-aether.sh`) as `MAXIMUS-VPN-Windows-engine-*.zip` plus `windows-engines.json`, which the build
puts into the app (`ENGINE_MANIFEST_FILE`). The app downloads a ZIP from the project's releases on demand; the elevated
helper checks it against that pinned manifest and unpacks it into `%ProgramData%\MAXIMUS VPN\programs` (administrators
only).

See THIRD_PARTY_NOTICES.md.
