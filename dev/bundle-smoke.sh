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

# wait_state <seconds> <what> <command...>: runs the command once a second until it succeeds.
wait_state() {
  local seconds=$1 what=$2 deadline=$((SECONDS + $1))
  shift 2
  until "$@"; do
    [ "$SECONDS" -lt "$deadline" ] || { printf 'timed out after %ss: %s\n' "$seconds" "$what" >&2; return 1; }
    sleep 1
  done
}
# app_listens <uid>: a listening TCP socket of the app's uid, that is, Syncthing's listeners or its
# REST API run in the app. /proc/net is read whole.
app_listens() {
  local net
  net="$(adb shell cat /proc/net/tcp /proc/net/tcp6)" || return 2
  awk -v uid="$1" '$4 == "0A" && $8 == uid {found = 1} END {exit !found}' <<<"${net//$'\r'/}"
}
# app_quiet <uid>: the app has no listening TCP socket; unknown when /proc/net cannot be read.
app_quiet() {
  local rc=0
  app_listens "$1" || rc=$?
  [ "$rc" = 1 ]
}

# start_app: starts the app from scratch, waits until Syncthing listens and, after Home, has closed
# its sockets, and prints the device ID that process logged. The release build has no state probe,
# and logd's live readers can skip log lines, so the waits watch the sockets and the log is read
# whole after the fact.
start_app() {
  local pid uid log
  uid="$(adb shell pm list packages -U "$PKG" | tr -d '\r' | sed -n "s/^package:$PKG uid:\([0-9]*\)$/\1/p")"
  [ -n "$uid" ] || { printf 'no uid for %s\n' "$PKG" >&2; return 1; }
  adb shell am force-stop "$PKG" || return 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || return 1
  pid="$(app_pid)"
  [ -n "$pid" ] || { printf 'the app did not start\n' >&2; return 1; }
  wait_state 180 "Syncthing listens in pid $pid" app_listens "$uid" || return 1
  adb shell input keyevent KEYCODE_HOME || return 1
  wait_state 60 "Home stops Syncthing in pid $pid" app_quiet "$uid" || return 1
  [ "$(app_pid)" = "$pid" ] || { printf 'the app process changed from pid %s\n' "$pid" >&2; return 1; }
  log="$(adb logcat -d --pid="$pid" -v brief)" || return 1
  sed -n 's/.*Syncthing started: device \([A-Z0-9-]*\).*/\1/p' <<<"${log//$'\r'/}" | tail -n 1 | grep . ||
    { printf 'no "Syncthing started" in the log of pid %s\n' "$pid" >&2; return 1; }
}

adb uninstall "$PKG" >/dev/null 2>&1 || true
adb uninstall "$PKG.test" >/dev/null 2>&1 || true
adb logcat -b crash -c || true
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

crash="$(adb logcat -d -b crash)" || die "could not read the crash log"
if grep -qF "$PKG" <<<"$crash"; then
  printf '%s\n' "$crash"
  fail "the release app crashed"
fi
adb uninstall "$PKG" >/dev/null || true
exit "$status"
