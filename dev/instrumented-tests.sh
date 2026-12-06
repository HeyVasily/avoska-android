#!/usr/bin/env bash
# Instrumented tests (app/src/androidTest) on an emulator: installs the debug app and its test
# APK fresh, runs them with am instrument, and fails on a failed test or an app crash. Then cold
# starts that end in a kill or a clean stop, a database check after them, a Go panic whose trace
# the next start must write to logcat, and a Sync job in the background under device conditions.
# Not
# Gradle's connectedDebugAndroidTest: that downloads the Unified Test Platform at test time,
# outside gradle/verification-metadata.xml.
#
# Usage: bash dev/instrumented-tests.sh             builds, then runs on an emulator from
#                                                   android-broker (E2E_API, default 36)
#        bash dev/instrumented-tests.sh --device    runs the built APKs on the connected device
#                                                   (ANDROID_SERIAL); CI uses this
# Env: EXPECT_PAGE_SIZE  fail unless the device's page size is this (4096 or 16384).
# Results: .build/instrumented/ (am instrument output, package dump, logcat).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/instrumented"
PKG=app.avoska
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

if [ "${1:-}" != --device ]; then
  command -v android-broker >/dev/null || { printf 'android-broker is required; in CI use --device\n' >&2; exit 1; }
  cd "$ROOT"
  ./gradlew --console=plain -q --dependency-verification strict assembleDebug assembleDebugAndroidTest
  exec android-broker run --device phone --api "${E2E_API:-36}" --wait 900 -- bash "$ROOT/dev/instrumented-tests.sh" --device
fi

for f in "$APK" "$TEST_APK"; do
  [ -f "$f" ] || { printf 'missing %s: run assembleDebug assembleDebugAndroidTest first\n' "$f" >&2; exit 1; }
done
rm -rf "$OUT"
mkdir -p "$OUT"
status=0
fail() { printf '::error::%s\n' "$*"; status=1; }
die() { fail "$*"; exit 1; }
# The device log and crash log are kept whatever happens, also when an adb command ends the
# script early. crash.txt appears only after a complete read, so the trap reads it again
# unless the crash check below saved it.
read_crash_log() {
  adb logcat -d -b crash > "$OUT/crash.txt.part" && mv -f "$OUT/crash.txt.part" "$OUT/crash.txt"
}
save_logs() {
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  [ -f "$OUT/crash.txt" ] || read_crash_log 2>/dev/null || true
}
trap save_logs EXIT

adb wait-for-device
for _ in $(seq 300); do
  [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break
  sleep 1
done
page="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
printf 'device: %s, %s, page size %s\n' "$(adb shell getprop ro.build.fingerprint | tr -d '\r')" "$abi" "$page"
expected="${EXPECT_PAGE_SIZE:-$page}"
[ "$page" = "$expected" ] || fail "page size is $page, expected $expected"

# Byte range of the bridge library inside the APK, start:end: the test checks that an executable
# mapping of base.apk lies in it, so the library runs from the APK in place.
range="$(python3 -I - "$APK" "lib/$abi/libgojni.so" <<'PY'
import struct, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z, open(sys.argv[1], "rb") as f:
    info = z.getinfo(sys.argv[2])
    f.seek(info.header_offset)
    name_len, extra_len = struct.unpack("<HH", f.read(30)[26:30])
    start = info.header_offset + 30 + name_len + extra_len
    print(f"{start}:{start + info.compress_size}")
PY
)" || die "no lib/$abi/libgojni.so in $APK"

# A fresh install: the tests check the first launch, not an upgrade.
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb uninstall "$PKG.test" >/dev/null 2>&1 || true
packages="$(adb shell pm list packages)" || die "could not list the installed packages"
if grep -qxF -e "package:$PKG" -e "package:$PKG.test" <<<"${packages//$'\r'/}"; then
  die "$PKG or $PKG.test is still installed"
fi
adb install -t "$APK" >/dev/null || die "could not install $APK"
adb install -t "$TEST_APK" >/dev/null || die "could not install $TEST_APK"
adb logcat -c || true
RUNNER="$PKG.test/androidx.test.runner.AndroidJUnitRunner"
# Classes that dev/instrumented-tests.sh runs on their own, later.
SEPARATE=app.avoska.engine.EngineDatabaseTest,app.avoska.engine.GoCrashTest,app.avoska.transfer.BackgroundSyncTest
start=$(date +%s)
adb shell am instrument -w -e pageSize "$expected" -e gojniRange "$range" -e notClass "$SEPARATE" \
  "$RUNNER" | tr -d '\r' | tee "$OUT/instrument.txt"
printf 'instrumented tests: %ds\n' "$(( $(date +%s) - start ))"
grep -qE '^OK \([1-9][0-9]* tests?\)$' "$OUT/instrument.txt" || fail "instrumented tests failed (see above)"

# check_crashes <when>: fails on an app crash in the crash log, then clears it for the next step.
check_crashes() {
  if read_crash_log; then
    if grep -qF "$PKG" "$OUT/crash.txt"; then
      cat "$OUT/crash.txt"
      fail "the app crashed $1"
    fi
    cp "$OUT/crash.txt" "$OUT/crash-$2.txt"
    adb logcat -b crash -c || fail "could not clear the crash log"
  else
    fail "could not read the crash log"
  fi
}
check_crashes "in the instrumented tests" tests

# app_pid: the pid of the app's main process, empty when it is not running.
app_pid() { adb shell pidof "$PKG" | tr -d '\r' || true; }

# wait_log <pid> <seconds> <regex>: prints the first log line of the process whose message
# matches, from the start of its log; fails when none appears in time.
wait_log() {
  local line
  line="$(timeout "$2" adb logcat --pid="$1" -v brief -e "$3" -m 1 2>/dev/null | tr -d '\r')" || true
  grep -E -m1 -e "$3" <<<"$line"
}

# cold_start <kill|stop>: starts the app from scratch and waits until Syncthing has started in it.
# kill: force-stops the app with Syncthing running. stop: Home first, which stops Syncthing
# cleanly, then force-stop. Prints the device ID Syncthing started with.
cold_start() {
  local pid line
  adb shell am force-stop "$PKG" || return 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || return 1
  pid="$(app_pid)"
  [ -n "$pid" ] || { printf 'the app did not start\n' >&2; return 1; }
  line="$(wait_log "$pid" 180 'Syncthing started: device ')" ||
    { printf 'no "Syncthing started" from pid %s\n' "$pid" >&2; return 1; }
  if [ "$1" = stop ]; then
    adb shell input keyevent KEYCODE_HOME || return 1
    wait_log "$pid" 60 'Syncthing stopped in ' >/dev/null ||
      { printf 'Home did not stop Syncthing in pid %s\n' "$pid" >&2; return 1; }
  fi
  adb shell am force-stop "$PKG" || return 1
  sed -n 's/.*Syncthing started: device \([A-Z0-9-]*\).*/\1/p' <<<"$line"
}

# Cold starts, alternating kills and clean stops, the last one a kill; the same identity each time.
device_id=
for round in kill stop kill stop kill; do
  if id="$(cold_start "$round")" && [ -n "$id" ]; then
    printf 'cold start, then %s: Syncthing started as %s\n' "$round" "$id"
    [ -z "$device_id" ] || [ "$id" = "$device_id" ] || fail "device ID changed from $device_id to $id"
    device_id="${device_id:-$id}"
  else
    fail "cold start ending in $round failed"
    break
  fi
done
check_crashes "during the cold starts" cold-starts

# The database after the kills, then after a clean stop.
if [ -n "$device_id" ]; then
  adb shell am instrument -w -e class app.avoska.engine.EngineDatabaseTest -e deviceId "$device_id" \
    "$RUNNER" | tr -d '\r' | tee "$OUT/instrument-database.txt"
  grep -qxF 'OK (1 test)' "$OUT/instrument-database.txt" || fail "the database test failed (see above)"
  check_crashes "in the database test" database
fi

# A Go panic ends the process; the next start writes its trace to logcat.
adb shell am instrument -w -e class app.avoska.engine.GoCrashTest "$RUNNER" | tr -d '\r' >"$OUT/instrument-go-crash.txt" || true
cat "$OUT/instrument-go-crash.txt"
if grep -qxF 'OK (1 test)' "$OUT/instrument-go-crash.txt"; then
  fail "the Go panic did not end the process"
else
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || fail "could not start the app after the Go panic"
  pid="$(app_pid)"
  if [ -n "$pid" ] && line="$(wait_log "$pid" 60 'panic: PanicForTest: instrumented crash marker')" &&
    grep -qF AvoskaGoCrash <<<"$line"; then
    printf '%s\n' "$line"
    printf 'the next start wrote the Go panic to logcat\n'
  else
    fail "the next start did not write the Go panic to logcat"
  fi
  adb shell am force-stop "$PKG" || true
fi
# The panic may leave an entry; it is expected, so the log is only kept.
read_crash_log && cp "$OUT/crash.txt" "$OUT/crash-go-panic.txt" && adb logcat -b crash -c || true

# wait_until <seconds> <what> <command...>: runs the command once a second until it succeeds.
wait_until() {
  local seconds=$1 what=$2 deadline=$((SECONDS + $1))
  shift 2
  until "$@"; do
    [ "$SECONDS" -lt "$deadline" ] || { printf 'timed out after %ss: %s\n' "$seconds" "$what" >&2; return 1; }
    sleep 1
  done
}
app_running() { [ -n "$(app_pid)" ]; }
job_state() { adb shell cmd jobscheduler get-job-state "$PKG" "$SYNC_JOB" 2>/dev/null | tr -d '\r' | sed -n 1p; }
job_active() { [ "$(job_state)" = active ]; }
job_ended() { [ "$(job_state)" != active ]; }
# The observers below read a command's output whole before grep -q, so an early exit of grep
# cannot fail the pipeline.
# notification <id>: the app shows this notification.
notification() {
  local out
  out="$(adb shell dumpsys notification --noredact)" || return 1
  grep -qE "pkg=$PKG user=[^ ]+ id=$1( |$)" <<<"${out//$'\r'/}"
}
running_in() { [ "$(app_pid)" = "$1" ] && job_active; }
restarted_from() {
  local pid
  pid="$(app_pid)"
  [ -n "$pid" ] && [ "$pid" != "$1" ] && job_active &&
    output_has_local "$(adb logcat -d --pid="$pid")" 'UIDT notification attached'
}
output_has_local() { grep -qF -- "$2" <<<"$1"; }
process_gone() { [ "$(app_pid)" != "$1" ]; }
# rerun_after_kill <old pid> <what>: JobScheduler keeps the Sync job after its process died and
# runs it again in a new process. It may hold the job back for a while after it notices the
# death; once the job is no longer active, the script asks it to run the job now.
job_settled() { restarted_from "$1" || ! job_active; }
rerun_after_kill() {
  local state
  wait_until 30 "$2: process $1 ends" process_gone "$1" || return 1
  wait_until 30 "$2: JobScheduler notices the end of process $1" job_settled "$1" || return 1
  if ! restarted_from "$1"; then
    state="$(job_state)"
    case "$state" in
      '' | unknown*) printf '%s: JobScheduler no longer has the Sync job\n' "$2" >&2; return 1 ;;
    esac
    printf '%s: JobScheduler keeps the Sync job (%s); running it now\n' "$2" "$state" >&2
    adb shell cmd jobscheduler run -f -u 0 "$PKG" "$SYNC_JOB" >/dev/null || true
  fi
  wait_until 60 "$2: the Sync job runs again" restarted_from "$1"
}
app_task_gone() {
  local out
  out="$(adb shell am stack list)" || return 1
  ! output_has_local "$out" "$PKG/"
}
# output_has <shell command> <text>: the command's output contains the text.
output_has() {
  local out
  out="$(adb shell "$1")" || return 1
  output_has_local "$out" "$2"
}
jobs_see_doze() {
  local out
  out="$(adb shell dumpsys jobscheduler)" || return 1
  out="$(grep -A1 -F 'DeviceIdleJobsController:' <<<"$out")" || return 1
  output_has_local "$out" 'Idle mode: true'
}

# The Sync job (SyncJobService.JOB_ID) and its notifications (TransferNotifications).
SYNC_JOB=71 JOB_RUNNING_ID=710 RESULT_ID=712
# A Sync job in the background, then a process kill: JobScheduler runs the job again in a new
# process. Prints that process's pid.
background_sync() {
  local pid instrument
  adb shell cmd jobscheduler cancel -u 0 "$PKG" "$SYNC_JOB" >/dev/null 2>&1 || true
  adb shell am force-stop "$PKG" || return 1
  adb shell am instrument -w -e class app.avoska.transfer.BackgroundSyncTest "$RUNNER" \
    >"$OUT/instrument-background.txt" 2>&1 &
  instrument=$!
  wait_until 60 "the app process starts" app_running || return 1
  pid="$(app_pid)"
  wait_log "$pid" 120 'Sync job running in the background' >&2 || { printf 'the Sync job did not start\n' >&2; return 1; }
  adb shell run-as "$PKG" kill -9 "$pid" || return 1
  wait "$instrument" || true
  rerun_after_kill "$pid" "process kill" || return 1
  app_pid
}

# condition <name> <apply> <confirm...>: applies a device condition from a shell command and
# waits until the device reports it; the Sync job must keep running in the same process, with
# its notification.
condition() {
  local name=$1 apply=$2 pid
  shift 2
  pid="$(app_pid)"
  adb shell "$apply" >/dev/null || { fail "$name: could not apply"; return; }
  wait_until 30 "$name applied" "$@" || { fail "$name: not applied"; return; }
  if running_in "$pid" && notification "$JOB_RUNNING_ID"; then
    printf '%s: the Sync job keeps running\n' "$name"
  else
    fail "$name: the Sync job stopped (job $(job_state))"
  fi
}

if plain="$(background_sync)"; then
  printf 'process kill: JobScheduler ran the Sync job again in process %s\n' "$plain"
  # Swipe from Recents: the app's task is removed the way Recents removes it.
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null && adb shell input keyevent KEYCODE_HOME
  task="$(adb shell am stack list | tr -d '\r' | sed -n "s/^ *taskId=\([0-9]*\): $PKG\/.*/\1/p" | sed -n 1p)"
  if [ -n "$task" ] && adb shell am stack remove "$task" && wait_until 30 "the app's task is removed" app_task_gone; then
    if running_in "$plain" && notification "$JOB_RUNNING_ID"; then
      printf 'swipe from Recents: the Sync job keeps running in process %s\n' "$plain"
    else
      fail "swipe from Recents: the Sync job stopped (job $(job_state), pid $(app_pid))"
    fi
  else
    fail "swipe from Recents: could not remove the app's task"
  fi
  adb shell dumpsys battery unplug >/dev/null || fail "could not unplug the battery"
  condition Doze 'dumpsys deviceidle force-idle' jobs_see_doze
  adb shell dumpsys deviceidle unforce >/dev/null || fail "could not leave Doze"
  condition 'Battery Saver' 'cmd power set-mode 1' output_has 'settings get global low_power' 1
  adb shell cmd power set-mode 0 >/dev/null || fail "could not turn Battery Saver off"
  # Notifications denied: revoking the permission ends the process, and JobScheduler runs the job
  # again in a process that may not post notifications.
  pid="$(app_pid)"
  if adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS &&
    rerun_after_kill "$pid" "notifications denied" &&
    output_has "dumpsys package $PKG" 'android.permission.POST_NOTIFICATIONS: granted=false'; then
    printf 'notifications denied: the Sync job runs again in process %s\n' "$(app_pid)"
  else
    fail "notifications denied: the Sync job did not run again (job $(job_state))"
  fi
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || fail "could not grant notifications again"
  # Restricted battery use: the system stops the job, and the app says so in its notification.
  adb shell am set-standby-bucket "$PKG" restricted && adb shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND ignore ||
    fail "could not restrict the app"
  if wait_until 60 "the system stops the restricted Sync job" job_ended &&
    wait_until 30 "the app reports the stop" notification "$RESULT_ID"; then
    printf 'restricted battery use: the system stopped the Sync job, and the app reported it\n'
  else
    fail "restricted battery use: no stop reported (job $(job_state))"
  fi
  adb shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null || true
  adb shell am set-standby-bucket "$PKG" active >/dev/null || true
  adb shell dumpsys battery reset >/dev/null || true
else
  fail "the Sync job did not run again after a process kill"
fi
adb shell cmd jobscheduler cancel -u 0 "$PKG" "$SYNC_JOB" >/dev/null 2>&1 || true
adb shell am force-stop "$PKG" || true
check_crashes "with the Sync job in the background" background

# On 16 KB pages the app must run without page size compatibility mode (dev/page-size-compat.sh).
# The control is a copy of the APK with its libraries realigned to 4 KB: it must get a nonzero
# value, or the check is blind.
compat() { bash "$ROOT/dev/page-size-compat.sh" value "$PKG"; }

# control_apk <out>: the debug APK with every entry stored and every library starting 4 KB past a
# 16 KB boundary, signed with a throwaway key. Fails unless the signed APK passes zipalign with
# 4 KB pages and fails it with 16 KB pages.
control_apk() {
  local sdk tools key
  sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d ! -name '*-rc*' | sort -V | tail -n 1)"
  [ -n "$tools" ] || { printf 'no stable Build Tools under %s/build-tools\n' "$sdk" >&2; return 1; }
  python3 -I - "$APK" "$1.unsigned" <<'PY' || return 1
import struct, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as src, zipfile.ZipFile(sys.argv[2], "w") as out:
    for info in src.infolist():
        if info.filename.startswith("META-INF/"):
            continue
        new = zipfile.ZipInfo(info.filename, info.date_time)
        # Data of libraries starts at 4 KB past a 16 KB boundary, of other files at 4 bytes.
        # Padding record as zipalign writes it (ID 0xD935): 4 header bytes, then zeros.
        data_start = out.fp.tell() + 30 + len(info.filename.encode())
        if info.filename.endswith(".so"):
            pad = (4096 - data_start) % 16384
        else:
            pad = -data_start % 4
        if pad:
            pad += 16384 if info.filename.endswith(".so") and pad < 4 else (4 if pad < 4 else 0)
            new.extra = struct.pack("<HH", 0xD935, pad - 4) + bytes(pad - 4)
        out.writestr(new, src.read(info), zipfile.ZIP_STORED)
PY
  # A throwaway key outside the repository: the control is installed once and removed.
  key="$(mktemp -d)"
  keytool -genkeypair -noprompt -keystore "$key/control.p12" -storetype PKCS12 -storepass control \
    -alias control -dname CN=control -keyalg RSA -keysize 2048 -validity 1 >/dev/null 2>&1 &&
    "$tools/apksigner" sign --alignment-preserved true \
      --ks "$key/control.p12" --ks-pass pass:control --out "$1" "$1.unsigned" ||
    { rm -rf -- "$key"; return 1; }
  rm -rf -- "$key"
  "$tools/zipalign" -c -P 4 4 "$1" >/dev/null || { printf 'the control APK is not 4 KB-aligned\n' >&2; return 1; }
  if "$tools/zipalign" -c -P 16 4 "$1" >/dev/null; then
    printf 'the control APK is 16 KB-aligned\n' >&2
    return 1
  fi
}

if [ "$page" = 16384 ]; then
  value="$(compat)" || die "could not read dumpsys package"
  printf 'pageSizeCompat of the app: %s\n' "${value:-missing}"
  [ "$value" = 0 ] || fail "pageSizeCompat is '${value:-missing}', expected 0: page size compatibility mode"
  if control_apk "$OUT/control.apk" && adb uninstall "$PKG" >/dev/null && adb install -t "$OUT/control.apk" >/dev/null; then
    control="$(compat)" || die "could not read dumpsys package"
    printf 'pageSizeCompat of the 4 KB-aligned control: %s\n' "${control:-missing}"
    [ -n "$control" ] && [ "$control" != 0 ] || fail "the 4 KB-aligned control got pageSizeCompat '${control:-missing}'"
    adb uninstall "$PKG" >/dev/null || true
  else
    fail "could not build and install the 4 KB-aligned control APK"
  fi
fi
exit "$status"
