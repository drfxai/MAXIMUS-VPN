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
  gzip-compressed, as a release asset `MaximusEngine-<name>-<abi>-<sha12>.so.gz`.
* Each manifest entry pins: name, version (`<tag>+<build>`), ABI, the asset URL (must be `https://github.com/.../releases/download/...`),
  the compressed size and SHA-256, and the unpacked size and SHA-256. The app reads no remote manifest.
* The app (`EngineDownloads`) downloads over HTTPS only (no redirect to HTTP), stops at the pinned size, checks the
  compressed SHA-256, unpacks with a size bound, checks the program SHA-256 and the ELF CPU type, and only then
  renames it into place, read-only, in `noBackupFilesDir/engine-programs` (0700, never world-readable or writable,
  never backed up). Nothing partial is ever left in place.
* Before every start the program is hashed again against the pin (once per file version per process); a mismatch
  deletes it.
* After an app update, programs pinned by the old APK no longer match and are removed; the user downloads them again.
* Asset names carry the hash, so re-running the release for the same tag does not break the previous build's APKs:
  the publish step keeps the previous build's engine assets and removes older ones. `release.yml`'s exact asset
  check is extended, not loosened: non-engine assets are still an exact list, and every engine asset must be pinned
  by the new or the previous `MaximusEngines.json`.
* `UpdateNetworkPolicy` (VPN-only downloads) applies to engine downloads too.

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
