# Pinned native engine versions

`sing-box` is a separate GPL-3.0-or-later program downloaded at build time by
`scripts/engines/singbox.sh` and copied to `app/src/main/jniLibs/<abi>/libsingbox.so`.
No binary is committed. The pin in that script **is** the source of truth; this file records
the current and previous pin so a bad release can be rolled back without guesswork.

## sing-box

| release | role | ABI | upstream asset | SHA-256 |
|---|---|---|---|---|
| `1.14.13` | current | `arm64-v8a` | `sing-box-1.14.13-android-arm64.tar.gz` | `32852688bbb4ca8cd093b3c3137591e9f9266f112de5eeb6c9c4386846a25e19` |
| `1.14.13` | current | `armeabi-v7a` | `sing-box-1.14.13-android-arm.tar.gz` | `f2c21ae020a70f1dbbff107c103e1df62980dea3cc244121b8555fd3c2a36a7d` |
| `1.14.13` | current | `x86_64` | `sing-box-1.14.13-android-amd64.tar.gz` | `45d1ecf8d74f17496012ff43c796474e0b4c78701cd202d8dcf8a533d6c61b97` |
| `1.14.7` | previous | `arm64-v8a` | `sing-box-1.14.7-android-arm64.tar.gz` | `e0d981727db9714441caab2e4d08e70a00a98184bd7b75701270a0b85b34b2e3` |
| `1.14.7` | previous | `armeabi-v7a` | `sing-box-1.14.7-android-arm.tar.gz` | `fd0e7cbdd4a03f0be3719cdb2894506c6a86a34ee4065aed9d24f97e1c5fd925` |
| `1.14.7` | previous | `x86_64` | `sing-box-1.14.7-android-amd64.tar.gz` | `5a52cc25b0968699f4af73a0f9cd0f3a3f75de3c158df3ecda33bfdf9a44b990` |

Sources: `https://github.com/SagerNet/sing-box/releases/tag/v1.14.13` and `.../tag/v1.14.7`.
The `1.14.13` rows were computed on 2027-01-01 by downloading the three assets and hashing
them locally. The `1.14.7` rows are the previous current pin, kept as the rollback target.

`x86` is deliberately absent: the sing-box Android release has no `386` build in this set and
no engine script targets it, so `scripts/engine-abis.txt` does not list it and Gradle rejects
`-PtargetAbi=x86`.

## Which ABIs exist

`scripts/engine-abis.txt` is the single list. `scripts/build-engines.sh` uses it as its default
argument list and `app/build.gradle.kts` rejects any `-PtargetAbi` outside it with an error that
names the supported ABIs. `app/src/test/java/com/example/EngineAbiPinTest.kt` fails when the
sing-box hash table, that file and this document disagree.

## Rollback to the previous pin

No file edit needed; the script accepts the previous version by name:

```bash
SINGBOX_VERSION=1.14.7 bash scripts/build-engines.sh arm64-v8a armeabi-v7a x86_64
bash gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
```

The build fails at `sha256sum --check` if the asset does not match the pinned hash, so a wrong
or swapped download cannot be installed. To make the rollback permanent, change the default in
`scripts/engines/singbox.sh` (`version="${SINGBOX_VERSION:-1.14.7}"`) and move the table rows in
this file; keep both releases listed until the next forward pin is verified.

## Making a new pin

1. Read the upstream release page and copy the digest of each `sing-box-<v>-android-{arm64,arm,amd64}.tar.gz` asset.
2. Add a `<v>:<abi>` row per ABI in `scripts/engines/singbox.sh`, keep the old version's rows.
3. Update the table above, keeping one `current` and one `previous` release.
4. Run `bash gradlew --no-daemon :app:testDebugUnitTest` (the pin test checks the three files agree)
   and a release build of all three ABIs.

## Not covered here

Other engines have their own pins (`scripts/engines/*.sh`, `scripts/fetch-libxray-android.sh`,
`PrivatePsiphonArtifact.kt`). This file records only the sing-box rollback path, because that is
the one whose pin previously had no previous-version record.
