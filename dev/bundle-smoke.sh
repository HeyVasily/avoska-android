#!/usr/bin/env bash
# The release App Bundle on a device, as Play would deliver it: bundletool generates the APKs for
# the connected device from the minified release bundle, installs them, and the app must start
# Syncthing without a crash and, on 16 KB pages, without page size compatibility mode. Installing
# the same APKs again over the app's data must keep Syncthing's identity.
#
# Usage: bash dev/bundle-smoke.sh             builds the bundle, then runs on an emulator from
#                                             android-broker (E2E_API, default 36)
#        bash dev/bundle-smoke.sh --device    runs the built bundle on the connected device
#                                             (ANDROID_SERIAL); CI uses this
# Results: .build/bundle-smoke/ (logcat, crash log).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/bundle-smoke"
PKG=app.avoska
AAB="$ROOT/app/build/outputs/bundle/release/app-release.aab"

if [ "${1:-}" != --device ]; then
  command -v android-broker >/dev/null || { printf 'android-broker is required; in CI use --device\n' >&2; exit 1; }
  cd "$ROOT"
  ./gradlew --console=plain -q --dependency-verification strict bundleRelease
  exec android-broker run --device phone --api "${E2E_API:-36}" --wait 900 -- bash "$ROOT/dev/bundle-smoke.sh" --device
fi

[ -f "$AAB" ] || { printf 'missing %s: run bundleRelease first\n' "$AAB" >&2; exit 1; }
rm -rf "$OUT"
mkdir -p "$OUT/tmp"
status=0
fail() { printf '::error::%s\n' "$*"; status=1; }
die() { fail "$*"; exit 1; }
save_logs() {
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  adb logcat -d -b crash > "$OUT/crash.txt" 2>/dev/null || true
}
trap save_logs EXIT

bundletool="$(bash "$ROOT/dev/pinned-tool.sh" bundletool)" || die "bundletool is not available"
adb wait-for-device
printf 'device: %s, page size %s\n' "$(adb shell getprop ro.build.fingerprint | tr -d '\r')" \
  "$(adb shell getconf PAGE_SIZE | tr -d '\r')"

# A throwaway key outside the repository, as for any locally signed release build.
key="$(mktemp -d)"
keytool -genkeypair -noprompt -keystore "$key/smoke.p12" -storetype PKCS12 -storepass smoke-key \
  -alias smoke -dname CN=smoke -keyalg RSA -keysize 2048 -validity 1 >/dev/null 2>&1 &&
  java -jar "$bundletool" build-apks --bundle="$AAB" --output="$OUT/app.apks" \
    --ks="$key/smoke.p12" --ks-pass=pass:smoke-key --ks-key-alias=smoke --key-pass=pass:smoke-key >/dev/null ||
  { rm -rf -- "$key"; die "bundletool could not build the APK set"; }
rm -rf -- "$key"

app_pid() { adb shell pidof "$PKG" | tr -d '\r' || true; }

# wait_state <seconds> <what> <command...>: runs the command once a second until it succeeds. The
# command bounds each adb call by the time left (adb_left); the last output is kept for the error.
WAIT_DEADLINE=0
wait_state() {
  local seconds=$1 what=$2
  WAIT_DEADLINE=$((SECONDS + $1))
  shift 2
  until "$@" >"$OUT/wait-last.txt" 2>&1; do
    [ "$SECONDS" -lt "$WAIT_DEADLINE" ] ||
      { printf 'timed out after %ss: %s; last observation: %s\n' "$seconds" "$what" "$(cat "$OUT/wait-last.txt")" >&2; return 1; }
    sleep 1
  done
}
# adb_left <args...>: adb, bounded by the time left in the current wait (at least 1 s).
adb_left() {
  local left=$((WAIT_DEADLINE - SECONDS))
  timeout -k 2 $((left < 1 ? 1 : left)) adb "$@"
}
# rest_health <port>: Syncthing's REST API on the device's loopback port answers its health check:
# 0 healthy, 1 no such answer (nothing listens, or another server), 2 the request could not be made.
rest_health() {
  local out
  out="$(adb_left shell "printf 'GET /rest/noauth/health HTTP/1.0\r\nHost: 127.0.0.1:$1\r\n\r\n' | nc -w 5 127.0.0.1 $1; echo; echo AVOSKA-NC-DONE" 2>&1)" ||
    { printf 'health check on port %s failed: %s\n' "$1" "$out"; return 2; }
  out=${out//$'\r'/}
  [[ "$out" == *AVOSKA-NC-DONE ]] || { printf 'health check on port %s: %s\n' "$1" "$out"; return 2; }
  [[ "$out" == "HTTP/1."?" 200 "* && "$out" =~ \"status\":\ *\"OK\" ]] || { printf 'port %s: %s\n' "$1" "${out:0:200}"; return 1; }
}
# syncthing_ready <uid>: a loopback port of the app's uid answers Syncthing's REST health check;
# REST_PORT holds it. Startup briefly binds other loopback sockets, which do not answer it.
REST_PORT=
syncthing_ready() {
  local net hex port
  net="$(adb_left shell cat /proc/net/tcp 2>&1)" || { printf '%s\n' "$net"; return 2; }
  for hex in $(awk -v uid="$1" '$4 == "0A" && $8 == uid && $2 ~ /^0100007F:/ { sub(/^0100007F:/, "", $2); print $2 }' <<<"${net//$'\r'/}"); do
    port=$((16#$hex))
    if rest_health "$port"; then
      REST_PORT=$port
      return 0
    fi
  done
  printf 'no REST health answer from a loopback port of uid %s\n' "$1"
  return 1
}
# syncthing_closed: the REST API found by syncthing_ready no longer answers.
syncthing_closed() {
  local rc=0
  rest_health "$REST_PORT" || rc=$?
  [ "$rc" = 1 ]
}

# start_app: starts the app from scratch, waits until Syncthing's REST API answers and, after Home,
# no longer answers, and prints the device ID that process logged. The release build has no state
# probe, and logd's live readers can skip log lines, so the waits ask the REST API and the log is
# read whole after the fact.
start_app() {
  local pid uid log
  uid="$(adb shell pm list packages -U "$PKG" | tr -d '\r' | sed -n "s/^package:$PKG uid:\([0-9]*\)$/\1/p")"
  [ -n "$uid" ] || { printf 'no uid for %s\n' "$PKG" >&2; return 1; }
  adb shell am force-stop "$PKG" || return 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || return 1
  pid="$(app_pid)"
  [ -n "$pid" ] || { printf 'the app did not start\n' >&2; return 1; }
  wait_state 180 "Syncthing's REST API answers in pid $pid" syncthing_ready "$uid" || return 1
  adb shell input keyevent KEYCODE_HOME || return 1
  wait_state 60 "Home closes Syncthing's REST API (port $REST_PORT) in pid $pid" syncthing_closed || return 1
  [ "$(app_pid)" = "$pid" ] || { printf 'the app process changed from pid %s\n' "$pid" >&2; return 1; }
  log="$(adb logcat -d --pid="$pid" -v brief)" || return 1
  sed -n 's/.*Syncthing started: device \([A-Z0-9-]*\).*/\1/p' <<<"${log//$'\r'/}" | tail -n 1 | grep . ||
    { printf 'no "Syncthing started" in the log of pid %s\n' "$pid" >&2; return 1; }
}

adb uninstall "$PKG" >/dev/null 2>&1 || true
adb uninstall "$PKG.test" >/dev/null 2>&1 || true
adb logcat -b crash -c || true
# The crash check covers the crash buffer from this marker on (dev/crash-coverage.py).
crash_marker="crash-interval-$(date +%s)-$$-$RANDOM"
python3 -I "$ROOT/dev/crash-coverage.py" mark "$crash_marker" || die "could not mark the crash buffer"
java -Djava.io.tmpdir="$OUT/tmp" -jar "$bundletool" install-apks --apks="$OUT/app.apks" --adb="$(command -v adb)" ||
  die "bundletool could not install the APK set"
printf 'installed: %s\n' "$(adb shell pm path "$PKG" | tr -d '\r' | tr '\n' ' ')"
first="$(start_app)" || die "the release app did not start Syncthing"
printf 'release app: Syncthing started as %s\n' "$first"
bash "$ROOT/dev/page-size-compat.sh" check "$PKG" || fail "the release app runs in page size compatibility mode"

# The same APKs again, over the app's data.
java -Djava.io.tmpdir="$OUT/tmp" -jar "$bundletool" install-apks --apks="$OUT/app.apks" --adb="$(command -v adb)" ||
  die "bundletool could not reinstall the APK set"
second="$(start_app)" || die "the reinstalled release app did not start Syncthing"
printf 'after reinstalling: Syncthing started as %s\n' "$second"
[ "$second" = "$first" ] || fail "reinstalling changed the device ID from $first to $second"
adb shell am force-stop "$PKG" || true

adb logcat -d -b crash -v epoch >"$OUT/crash.txt" || die "could not read the crash log"
rc=0
python3 -I "$ROOT/dev/crash-coverage.py" check "$OUT/crash.txt" "$crash_marker" "$PKG" || rc=$?
case $rc in
  0) ;;
  1) fail "the release app crashed" ;;
  *) fail "no crash coverage: the crash log lost its interval marker" ;;
esac
adb uninstall "$PKG" >/dev/null || true
exit "$status"
