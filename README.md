<div align="center">

**English** | [Русский](README.ru.md) | [فارسی](README.fa.md)

<img src="docs/media/cover.webp" alt="MAXIMUS VPN — Your network. Your control." width="100%">

# MAXIMUS VPN

**An Android network toolkit. One place to connect, investigate and recover.**

[![Release](https://img.shields.io/github/v/release/drfxai/MAXIMUS-VPN?style=flat-square&color=d4a843)](https://github.com/drfxai/MAXIMUS-VPN/releases/latest)
[![Android 7+](https://img.shields.io/badge/Android-7.0%2B-38bdb0?style=flat-square)](https://github.com/drfxai/MAXIMUS-VPN/releases/latest)
[![CI](https://github.com/drfxai/MAXIMUS-VPN/actions/workflows/checks.yml/badge.svg?branch=main)](https://github.com/drfxai/MAXIMUS-VPN/actions/workflows/checks.yml)
[![License: AGPL-3.0](https://img.shields.io/github/license/drfxai/MAXIMUS-VPN?style=flat-square&color=d4a843)](LICENSE)

### [![Download for Android](https://img.shields.io/github/v/release/drfxai/MAXIMUS-VPN?display_name=tag&label=Download%20for%20Android&style=for-the-badge&logo=android&logoColor=white&color=d4a843)](https://github.com/drfxai/MAXIMUS-VPN/releases/latest)

Smart Connect · Network LAB · Clean IP discovery · Private server tools

</div>

<div dir="ltr" align="left">

## Language picker

On first launch MAXIMUS asks which language to use — **English**, **Русский** or **فارسی** — before any other onboarding. You can switch at any time in **Settings › Appearance**; Android 13+ also lists MAXIMUS under the system per-app language setting.

<p align="center"><img src="docs/assets/language-picker-demo.gif" width="320" alt="Animated preview of the MAXIMUS VPN first-launch language picker switching between English and Russian"></p>

<p align="center"><sub>Animated preview of the first-launch screen · <a href="docs/assets/language-picker-demo.mp4">Watch the MP4</a></sub></p>

## See the app

Actual captures of the published **V1.0.2** APK on Android 15. These show a clean installation with the app-provided public node list and no active tunnel. No private accounts, user-supplied profiles or invented connection results have been added.

<table>
<tr>
<td align="center" width="25%"><img src="docs/media/screenshots/tunnel.png" alt="Actual MAXIMUS VPN Tunnel screen" width="240"><br><b>Tunnel</b><br>Your connection workspace</td>
<td align="center" width="25%"><img src="docs/media/screenshots/nodes.png" alt="Actual MAXIMUS VPN Nodes screen" width="240"><br><b>Nodes</b><br>Profiles and subscriptions</td>
<td align="center" width="25%"><img src="docs/media/screenshots/lab.png" alt="Actual MAXIMUS VPN LAB screen" width="240"><br><b>Network LAB</b><br>Measure before choosing</td>
<td align="center" width="25%"><img src="docs/media/screenshots/panels.png" alt="Actual MAXIMUS VPN Panels screen" width="240"><br><b>Panels</b><br>Your infrastructure tools</td>
</tr>
</table>

[Capture details](docs/media/screenshots/capture.json) · [Media gallery](docs/media/README.md)

## Built for changing networks

| Explore | What MAXIMUS provides |
| :--- | :--- |
| **Smart Connect** | Tries eligible paths with real requests and rechecks; adapts recovery choices to measured network conditions. |
| **Unlock mode** | Anti-sanction DNS with no config: health-checked servers make services that block Iranian users (Gemini, AI Studio, OpenAI APIs) reachable; only DNS changes, so filtered sites still need a tunnel. [Details](docs/UNLOCK_DNS.md) |
| **Network LAB** | Network diagnosis, configuration experiments, service checks and evidence for choosing a route. |
| **Clean IP discovery** | Uses TCP timing to shortlist addresses, then validates candidates with the actual configuration. |
| **Multiple engines** | Xray, sing-box and Mihomo cores; Psiphon and Shir o Khorshid; Lantern; Tor (Snowflake and lyrebird bridges); WARP through Aether (WireGuard, MASQUE, HTTP/2 Matrix Transport, QUIC); Serverless direct access; DNS tunnels (dnstt, Slipstream, CottenDNS); ByeDPI, AmneziaWG and SOAR. |
| **Your infrastructure** | 3X-UI installation, Cloudflare/BPB workflows, configuration import and server management. |
| **Connection controls** | DNS and routing settings, diagnostics, failover controls and Android Always-on VPN integration. |

### Find a better path

<img src="docs/media/smart-connect.webp" alt="Promotional artwork — Find a better path. Smart Connect + Network LAB." width="100%">

Transport support depends on the engine and configuration. **WARP over TCP uses Aether / Matrix Transport HTTP/2; WireGuard uses UDP.** Psiphon requires valid network settings; Tor bridges and DNS tunnels need reachable infrastructure. A bundled engine or successful handshake alone does not prove internet access on your network. See the [engine guide](docs/SMART_CONNECT_ENGINE_RECOVERY.md).

## Get started

1. Download the latest APK from the [official release page](https://github.com/drfxai/MAXIMUS-VPN/releases/latest).
2. Import a profile or subscription in **Nodes**, or configure your own infrastructure in **Panels**.
3. Open **Tunnel**, choose a profile and connect. Use **LAB** when a route needs investigation.

| Download | Choose this when… |
| :--- | :--- |
| [ARM64 APK](https://github.com/drfxai/MAXIMUS-VPN/releases/latest) | You use a modern ARM64 Android phone. Recommended for most users. |
| [Universal APK](https://github.com/drfxai/MAXIMUS-VPN/releases/latest) | You need ARM32 or x86_64 support, or are unsure about your device. |
| [`SHA256SUMS`](https://github.com/drfxai/MAXIMUS-VPN/releases/latest) | You want to check the downloaded files. |

Android **7.0 or later** is required. To update, install the official APK over your current installation. Keep your profiles backed up. For protection when the app is not running, configure Android **Always-on VPN** and **Block connections without VPN**.

### Local proxy port

Proxy mode can listen on a fixed local port instead of a random one, for apps you point at `127.0.0.1` yourself
(for example `10808`, as in v2rayN). Android: **Settings → Connection → Local proxy mode → Local proxy port** (the
SOCKS5 entrance stays on 127.0.0.1 and keeps its username and password). Windows: **Settings → Connection → Windows
System Proxy → Local proxy port**. Leave it empty for automatic; a port already in use is reported instead of moved.

## Documentation

- [Documentation hub](docs/README.md) — user guides, engines and infrastructure.
- [Build from source](docs/BUILDING.md) — toolchains, native runtimes and validation.
- [Contributing](CONTRIBUTING.md) — issues, focused changes and checks.
- [Security policy](SECURITY.md) — limitations and private vulnerability reports.
- [Third-party notices](THIRD_PARTY_NOTICES.md) — upstream components and source requirements.

## License & support

MAXIMUS VPN application code owned by DrFX is offered under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0-only). Third-party components retain the licenses listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Report reproducible bugs through [Issues](https://github.com/drfxai/MAXIMUS-VPN/issues). Remove tokens, private keys, subscription URLs and server credentials from reports. For vulnerabilities, follow [SECURITY.md](SECURITY.md).

</div>

<div align="center">

**MAXIMUS VPN · DrFXAi**

Your network. Your control.

[Download](https://github.com/drfxai/MAXIMUS-VPN/releases/latest) · [Русский](README.ru.md) · [فارسی](README.fa.md) · [Documentation](docs/README.md)

</div>
