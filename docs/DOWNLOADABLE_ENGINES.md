# Downloadable engines

The standard APKs leave out the lower-use engine programs and download them in the app when the user wants one.
The core engines stay inside every APK.

| Stays inside the APK | Downloaded on demand (`scripts/engines/downloadable.txt`) |
| --- | --- |
| Xray (libgojni), sing-box, Psiphon, Tor + lyrebird, Aether, Serverless (Aether direct / fork Xray), ByeDPI, AmneziaWG | Lantern / Radiance, Mihomo, Shir o Khorshid, MASQUE (usque), CottenDNS, Matrix transport, dnstt, Slipstream, SOAR |

Size, measured on the V1.0.5 release APKs (compressed sizes inside the APK):

| APK | Before | Downloadable engines | After (estimate) |
| --- | --- | --- | --- |
| arm64-v8a | 182.3 MB | 77.3 MB | ~105 MB |
| universal (3 ABIs) | 523.0 MB | 238.4 MB | ~285 MB |

Per engine (arm64-v8a, download size): Lantern 28.8 MB, Mihomo 18.0, Shir o Khorshid 8.1, MASQUE 4.9, CottenDNS 4.4,
Matrix transport 4.4, dnstt 3.6, Slipstream 2.7, SOAR 2.1.

## Builds

* `./gradlew :app:assembleRelease` builds the standard APK (downloadable engines excluded via `packaging.jniLibs.excludes`).
* `./gradlew -PallEngines=true :app:assembleRelease` (or `MAXIMUS_ALL_ENGINES=1`) builds the full APK with every engine, as before.
  The release workflow publishes it as `MAXIMUSVPN-<version>-arm64-v8a-full.apk` for phones that cannot reach the downloads.
* Moving an engine in or out is one line in `scripts/engines/downloadable.txt`; Gradle, the manifest script and
  `scripts/check-apk.py` all read it.

## Trust and integrity

* The release workflow runs `scripts/engines/downloadable-manifest.py` on the engines it just built. It writes
  `assets/engines/downloadable.json` **into the APK** (so the APK signature covers it) and stages each program,
  gzip-compressed, as an asset `MaximusEngine-<name>-<abi>-<sha12>.so.gz` of the companion release `engines-<tag>`
  (see [Release layout](#release-layout)).
* Each manifest entry pins: name, version (`<tag>+<build>`), ABI, the asset URL, the compressed size and SHA-256, and
  the unpacked size and SHA-256. The URL must be exactly `https://github.com/drfxai/MAXIMUS-VPN/releases/download/<release>/<asset>`,
  where `<release>` is `V<x.y.z>` (V1.0.6 and earlier) or `engines-V<x.y.z>` (from the release after V1.0.6) and
  `<asset>` is the entry's own hash-named file: no other host, owner, repository, extra path, query, fragment or
  escapes (`EngineDownloads.isAllowedUrl`; the Windows app applies the same rule in `ProjectDownloads`). GitHub's
  redirect to its HTTPS asset hosts (`objects.githubusercontent.com`, `release-assets.githubusercontent.com`) is
  followed as before; a redirect to plain HTTP is refused.
  The app reads no remote manifest.
* The app (`EngineDownloads`) downloads over HTTPS only (no redirect to HTTP), stops at the pinned size, checks the
  compressed SHA-256, unpacks with a size bound, checks the program SHA-256 and the ELF CPU type, and only then
  renames it into place, read-only, in `noBackupFilesDir/engine-programs` (0700, never world-readable or writable,
  never backed up). Nothing partial is ever left in place.
* Before every start the program is hashed again against the pin (once per file version per process); a mismatch
  deletes it.
* After an app update, programs pinned by the old APK no longer match and are removed; the user downloads them again.
* Asset names carry the hash, so re-running the release for the same tag does not break the previous build's APKs:
  the publish step keeps the engine assets the previous `MaximusEngines.json` on the companion release pinned and
  removes older ones. `release.yml` checks both releases against exact lists (below), and every engine asset must be
  pinned by the new or the previous `MaximusEngines.json`.
* `UpdateNetworkPolicy` (VPN-only downloads) applies to engine downloads too.

## Release layout

From the release after V1.0.6 on, every app release `V<x.y.z>` has a companion release `engines-V<x.y.z>`
(`scripts/release/engines-release.sh`, used by `release.yml` and the `publish` job of `windows-desktop.yml`, whichever
runs first creates it). The companion is a **published prerelease that is never "Latest"**, so
`releases/latest`, the README badges, the Android update check (`releases/latest`) and the Windows update check (which
skips prereleases) all keep pointing at the app release, while its assets download without a token.

| App release `V<x.y.z>` | Companion release `engines-V<x.y.z>` |
| --- | --- |
| `MAXIMUSVPN-V<x.y.z>-arm64-v8a.apk`, `-universal.apk`, `-arm64-v8a-full.apk` | `MaximusEngine-<name>-<abi>-<sha12>.so.gz` (Android engines) |
| `MAXIMUS-VPN-V<w>-Windows-x64.msi`, `-Setup.exe`, `-Portable.zip`, `SHA256SUMS-windows.txt` | `MaximusEngines.json` (a copy of the pins inside the APKs) |
| `windows-update.json` + `windows-update.json.sig` | `MatrixTransport`, `Aether`, `Serverless`, `Radiance`, `Shirokhorshid` `-source.tar.gz` |
| `MaximusResolverPack-V<x.y.z>.zip` | `MAXIMUS-VPN-Windows-engine-<id>-<version>-<sha12>.zip` (Windows engines) |
| `SHA256SUMS`: only the three APKs and the resolver pack | `SHA256SUMS`: only the Android engines, `MaximusEngines.json` and the five source archives |
| | `SHA256SUMS-windows-engines.txt`: the Windows engine ZIPs the Windows build pins (written by `windows-desktop.yml`) |

* The pins do not change shape: `downloadable-manifest.py` writes `https://github.com/<repo>/releases/download/engines-<tag>/<asset>`
  into the manifest inside the signed APK, with the same compressed and unpacked SHA-256 and sizes. The Windows app
  pins ZIPs by name, size and SHA-256 (`windows-engines.json`) and looks the name up on the project's releases,
  companion releases first.
* `release.yml` publishes the companion first, checks that a pinned URL downloads without a token, and only then
  makes the app release public and Latest. Its checks: each `SHA256SUMS` lists exactly its own release's files; the
  companion holds exactly `MaximusEngines.json`, the five source archives and its `SHA256SUMS` besides engine
  programs, Windows engine ZIPs and `SHA256SUMS-windows-engines.txt`; the app release holds exactly the three APKs,
  the resolver pack and `SHA256SUMS` besides the Windows files; no engine, manifest or source archive is on it.
* The `publish` job of `windows-desktop.yml` uploads the engine ZIPs and `SHA256SUMS-windows-engines.txt` to the
  companion before it replaces the installers, checks every pinned ZIP is there with its pinned size, and fails if a
  Windows engine ZIP lands on the app release.
* **V1.0.6 and earlier** used one release for everything. Their APKs and Windows builds pin assets on the app release
  itself; those assets are left exactly where they are. **Both publish flows refuse such a tag** (fail closed, before
  anything is uploaded, signed or retagged): `release.yml` and the `publish` job of `windows-desktop.yml` stop with an
  error when the app release carries any engine, `MaximusEngines.json`, source archive or Windows engine ZIP, or
  carries APKs but has no companion release. So a re-run for V1.0.6 can never replace its APKs, checksums or the
  engine files its APKs pin; ship a new version instead.

## Starting a downloaded program

Android 10+ (targetSdk ≥ 29) refuses `execve` on files in app data (W^X). The engines are executables, not JNI
libraries, so `System.load` does not apply. `EngineExec` starts a downloaded program through the system dynamic linker:
`/system/bin/linker64 <program> <args>` (or `/system/bin/linker` for 32-bit ARM), which maps it like a library. On
Android 7–9 the program is executed directly (owner exec bit set). Programs Android installed from the APK are
started as before.

Limits:

* argv[0] is the program path, but `/proc/self/exe` is the linker. A program that re-executes itself through
  `os.Executable()` would start the linker; none of the downloaded engines does this today.
* A program may need only Android's own libraries plus `libc++_shared.so`, which then stays in the APK (the manifest
  script fails the release otherwise; Matrix transport gets the APK library folder on `LD_LIBRARY_PATH`).
* Running through the linker relies on Android's documented support for invoking the linker directly (Android 10+).
  `downloadable-engines.yml` proves a pinned Go engine starts that way on API 29 and 35 emulators, and the release
  smoke test runs the published x86_64 Mihomo asset through the linker; starting from the app's own SELinux domain
  needs a real device.

## In the app

* Settings → Engine updates → **Downloadable engines**: Download (size), progress, cancel, delete.
* Profiles that need a missing engine say so ("not downloaded yet; download it in Settings › Engine updates"), and
  Smart Connect skips them, since `RuntimeCapabilities.unsupportedReason` reports them as unavailable.
* Strings in English, Persian and Russian (`res/values*/strings_engines.xml`).
