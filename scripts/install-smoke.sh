#!/usr/bin/env bash
set -euo pipefail
apk=${1:?APK path required}
package=${APP_PACKAGE:-com.drfxai.maximusvpn.debug}
adb install -r "$apk"
if [[ -n "${2:-}" ]]; then
  adb install -r "$2"
  adb shell am instrument -w -r "$package.test/androidx.test.runner.AndroidJUnitRunner"
fi
adb logcat -c
adb shell am force-stop "$package"
adb shell am start -W -n "$package/com.example.MainActivity" | tee /tmp/maximus-launch.txt
if grep -Eq 'Error:|Exception|Status: timeout' /tmp/maximus-launch.txt; then exit 1; fi
sleep 8
adb shell pidof "$package"
adb logcat -d -b crash > /tmp/maximus-crash.txt
if grep -Fq "$package" /tmp/maximus-crash.txt; then cat /tmp/maximus-crash.txt; exit 1; fi

# The engine programs must be installed executable and run on Android's own linker.
if [[ -z "${2:-}" ]] && adb root >/dev/null 2>&1; then
  adb wait-for-device
  lib_dir=$(adb shell pm dump "$package" | tr -d '\r' | sed -n 's/^ *legacyNativeLibraryDir=//p' | head -n 1)
  abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
  engine="$lib_dir/${abi%%-*}"
  [[ "$abi" == x86_64 ]] && engine="$lib_dir/x86_64"
  [[ "$abi" == arm64-v8a ]] && engine="$lib_dir/arm64"
  adb shell ls -l "$engine/" | tee /tmp/maximus-engines.txt
  # A full APK carries Mihomo; a standard APK leaves it to be downloaded (checked below through the linker).
  if adb shell test -f "$engine/libmihomo.so"; then
    adb shell "$engine/libmihomo.so" -v | tee -a /tmp/maximus-engines.txt
    grep -q "Mihomo" /tmp/maximus-engines.txt
  fi
fi

# Downloaded engines run from app data, where Android 10+ refuses exec; the app starts them through the system
# linker instead (EngineExec). Prove a downloaded Go engine (the release asset, unpacked) runs that way here.
if [[ -n "${MAXIMUS_DOWNLOADED_MIHOMO:-}" ]]; then
  test -s "$MAXIMUS_DOWNLOADED_MIHOMO"
  gzip -dc "$MAXIMUS_DOWNLOADED_MIHOMO" > /tmp/maximus-dl-mihomo
  adb push /tmp/maximus-dl-mihomo /data/local/tmp/maximus-dl-mihomo
  adb shell chmod 0500 /data/local/tmp/maximus-dl-mihomo
  linker=/system/bin/linker64
  adb shell "$linker" /data/local/tmp/maximus-dl-mihomo -v | tee /tmp/maximus-dl-engine.txt
  grep -q "Mihomo" /tmp/maximus-dl-engine.txt
  adb shell rm -f /data/local/tmp/maximus-dl-mihomo
fi

# Exercise the two LAB executables on Android's linker, including their production config schema.
if [[ -n "${engine:-}" ]]; then
  adb shell "$engine/libaether.so" --version | tee /tmp/maximus-aether-version.txt
  grep -qi 'aether' /tmp/maximus-aether-version.txt
  adb shell "$engine/libserverless.so" version | tee /tmp/maximus-serverless-version.txt
  grep -qi 'Xray' /tmp/maximus-serverless-version.txt
  for variant in fragA fragB oob; do
    fixture="app/build/serverless-fixtures/$variant.json"
    test -s "$fixture"
    remote="/data/local/tmp/maximus-$variant.json"
    adb push "$fixture" "$remote"
    adb shell "$engine/libserverless.so" run -test -c "$remote"
    adb shell rm -f "$remote"
  done
fi

if [[ -n "${engine:-}" ]]; then
  python3 - "$engine/libaether.so" <<'PY'
import json, subprocess, sys
commands = json.load(open("app/build/aether-options.json"))
for name, args in commands.items():
    result = subprocess.run(["adb", "shell", "MAXIMUS_VALIDATE_OPTIONS=1", sys.argv[1], *args],
                            check=True, capture_output=True, text=True)
    assert "MAXIMUS_AETHER_OPTIONS_OK" in result.stdout, name
    print("PASS Android Aether TLS profile", name)
PY
fi
