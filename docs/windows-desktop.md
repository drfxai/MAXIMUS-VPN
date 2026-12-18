# MAXIMUS VPN for Windows x64

The app is named **MAXIMUS VPN** in English and **ماکسیموس VPN** in Persian.

Version: `desktop/version.txt` (currently `1.0.3`, shown as **V1.0.3**). Release files:
`MAXIMUS-VPN-V1.0.3-Windows-x64.msi`, `MAXIMUS-VPN-V1.0.3-Windows-x64-Setup.exe`,
`MAXIMUS-VPN-V1.0.3-Windows-x64-Portable.zip` and `SHA256SUMS-windows.txt`, plus the signed update manifest
`windows-update.json` (+ `.sig`). From the release after V1.0.6 the downloadable engine ZIPs
(`MAXIMUS-VPN-Windows-engine-<id>-<version>-<sha12>.zip`, with `SHA256SUMS-windows-engines.txt`) are on the companion
release `engines-<tag>` (a prerelease, never Latest), not on the app release; see
[Downloadable engines](DOWNLOADABLE_ENGINES.md#release-layout). Publishing to a release in the single-release layout
(V1.0.6 and earlier) is refused, so its files are never replaced. The app downloads release files only from
`https://github.com/drfxai/MAXIMUS-VPN/releases/download/<release>/<asset>` (`ProjectDownloads`).

Unsigned: there is no code-signing certificate yet, so Windows SmartScreen may warn on the installers and the portable
app (choose *More info* → *Run anyway*).

Upgrades: the MSI (fixed upgrade code `6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41`) replaces any other installed version with
that code, older or newer, so V1.0.1 (MSI ProductVersion 1.0.1) also replaces the earlier 1.1.x test MSIs. Setup.exe
(fixed AppId) replaces an earlier Setup.exe install and uninstalls an MSI install of the app before installing.

In-app updates compare (version, build). Each Windows build carries a build number (`BuildInfo.BUILD`, the
`windows-desktop.yml` run number, `MAXIMUS_WINDOWS_BUILD`), and the publish job signs the same number into
`windows-update.json` (`"build"`). The app offers a newer version, or the same version with a higher signed build (a
same-version rebuild such as Windows V1.0.3 republished on the V1.0.7 release); never an older version or build. A
manifest without `build`, or a local build (`BUILD` 0), keeps the version-only rule. Apps from before build numbers
(the Windows V1.0.3 builds published up to Android build 201) compare the version only, so they see a rebuild only
when the Windows version moves on or after a manual reinstall.

## Layout

| Path | What |
| --- | --- |
| `core/` | Shared, Android-independent Kotlin/JVM core (standalone Gradle build): share-link parser, subscription decoder, sing-box JSON import, sing-box config generation (TUN and test proxy), Psiphon config, Smart Connect planner, cf=N probe, traffic verification, failure reasons, helper IPC, encrypted node store. It also compiles four pure files of the Android app from their single copy in `app/` (`SecretRedactor`, `ManualEnginePick`, `CloudflareRanges`, `PsiphonFallbackLadder`) and runs their Android unit tests, so the rules are shared without a fork. The Android build does not depend on `core/` yet. |
| `desktop/` | Compose Multiplatform Desktop app (standalone Gradle build, `includeBuild("../core")`). Screens: Home, Connection (engine picker), Personal configs, Logs, Settings. No Servers, Panels or AI agent sections. |
| `scripts/windows/` | `build-engines.sh` (everything below into `desktop/resources/windows`), `fetch-singbox.sh`, `fetch-wintun.sh`. |
| `scripts/radiance/build-windows.sh` | Radiance for windows/amd64. |
| `scripts/engines/common.sh` | `ENGINE_TARGET=windows-amd64` builds `<name>.exe` with `GOOS=windows GOARCH=amd64 CGO_ENABLED=0`; Android builds (ABI) are unchanged. |

Build locally: `bash scripts/windows/build-engines.sh` (Linux + Go), then `./gradlew -p desktop createDistributable packageBrandedMsi` on Windows (Setup.exe: Inno Setup 6.7, `desktop/packaging/inno/maximus.iss`).
Tests: `./gradlew -p core test` and `./gradlew -p desktop test` (any OS).

## How a connection runs

1. The UI (normal user) writes a random 256-bit token to `%LOCALAPPDATA%\MAXIMUS VPN\control\control.token`.
2. On Connect, if the helper is not running, the UI starts `MAXIMUS VPN.exe --helper --control-dir-b64 <dir>` elevated
   (the control folder as base64url of its UTF-8 path, because the jpackage launcher hands arguments to the JVM in the
   ANSI code page and a non-ASCII user folder used to arrive as `?`, ending in a bare "Failed to launch JVM" box; the
   helper now never lets an error escape: it writes `%ProgramData%\MAXIMUS VPN\logs\helper.log` and
   `control\helper.error`, and the UI shows the reason and the log path; one UAC prompt;
   or, optionally, a logon scheduled task with highest privileges — installed MSI only). The helper binds
   `127.0.0.1` on a random port, writes it to `control\helper.port`, and answers only requests carrying the token
   (constant-time compare; one JSON object per line).
3. The helper probes direct Cloudflare reachability (cf=N), plans the attempts (Smart Connect: last verified here →
   tested personal configs if allowed → Lantern → Psiphon over Lantern → Psiphon → untested configs; configs that need
   Cloudflare directly go last under cf=0; a manual pick is exact and never switches; direct Psiphon failing hands
   over to Psiphon over Lantern once).
4. For an engine: start the sidecar (Radiance with an authenticated loopback SOCKS; Psiphon with the bundled public
   settings, chained through Radiance for Psiphon over Lantern), wait for its ready line, and verify real traffic
   (an HTTPS fetch of Cloudflare's trace through its SOCKS). Then start `sing-box.exe` with a TUN inbound on wintun
   (`auto_route`, `strict_route`), DNS over HTTPS to 1.1.1.1 through the tunnel with `hijack-dns`, QUIC refused so
   browsers use TCP, the engines' own traffic sent direct by process name, and verify again through the system
   route. Exit IP and country come from the trace.
5. A personal config goes straight to sing-box as the tunnel's outbound (WireGuard as a sing-box endpoint).
6. Kill switch (Settings, off by default): when a sidecar or sing-box exits while connected, the helper replaces the
   tunnel with a sing-box "reject everything except LAN" tunnel until the user disconnects.

## Local proxy port (System Proxy mode)

Settings → Connection → **Windows System Proxy** shows a *Local proxy port* field. Empty (the default) keeps the old
behaviour: a free loopback port each Connect. A fixed port from 1024 to 65535 (for example `10808`, the port
v2rayN-style apps use) makes the mixed SOCKS5/HTTP inbound listen on `127.0.0.1:<port>`, so apps you point at it by
hand keep working across reconnects; Windows' proxy settings follow the same port. The port is checked before any
engine starts: the LAN Gateway's own port (while the gateway is on) is refused, and a port another program already
holds fails with "port in use" instead of silently moving. TUN mode is unchanged.

## Personal configs (nodes)

- Add by pasting into the box (or *Import file…*): share links `vless://`, `vmess://` (v2rayN base64 JSON and URL
  form), `trojan://`, `ss://` (SIP002, plain 2022 keys, legacy base64), `hysteria2://`/`hy2://` (obfs salamander,
  port hopping), `tuic://`, `wireguard://`/`wg://`; a sing-box JSON config or outbound(s); a base64 or plain list; or a
  subscription URL (`http(s)://`, refreshed from the Subscriptions list; nodes keep their test results across
  refreshes when unchanged).
- Things sing-box cannot carry are refused with a reason (xhttp/kcp transports, TCP HTTP header obfuscation, VLESS
  encryption other than none, chained `detour` outbounds, legacy WireGuard outbounds, Clash YAML for now).
- Test / Test all: sing-box runs as a local authenticated proxy (no admin) and the trace fetch gives latency and exit.
- Edit: name and the raw sing-box outbound JSON (validated). Delete. Connect.
- Stored in `%LOCALAPPDATA%\MAXIMUS VPN\nodes.dat`, encrypted with Windows DPAPI (current user).
- The Android app already has its own personal-config (servers/import/subscription) screens; this PR does not change
  them.

## Known limits

- No real Windows device test yet; CI proves build, unit tests, `sing-box check` of generated configs on Linux and
  Windows, engine executables starting, and the wintun adapter coming up on a Windows runner.
- Psiphon's local SOCKS port has no authentication (as on Android); any local process could use it while connected.
- The portable ZIP runs the engines from a user-writable folder; the logon helper task is therefore allowed only for
  the installed MSI under Program Files.
- QR image import, Clash YAML, Shir o Khorshid, Aether/WARP and other Android engines are not in this version.
