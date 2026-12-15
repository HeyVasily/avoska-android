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
# device_sh, log_source and wait_until (dev/device-wait.sh); wait_until sets WAIT_DEADLINE.
# shellcheck source=dev/device-wait.sh
source "$ROOT/dev/device-wait.sh"
save_logs() { #@diagnostics
  log_source
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  adb logcat -d -b crash -v epoch > "$OUT/crash.txt" 2>/dev/null || true
}
trap save_logs EXIT

bundletool="$(bash "$ROOT/dev/pinned-tool.sh" bundletool)" || die "bundletool is not available"
adb wait-for-device
fingerprint="$(device_read 'getprop ro.build.fingerprint')" || die "could not read the device fingerprint"
page="$(device_read 'getconf PAGE_SIZE')" || die "could not read the page size"
[[ "$page" =~ ^[1-9][0-9]*$ ]] || die "invalid page size: $page"
printf 'device: %s, page size %s\n' "$fingerprint" "$page"

# A throwaway key outside the repository, as for any locally signed release build.
key="$(mktemp -d)"
keytool -genkeypair -noprompt -keystore "$key/smoke.p12" -storetype PKCS12 -storepass smoke-key \
  -alias smoke -dname CN=smoke -keyalg RSA -keysize 2048 -validity 1 >/dev/null 2>&1 &&
  java -jar "$bundletool" build-apks --bundle="$AAB" --output="$OUT/app.apks" \
    --ks="$key/smoke.p12" --ks-pass=pass:smoke-key --ks-key-alias=smoke --key-pass=pass:smoke-key >/dev/null ||
  { rm -rf -- "$key"; die "bundletool could not build the APK set"; }
rm -rf -- "$key"

# loopback_listeners <uid>: the LISTEN entries ("0100007F:PORT", hex) of the uid on 127.0.0.1, from
# a complete read of /proc/net/tcp; fails, printing why, when the table cannot be read or parsed.
loopback_listeners() {
  device_sh "cat /proc/net/tcp" || { printf '%s\n' "$DEVICE_OUT"; return 2; }
  [ "$DEVICE_RC" = 0 ] || { printf 'reading /proc/net/tcp exited %s: %s\n' "$DEVICE_RC" "$DEVICE_OUT"; return 2; }
  awk -v uid="$1" '
    NR == 1 { if ($1 != "sl" || $2 != "local_address") exit 3; next }
    NF < 10 || $2 !~ /^[0-9A-F]{8}:[0-9A-F]{4}$/ || $3 !~ /^[0-9A-F]{8}:[0-9A-F]{4}$/ ||
        $4 !~ /^[0-9A-F]{2}$/ || $8 !~ /^[0-9]+$/ { exit 3 }
    $4 == "0A" && $8 == uid && $2 ~ /^0100007F:/ { print $2 }
    END { if (NR == 0) exit 3 }
  ' <<<"$DEVICE_OUT" || { printf 'unexpected /proc/net/tcp: %s\n' "${DEVICE_OUT:0:300}"; return 2; }
}
# rest_health <port>: Syncthing's REST API on the device's loopback port answers its health check
# within 5 s (the device's timeout bounds the whole request; nc -w bounds only the connection).
# Prints the device ID from the answer's X-Syncthing-Id header, or what is wrong with the answer.
rest_health() {
  if ! device_sh "printf 'GET /rest/noauth/health HTTP/1.0\r\nHost: 127.0.0.1:$1\r\n\r\n' | timeout 5 nc -w 3 127.0.0.1 $1" ||
    [ "$DEVICE_RC" != 0 ]; then
    printf 'port %s, status %s: %s\n' "$1" "${DEVICE_RC:-unknown}" "${DEVICE_OUT:0:300}"
    return 2
  fi
  printf '%s' "$DEVICE_RAW" | python3 -I -c '
import json, re, sys

try:
    headers, body = sys.stdin.buffer.read().split(b"\r\n\r\n", 1)
    status, *fields = headers.split(b"\r\n")
    match = re.fullmatch(rb"HTTP/1\.[01] ([1-5][0-9]{2}) .+", status)
    if not match:
        raise ValueError("invalid HTTP status line")
    lengths = []
    device = None
    for field in fields:
        name, value = field.split(b":", 1)
        if name.lower() == b"x-syncthing-id":
            device = value.strip().decode("ascii", "replace")
        if name.lower() == b"content-length":
            lengths.append(value.strip())
        if name.lower() == b"transfer-encoding":
            raise ValueError("unexpected HTTP transfer encoding")
    if lengths and (len(lengths) != 1 or not lengths[0].isdigit() or int(lengths[0]) != len(body)):
        raise ValueError("HTTP body does not match Content-Length")
    if match[1] != b"200":
        sys.exit(1)
    health = json.loads(body)
    if not isinstance(health, dict) or not isinstance(health.get("status"), str):
        raise ValueError("invalid health response")
    if health["status"] != "OK":
        sys.exit(1)
    if not re.fullmatch("[A-Z2-7]{7}(-[A-Z2-7]{7}){7}", device or ""):
        raise ValueError(f"no device ID in the response: {device}")
    print(device)
except ValueError as e:
    print(f"incomplete or invalid health response: {e}")
    sys.exit(2)
'
}
# syncthing_ready <uid>: a loopback listener of the app's uid answers Syncthing's REST health check;
# REST_LISTENER holds its entry and REST_DEVICE the device ID it answered with. Startup briefly binds
# other loopback sockets, which do not answer.
REST_LISTENER=
REST_DEVICE=
syncthing_ready() {
  local listeners entry answer rc unknown=0
  listeners="$(loopback_listeners "$1")" || { printf '%s\n' "$listeners"; return 2; }
  for entry in $listeners; do
    rc=0
    answer="$(rest_health "$((16#${entry#*:}))")" || rc=$?
    if [ "$rc" = 0 ]; then
      REST_LISTENER=$entry
      REST_DEVICE=$answer
      return 0
    fi
    printf '%s\n' "$answer"
    if [ "$rc" != 1 ]; then unknown=1; fi
  done
  printf 'no REST health answer from the loopback listeners of uid %s: %s\n' "$1" "${listeners:-none}"
  return "$((1 + unknown))"
}
# syncthing_closed <uid>: the listener found by syncthing_ready is gone from a complete socket table.
# A table that cannot be read is unknown, never closed.
syncthing_closed() {
  local listeners
  listeners="$(loopback_listeners "$1")" || { printf '%s\n' "$listeners"; return 2; }
  if grep -qxF "$REST_LISTENER" <<<"$listeners"; then
    printf 'uid %s still listens on %s\n' "$1" "$REST_LISTENER"
    return 1
  fi
}

# start_app: starts the app from scratch, waits until Syncthing's REST API answers and, after Home,
# its listener is gone, and prints the device ID the REST API answered with. The release build has no
# state probe, and Android can lose any log line, so this asks only the REST API and the socket table.
start_app() {
  local pid uid packages prefix="package:$PKG uid:"
  packages="$(device_read "pm list packages -U $PKG")" || return 1
  uid=${packages#"$prefix"}
  [[ "$packages" == "$prefix"* && "$uid" =~ ^[0-9]+$ ]] ||
    { printf 'no uid for %s\n' "$PKG" >&2; return 1; }
  adb shell am force-stop "$PKG" || return 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || return 1
  pid="$(app_pid)" || { printf 'could not observe the app process\n' >&2; return 1; }
  wait_until 180 "Syncthing's REST API answers in pid $pid" syncthing_ready "$uid" || return 1
  adb shell input keyevent KEYCODE_HOME || return 1
  wait_until 60 "Home closes Syncthing's REST listener ($REST_LISTENER) in pid $pid" syncthing_closed "$uid" || return 1
  [ "$(app_pid)" = "$pid" ] || { printf 'the app process changed from pid %s\n' "$pid" >&2; return 1; }
  printf '%s\n' "$REST_DEVICE"
}

adb uninstall "$PKG" >/dev/null 2>&1 || true
adb uninstall "$PKG.test" >/dev/null 2>&1 || true
adb logcat -b crash -c || true
# The crash check covers the crash buffer from this marker on (dev/crash-coverage.py).
crash_marker="crash-interval-$(date +%s)-$$-$RANDOM"
python3 -I "$ROOT/dev/crash-coverage.py" mark "$crash_marker" || die "could not mark the crash buffer"
java -Djava.io.tmpdir="$OUT/tmp" -jar "$bundletool" install-apks --apks="$OUT/app.apks" --adb="$(command -v adb)" ||
  die "bundletool could not install the APK set"
paths="$(device_read "pm path $PKG")" || die "could not read the installed APK paths"
printf 'installed: %s\n' "${paths//$'\n'/ }"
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

read_crash_log() { #@after
  log_source
  adb logcat -d -b crash -v epoch >"$OUT/crash.txt"
}
read_crash_log || die "could not read the crash log"
rc=0
python3 -I "$ROOT/dev/crash-coverage.py" check "$OUT/crash.txt" "$crash_marker" "$PKG" || rc=$?
case $rc in
  0) ;;
  1) fail "the release app crashed" ;;
  *) fail "no crash coverage: the crash log lost its interval marker" ;;
esac
adb uninstall "$PKG" >/dev/null || true
exit "$status"
