#!/usr/bin/env bash
# Runs scripts/capture-connection-workspaces.py on the emulator started by android-emulator-runner, separating
# emulator/adb infrastructure failures from UI failures:
#   - waits for adb + sys.boot_completed before installing, and retries the install (bounded);
#   - a UI failure (exit 1) gets one more walk from a cleared app, exactly as before, so a regression fails twice;
#   - an infrastructure failure (exit 75: adb lost the emulator and could not get it back) restarts the emulator
#     if its process is gone, reinstalls, and walks again. At most MAX_ATTEMPTS walks in total.
set -uo pipefail

APK=app/build/outputs/apk/debug/app-debug.apk
OUT=app/build/workspace-captures
AVD=${AVD_NAME:-test}
MAX_ATTEMPTS=3
EXIT_INFRA=75
mkdir -p "$OUT"

log() { echo "$(date -u +%H:%M:%S) [ci] $*"; }

device_ready() {
  [ "$(timeout 15 adb get-state 2>/dev/null)" = device ] &&
    [ "$(timeout 20 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] &&
    timeout 20 adb shell pm path android >/dev/null 2>&1
}

wait_ready() {  # $1 = seconds
  local deadline=$(( $(date +%s) + $1 ))
  timeout 60 adb wait-for-device >/dev/null 2>&1 || true
  while [ "$(date +%s)" -lt "$deadline" ]; do
    device_ready && return 0
    sleep 3
  done
  return 1
}

recover_adb() {
  timeout 20 adb reconnect offline >/dev/null 2>&1 || true
  wait_ready 60 && return 0
  log "adb still not ready; restarting the adb server"
  adb kill-server >/dev/null 2>&1 || true
  adb start-server >/dev/null 2>&1 || true
  wait_ready 120
}

emulator_alive() { pgrep -f 'qemu-system|emulator.*-avd' >/dev/null 2>&1; }

restart_emulator() {
  log "emulator process gone; starting AVD '$AVD' again"
  adb kill-server >/dev/null 2>&1 || true
  nohup "$ANDROID_HOME/emulator/emulator" -avd "$AVD" -no-window -gpu swiftshader_indirect -no-snapshot -noaudio \
    -no-boot-anim -camera-back none -camera-front none -feature -Vulkan > "$OUT/emulator-restart.log" 2>&1 &
  adb start-server >/dev/null 2>&1 || true
  wait_ready 420 || return 1
  for key in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$key" 0 >/dev/null 2>&1 || true
  done
  adb shell input keyevent 82 >/dev/null 2>&1 || true
}

ensure_device() {
  wait_ready 180 && return 0
  if emulator_alive; then
    log "emulator running but adb not ready; recovering adb"
    recover_adb && return 0
  fi
  restart_emulator
}

install_app() {
  local i
  for i in 1 2 3; do
    timeout 240 adb install -r "$APK" && return 0
    log "install attempt $i failed"
    recover_adb || ensure_device || true
    sleep 5
  done
  return 1
}

start_logcat() {
  pkill -f 'adb logcat -v threadtime' >/dev/null 2>&1 || true
  (nohup adb logcat -v threadtime >> "$OUT/logcat.txt" 2>&1 &)
}

ui_failures=0
for attempt in $(seq 1 "$MAX_ATTEMPTS"); do
  log "walk attempt $attempt/$MAX_ATTEMPTS"
  if ! ensure_device; then
    log "emulator could not be brought up"; rc=$EXIT_INFRA
  elif ! install_app; then
    log "app could not be installed"; rc=$EXIT_INFRA
  else
    start_logcat
    python3 scripts/capture-connection-workspaces.py
    rc=$?
  fi
  [ "$rc" -eq 0 ] && { log "PASS on attempt $attempt"; exit 0; }
  for f in failure.png failure.xml; do
    [ -f "$OUT/$f" ] && mv "$OUT/$f" "$OUT/${f%.*}-attempt$attempt.${f##*.}"
  done
  if [ "$rc" -eq "$EXIT_INFRA" ]; then
    echo "::warning title=Connection workspace capture::attempt $attempt hit an emulator/adb infrastructure failure; retrying"
  else
    ui_failures=$((ui_failures + 1))
    echo "::warning title=Connection workspace capture::attempt $attempt failed the UI walk (exit $rc)"
    # A UI check that fails twice is a real failure: never mask it with a third walk.
    [ "$ui_failures" -ge 2 ] && break
  fi
done

free -m
sudo dmesg | grep -iE 'oom|killed process|qemu|segfault|kvm' | tail -20 || true
tail -80 "$OUT/logcat.txt" 2>/dev/null || true
echo "::error title=Connection workspace capture::failed after $attempt attempt(s), $ui_failures UI failure(s)"
exit 1
