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
#      CAMERA_SHOWS_QR   1: the emulator runs with -camera-back imagefile: and
#                        dev/testdata/scanner/device-id-qr.png, so the QR scanner test runs too.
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
# The script's own output also goes to the results, next to the logs it explains.
exec > >(tee "$OUT/output.txt") 2>&1
status=0
adb() { device_adb 0 "$@"; }
fail() { printf '::error::%s\n' "$*"; status=1; }
die() { fail "$*"; exit 1; }
# device_sh, not, log_source and wait_until (dev/device-wait.sh); wait_until sets WAIT_DEADLINE.
# shellcheck source=dev/device-wait.sh
source "$ROOT/dev/device-wait.sh"
# The device log and crash log are kept whatever happens, also when an adb command ends the
# script early. crash.txt appears only after a complete read, so the trap reads it again
# unless the crash check below saved it.
read_crash_log() { #@diagnostics
  log_source
  adb logcat -d -b crash -v epoch > "$OUT/crash.txt.part" && mv -f "$OUT/crash.txt.part" "$OUT/crash.txt"
}
# crash_interval_start: writes a unique marker into the crash buffer itself. A crash check covers the
# buffer from that marker on (dev/crash-coverage.py); a check that finds the marker gone fails,
# since the buffer was cleared or rotated and a crash could be lost.
CRASH_MARKER=
crash_interval_start() {
  CRASH_MARKER="crash-interval-$(date +%s)-$$-$RANDOM"
  python3 -I "$ROOT/dev/crash-coverage.py" mark "$CRASH_MARKER" || die "could not mark the crash buffer"
}
save_logs() { #@diagnostics
  log_source
  adb logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
  [ -f "$OUT/crash.txt" ] || read_crash_log 2>/dev/null || true
}
trap save_logs EXIT

adb wait-for-device
boot_completed() {
  local boot
  boot="$(device_read 'getprop sys.boot_completed')" || return 2
  [ "$boot" = 1 ]
}
wait_until 300 "Android completes boot" boot_completed || die "Android did not complete boot"
# A system dialog such as "System UI isn't responding" holds input focus, so keys the tests inject
# reach it instead of the app. A boot under load can leave such a dialog of a system app: wait for
# the load to settle and close it, then wait for a ready, clear screen; any other dialog fails at once.
mkdir -p "$OUT/system-ui"
(cd "$ROOT" && python3 -B -m dev.e2e.device settle "$OUT/system-ui") ||
  die "the emulator did not settle after boot or an app is not responding"
(cd "$ROOT" && python3 -B -m dev.e2e.device wait "$OUT/system-ui") ||
  die "the screen is not ready or a system dialog is showing"
page="$(device_read 'getconf PAGE_SIZE')" || die "could not read the page size"
[[ "$page" =~ ^[1-9][0-9]*$ ]] || die "invalid page size: $page"
abi="$(device_read 'getprop ro.product.cpu.abi')" || die "could not read the device ABI"
fingerprint="$(device_read 'getprop ro.build.fingerprint')" || die "could not read the device fingerprint"
printf 'device: %s, %s, page size %s\n' "$fingerprint" "$abi" "$page"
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
packages="$(device_read 'pm list packages')" || die "could not list the installed packages"
if [ -z "$packages" ] || grep -qvE '^package:[a-zA-Z0-9_.]+$' <<<"$packages"; then
  die "invalid package list"
fi
if grep -qxF -e "package:$PKG" -e "package:$PKG.test" <<<"$packages"; then
  die "$PKG or $PKG.test is still installed"
fi
adb install -t "$APK" >/dev/null || die "could not install $APK"
adb install -t "$TEST_APK" >/dev/null || die "could not install $TEST_APK"
adb logcat -c || true
crash_interval_start
RUNNER="$PKG.test/androidx.test.runner.AndroidJUnitRunner"
# Run the first-launch tests before installing the UIDT fixture.
UIDT_FIXTURE=app.avoska.transfer.UidtIndexFixture
UIDT_JOB_TEST=app.avoska.transfer.SyncJobTest
UIDT_HOME_TEST=app.avoska.transfer.SyncThenHomeTest
UIDT_AUTOMATIC_TEST=app.avoska.transfer.AutomaticSyncThenHomeTest
# BackgroundScheduleTest replaces the process's WorkManager with WorkManager's test implementation.
SCHEDULE_TEST=app.avoska.transfer.BackgroundScheduleTest
# SettingsBackupAgentTest writes the app's stores, so no engine of a test may run in its process.
BACKUP_TEST=app.avoska.backup.SettingsBackupAgentTest
# QrScannerCameraTest needs the camera permission and a camera that shows the test code.
SCANNER_TEST=app.avoska.ui.QrScannerCameraTest
SEPARATE="$BACKUP_TEST,$SCANNER_TEST,app.avoska.engine.EngineDatabaseTest,app.avoska.engine.GoCrashTest,app.avoska.transfer.BackgroundSyncTest,$SCHEDULE_TEST,$UIDT_FIXTURE,$UIDT_JOB_TEST,$UIDT_HOME_TEST,$UIDT_AUTOMATIC_TEST"
# instrument <seconds> <output> <arguments>: one am instrument run, shown line by line and kept in
# the output file. A run past its limit hangs: the script ends there, so its logs are still saved.
instrument() {
  local limit=$1 output=$2 pipe
  shift 2
  device_adb "$limit" shell am instrument -w "$@" "$RUNNER" | stdbuf -oL tr -d '\r' | tee "$output" || {
    pipe=("${PIPESTATUS[@]}")
    case ${pipe[0]} in 124 | 137) die "am instrument did not end in ${limit}s (${output##*/})" ;; esac
    return 1
  }
}
start=$(date +%s)
# This run takes 270 to 300 s.
instrument 900 "$OUT/instrument.txt" -e pageSize "$expected" -e gojniRange "$range" -e notClass "$SEPARATE"
printf 'instrumented tests: %ds\n' "$(( $(date +%s) - start ))"
grep -qE '^OK \([1-9][0-9]* tests?\)$' "$OUT/instrument.txt" || fail "instrumented tests failed (see above)"
for screenshot in open-source-software-settings-light open-source-software-settings-dark \
  open-source-software-light open-source-software-dark syncthing-license-light syncthing-license-dark \
  player-portrait player-landscape player-small player-bar-light player-bar-dark player-bar-small-light \
  player-bar-small-light-none player-bar-small-dark player-bar-landscape player-bar-tablet; do
  adb exec-out run-as "$PKG" cat "files/$screenshot.png" > "$OUT/$screenshot.png" ||
    fail "could not collect $screenshot.png"
done

# The bar of a video that plays on works without the permission for notifications. Taking the
# permission away ends the app's process, so this test runs on its own.
if adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS; then
  instrument 180 "$OUT/instrument-denied.txt" -e notifications denied \
    -e class app.avoska.player.PlaybackTest#aVideoPlaysOnAfterBackAndTheAppsBarControlsIt
  grep -qxF 'OK (1 test)' "$OUT/instrument-denied.txt" || fail "the playback bar failed without notifications (see above)"
else
  fail "could not deny notifications"
fi

# Select indexed work with the peer disconnected before each UIDT test group.
# SyncJobTest clears its selection in cleanup.
seed_uidt_work() {
  local output="$OUT/instrument-uidt-fixture-$1.txt"
  instrument 120 "$output" -e class "$UIDT_FIXTURE"
  grep -qxF 'OK (1 test)' "$output" || die "could not seed pending UIDT work for $1"
}
uidt_tests() {
  local output="$OUT/instrument-uidt-$2.txt"
  seed_uidt_work "$2"
  instrument 240 "$output" -e class "$1"
  grep -qE '^OK \([1-9][0-9]* tests?\)$' "$output" || fail "UIDT $2 tests failed (see above)"
}
uidt_tests "$UIDT_JOB_TEST" job
uidt_tests "$UIDT_HOME_TEST" home
uidt_tests "$UIDT_AUTOMATIC_TEST" automatic

# check_crashes <when> <name>: fails on an app crash in the crash log since the interval's marker,
# or when the marker is gone; then clears the log and starts the next interval.
check_crashes() { #@after
  log_source
  local rc=0
  if read_crash_log; then
    python3 -I "$ROOT/dev/crash-coverage.py" check "$OUT/crash.txt" "$CRASH_MARKER" "$PKG" || rc=$?
    case $rc in
      0) ;;
      1) fail "the app crashed $1" ;;
      *) fail "no crash coverage $1: the crash log lost its interval marker" ;;
    esac
    cp "$OUT/crash.txt" "$OUT/crash-$2.txt"
    adb logcat -b crash -c || fail "could not clear the crash log"
  else
    fail "could not read the crash log"
  fi
  crash_interval_start
}
check_crashes "in the instrumented tests" tests
instrument 120 "$OUT/instrument-schedule.txt" -e class "$SCHEDULE_TEST"
grep -qE '^OK \([1-9][0-9]* tests?\)$' "$OUT/instrument-schedule.txt" || fail "background schedule tests failed (see above)"
check_crashes "in the background schedule tests" schedule
instrument 120 "$OUT/instrument-backup.txt" -e class "$BACKUP_TEST"
grep -qxF 'OK (1 test)' "$OUT/instrument-backup.txt" || fail "the settings backup test failed (see above)"
check_crashes "in the settings backup test" backup
if [ "${CAMERA_SHOWS_QR:-}" = 1 ]; then
  instrument 120 "$OUT/instrument-scanner.txt" -e class "$SCANNER_TEST"
  grep -qxF 'OK (1 test)' "$OUT/instrument-scanner.txt" || fail "the QR scanner test failed (see above)"
  check_crashes "in the QR scanner test" scanner
else
  printf 'QR scanner test skipped: CAMERA_SHOWS_QR is not 1\n'
fi

# probe_until <seconds> <expression>: waits until the debug app's state probe
# (app.avoska.probe.EngineProbeProvider, docs/verification.md#state-probe) answers a snapshot for
# which the Python expression over `d` holds, and prints that snapshot. The probe reports the app's
# own events; logd's live readers can skip log lines, so no wait here reads a log stream.
probe_until() {
  wait_until "$1" "probe: $2" probe_holds "$2" || return 1
  printf '%s\n' "$PROBE_LAST"
}
# probe_holds <expression>: the next probe answer (PROBE_LAST) makes the expression hold.
PROBE_LAST=
probe_holds() {
  local out
  out="$(probe_read await 2>&1)" || { printf '%s\n' "$out"; return 2; }
  PROBE_LAST=$out
  printf 'probe: %s\n' "$out"
  probe_eval "$out" "$1"
}
# probe_read <state|await>: one probe answer (await: the next change, at most 1 s), with the
# answering process's `pid`, within the current wait or else 10 s. Prints the JSON, or the failing
# command's output and fails.
probe_read() {
  local WAIT_DEADLINE=${WAIT_DEADLINE:-$(($(now_us) + 10000000))} uri="content://$PKG.e2e/$1" out
  [ "$1" = await ] && uri="$uri?timeout=1000"
  out="$(device_read "content read --uri '$uri'" 2>&1)" ||
    { printf 'probe read failed: %s\n' "$out"; return 2; }
  python3 -I -c 'import json, sys; json.loads(sys.argv[1])' "$out" 2>/dev/null ||
    { printf 'probe answer is not JSON: %s\n' "$out"; return 2; }
  printf '%s\n' "$out"
}
# probe_eval <json> <expression>: 0 if the Python expression over `d` holds, 1 if not, 2 on error.
probe_eval() {
  python3 -I -c '
import json, sys
try:
    sys.exit(0 if eval(sys.argv[2], {"d": json.loads(sys.argv[1])}) else 1)
except Exception as e:
    print(f"{type(e).__name__}: {e}", file=sys.stderr)
    sys.exit(2)' "$1" "$2"
}
# probe_in <pid> <expression>: the probe answers from this process and the expression holds.
# Prints the probe answer, or why there is none.
probe_in() {
  local out
  out="$(probe_read state)" || { printf '%s\n' "$out"; return 2; }
  printf 'probe: %s\n' "$out" >&2
  probe_eval "$out" "d['pid'] == $1 and ($2)"
}
# probe_value_in <pid> <expression>: the expression's value from this process's probe.
probe_value_in() {
  local out
  out="$(probe_read state)" || { printf '%s\n' "$out" >&2; return 1; }
  python3 -I -c '
import json, sys
d = json.loads(sys.argv[1])
if d["pid"] != int(sys.argv[2]):
    sys.exit(1)
print(eval(sys.argv[3], {"d": d}))' "$out" "$1" "$2"
}

# cold_start <kill|stop>: starts the app from scratch and waits until Syncthing has started in it.
# kill: force-stops the app with Syncthing running. stop: Home first, which stops Syncthing
# cleanly, then force-stop. Prints the device ID Syncthing started with.
cold_start() {
  local pid snapshot
  adb shell am force-stop "$PKG" || return 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || return 1
  pid="$(app_pid)" || { printf 'could not observe the app process\n' >&2; return 1; }
  # A force-stopped process is gone, so the probe answers from the new one.
  snapshot="$(probe_until 180 "d['pid'] == $pid and d['engine']['running'] and d['engine']['deviceId']")" ||
    { printf 'Syncthing did not start in pid %s\n' "$pid" >&2; return 1; }
  if [ "$1" = stop ]; then
    adb shell input keyevent KEYCODE_HOME || return 1
    probe_until 60 "d['pid'] == $pid and not d['engine']['running'] and d['engine']['stops'] > 0" >/dev/null ||
      { printf 'Home did not stop Syncthing in pid %s\n' "$pid" >&2; return 1; }
  fi
  [ "$(app_pid)" = "$pid" ] || { printf 'the app process changed from pid %s\n' "$pid" >&2; return 1; }
  adb shell am force-stop "$PKG" || return 1
  python3 -I -c 'import json, sys; print(json.loads(sys.argv[1])["engine"]["deviceId"])' "$snapshot"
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
  instrument 120 "$OUT/instrument-database.txt" -e class app.avoska.engine.EngineDatabaseTest -e deviceId "$device_id"
  grep -qxF 'OK (1 test)' "$OUT/instrument-database.txt" || fail "the database test failed (see above)"
  check_crashes "in the database test" database
fi

read_panic_log() { #@after
  log_source
  adb logcat -d --pid="$1" | tr -d '\r'
}

# A Go panic ends the process; the next start writes its trace to logcat.
instrument 120 "$OUT/instrument-go-crash.txt" -e class app.avoska.engine.GoCrashTest || true
if grep -qxF 'OK (1 test)' "$OUT/instrument-go-crash.txt"; then
  fail "the Go panic did not end the process"
else
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null || fail "could not start the app after the Go panic"
  # The trace goes to the log before Syncthing starts, so once the probe shows Syncthing running
  # in the new process, the log buffer, read whole, has it.
  if pid="$(app_pid)" && probe_until 60 "d['pid'] == $pid and d['engine']['running']" >/dev/null &&
    panic_log="$(read_panic_log "$pid")" &&
    line="$(grep -F AvoskaGoCrash <<<"$panic_log" | grep -F 'panic: [message omitted]')" &&
    grep -F AvoskaGoCrash <<<"$panic_log" | grep -F 'PanicForTest.func1' >/dev/null; then
    printf '%s\n' "$line"
    printf 'the next start wrote the Go panic to logcat\n'
  else
    fail "the next start did not write the Go panic to logcat"
  fi
  adb shell am force-stop "$PKG" || true
fi
# The panic may leave an entry; it is expected, so the log is only kept.
read_crash_log && cp "$OUT/crash.txt" "$OUT/crash-go-panic.txt" || true
adb logcat -b crash -c || true
crash_interval_start

app_running() { app_pid >/dev/null; }
# output_has_local <text> <needle>: the text contains the needle. Outputs are read whole before
# grep -q, so an early exit of grep cannot fail a pipeline.
output_has_local() { grep -qF -- "$2" <<<"$1"; }
# The Sync job (SyncJobService.JOB_ID) and its notifications (TransferNotifications).
SYNC_JOB=71 JOB_RUNNING_ID=710 RESULT_ID=712

# job_state: JobScheduler's state of the Sync job: active, ready, waiting and so on, or "gone"
# when JobScheduler no longer has it. Fails when the probe itself fails.
job_state() {
  local state states out payload
  states='pending|active|user-stopped|source-user-stopped|backing-up|no-component|ready|waiting'
  # The missing-job diagnostic is expected on remote stderr with a specific exit status.
  if device_sh "cmd jobscheduler get-job-state -u 0 $PKG $SYNC_JOB 2>&1"; then
    # JobScheduler can end the state list with an additional blank line.
    payload="$(printf '%s' "$DEVICE_OUT")"
    out=${payload//$'\n '/ }
    if [ "$DEVICE_RC" = 0 ] && [[ "$out" =~ ^($states)(\ ($states))*$ ]]; then
      for state in $out; do
        if [ "$state" = active ]; then printf 'active\n'; return 0; fi
      done
      printf '%s\n' "$out"
      return 0
    fi
    # Android's CMD_ERR_NO_JOB (-1001) appears to the device shell as status 23.
    if [ "$DEVICE_RC" = 23 ] &&
      [[ "$payload" =~ ^unknown\([a-z0-9]+/jid${SYNC_JOB}\)$'\n'"Could not find job $SYNC_JOB in package $PKG / user 0"$ ]]; then
      printf 'gone\n'
      return 0
    fi
  fi
  printf 'the JobScheduler probe failed (%s): %s\n' "${DEVICE_RC:-unknown}" "$DEVICE_OUT" >&2
  return 2
}
job_is() {
  local state
  state="$(job_state)" || return 2
  [ "$state" = "$1" ]
}
job_active() { job_is active; }
job_gone() { job_is gone; }
# notifications: a complete snapshot of the device's notifications.
notifications() {
  local out
  out="$(device_dump 'dumpsys notification --noredact')" || return 2
  if [[ "$out" != "Current Notification Manager state:"* ]] ||
    ! grep -qE '^[[:blank:]]*mArchive=' <<<"$out"; then
    printf 'unexpected notification dump: %s\n' "${out:0:300}" >&2
    return 2
  fi
  printf '%s\n' "$out"
}
# app_notification <snapshot> <id>: the record of the app's notification with this id in the
# snapshot; empty when the app does not show it.
app_notification() {
  awk -v key="pkg=$PKG user=" -v id="id=$2" '
    /^[[:blank:]]*mArchive=/ { exit }
    /NotificationRecord\(/ { show = index($0, key) && (index($0, id " ") || substr($0, length($0) - length(id) + 1) == id) }
    show' <<<"$1"
}
# job_running_in <pid>: the state probe of this process shows the Sync job's transfer running.
job_running_in() { probe_in "$1" "d['transfer']['phase'] == 'RUNNING' and d['transfer']['kind'] == 'SYNC'"; }
# checks_in <pid>: how many times the transfer in this process has checked its device connection,
# from its state probe. Fails when another process answers or the probe cannot be read.
checks_in() { probe_value_in "$1" "d['transfer']['checks']"; }
# Observers below return 0 when the state holds, 1 when the device confirms it does not, and 2
# when it cannot be read.
# same_process <pid>: the app's process is still this one.
same_process() {
  local pid
  pid="$(app_pid)" || return
  [ "$pid" = "$1" ]
}
# job_healthy <pid>: the Sync job runs in this process and shows its running notification and no
# result, both in one notification snapshot.
job_healthy() {
  local snapshot
  same_process "$1" || return
  job_active || return
  snapshot="$(notifications)" || return 2
  [ -n "$(app_notification "$snapshot" "$JOB_RUNNING_ID")" ] && [ -z "$(app_notification "$snapshot" "$RESULT_ID")" ]
}
# keeps_running <what> <pid> <observer>: the job's transfer in the process makes CHECKS_AHEAD more
# checks past the first count its state probe shows, and `observer <pid>` (the job's health and the
# device condition) holds at every poll until then. A confirmed loss fails at once; a poll that
# cannot read the observer or the count is retried until the deadline and counts no progress.
CHECKS_AHEAD=10
CHECKS=
checks_known() {
  CHECKS="$(checks_in "$1")" || return 2
  [[ "$CHECKS" =~ ^[0-9]+$ ]] || return 2
}
progress_seen() {
  local rc=0
  "$1" "$2" || rc=$?
  case $rc in
    0)
      checks_known "$2" || return
      printf 'checks: %s\n' "$CHECKS"
      [ "$CHECKS" -ge "$3" ] ;;
    1) condition_ended=1; return 0 ;;
    *) return 2 ;;
  esac
}
keeps_running() {
  local what=$1 pid=$2 observer=$3 condition_ended=0 from
  wait_until 30 "$what: the probe shows transfer checks" checks_known "$pid" || return 1
  from=$CHECKS
  wait_until 90 "$what: the transfer makes progress past $from checks" \
    progress_seen "$observer" "$pid" "$((from + CHECKS_AHEAD))" || return 1
  if [ "$condition_ended" = 1 ]; then
    printf '%s: the Sync job or the condition ended (job %s, pid %s): %s\n' \
      "$what" "$(job_state || true)" "$(app_pid || true)" "$WAIT_LAST" >&2
    return 1
  fi
}
restarted_from() {
  local pid
  pid="$(app_pid)" || return
  [ "$pid" != "$1" ] && job_active && job_running_in "$pid"
}
# process_gone <pid>: a completed pidof shows the app without that process.
process_gone() {
  local pids rc=0
  pids="$(app_pids)" || rc=$?
  case $rc in
    0) [[ " $pids " != *" $1 "* ]] ;;
    1) return 0 ;;
    *) return 2 ;;
  esac
}
# job_settled <old pid>: the job runs in a new process, or JobScheduler has noticed the old one end.
job_settled() {
  local state
  restarted_from "$1" && return 0
  state="$(job_state)" || return 2
  [ "$state" != active ]
}
# rerun_after_kill <old pid> <what>: JobScheduler keeps the Sync job after its process died and
# runs it again in a new process. It may hold the job back for a while after it notices the
# death; once the job is no longer active, the script asks it to run the job now.
rerun_after_kill() {
  local state
  wait_until 30 "$2: process $1 ends" process_gone "$1" || return 1
  wait_until 30 "$2: JobScheduler notices the end of process $1" job_settled "$1" || return 1
  if ! restarted_from "$1"; then
    state="$(job_state)" || return 1
    [ "$state" != gone ] || { printf '%s: JobScheduler no longer has the Sync job\n' "$2" >&2; return 1; }
    printf '%s: JobScheduler keeps the Sync job (%s); running it now\n' "$2" "$state" >&2
    adb shell cmd jobscheduler run -f -u 0 "$PKG" "$SYNC_JOB" >/dev/null || true
  fi
  wait_until 60 "$2: the Sync job's transfer runs again" restarted_from "$1"
}
# app_task_gone: a completed task list (it always holds the launcher's task) has no task of the app.
task_list() {
  local tasks
  tasks="$(device_dump 'am stack list')" || return 2
  if ! grep -qE '^[[:blank:]]*taskId=[0-9]+:' <<<"$tasks"; then
    printf 'unexpected task list: %s\n' "${tasks:0:300}" >&2
    return 2
  fi
  printf '%s\n' "$tasks"
}
app_task_gone() {
  local tasks
  tasks="$(task_list)" || return 2
  ! output_has_local "$tasks" "$PKG/"
}
jobs_see_doze() {
  local out idle
  out="$(device_dump 'dumpsys jobscheduler')" || return 2
  idle="$(sed -n '/DeviceIdleJobsController:/ {n; s/^[[:blank:]]*Idle mode: \(true\|false\)$/\1/p;}' <<<"$out")"
  case $idle in
    true) return 0 ;;
    false) return 1 ;;
    *) return 2 ;;
  esac
}
battery_saver_on() {
  local out
  out="$(device_read 'settings get global low_power')" || return 2
  case $out in
    1) return 0 ;;
    0|null) return 1 ;;
    *) return 2 ;;
  esac
}
notifications_denied() {
  local out grant
  out="$(device_dump "dumpsys package $PKG")" || return 2
  grant="$(sed -n 's/^[[:blank:]]*android\.permission\.POST_NOTIFICATIONS: granted=\(true\|false\).*$/\1/p' <<<"$out")"
  case $grant in
    false) return 0 ;;
    true) return 1 ;;
    *) return 2 ;;
  esac
}
# Observers for keeps_running: the Sync job's health and the device condition, each <pid>.
healthy_without_task() { job_healthy "$1" || return; app_task_gone; }
healthy_in_doze() { job_healthy "$1" || return; jobs_see_doze; }
healthy_in_battery_saver() { job_healthy "$1" || return; battery_saver_on; }
# The process may not post notifications, so the job's own state stands for its health.
active_without_notifications() { same_process "$1" || return; job_active || return; notifications_denied; }
# stop_shown: one notification snapshot shows the app's "Sync stopped" result and no running
# notification.
stop_shown() {
  local snapshot result
  snapshot="$(notifications)" || return 2
  result="$(app_notification "$snapshot" "$RESULT_ID")"
  [ -n "$result" ] && output_has_local "$result" 'android.title=String (Sync stopped)' &&
    [ -z "$(app_notification "$snapshot" "$JOB_RUNNING_ID")" ]
}
# The same app process finishes the job and the system shows its result.
restriction_reported() {
  probe_in "$1" "d['job']['ends'] > 0" && stop_shown
}

# A Sync job in the background, then a process kill: JobScheduler runs the job again in a new
# process. Prints that process's pid.
background_sync() {
  local pid instrument rc=0
  adb shell cmd jobscheduler cancel -u 0 "$PKG" "$SYNC_JOB" >/dev/null 2>&1 || true
  adb shell am force-stop "$PKG" || return 1
  device_adb 300 shell am instrument -w -e class app.avoska.transfer.BackgroundSyncTest "$RUNNER" \
    >"$OUT/instrument-${1:-background}.txt" 2>&1 &
  instrument=$!
  wait_until 60 "the app process starts" app_running || return 1
  pid="$(app_pid)" || return 1
  # BackgroundSyncTest's own condition: the transfer runs and the app is in the background.
  probe_until 120 "d['job']['starts'] > 0 and d['transfer']['phase'] == 'RUNNING' and not d['session']['visible']" >/dev/null ||
    { printf 'the Sync job did not start\n' >&2; return 1; }
  adb shell run-as "$PKG" kill -9 "$pid" || return 1
  wait "$instrument" || rc=$?
  case $rc in 124 | 137) printf 'am instrument did not end after the process kill\n' >&2; return 1 ;; esac
  rerun_after_kill "$pid" "process kill" || return 1
  app_pid
}

# condition <name> <apply> <observer>: applies a device condition from a shell command and waits
# until `observer <pid>` sees it with a healthy Sync job; the job must keep running in the same
# process, and the condition must hold, while its transfer makes progress.
condition() {
  local name=$1 apply=$2 observer=$3 pid
  pid="$(app_pid)" || { fail "$name: could not observe the app process"; return; }
  job_healthy "$pid" || { fail "$name: the Sync job was not running before (job $(job_state || true))"; return; }
  adb shell "$apply" >/dev/null || { fail "$name: could not apply"; return; }
  wait_until 30 "$name applied" "$observer" "$pid" || { fail "$name: not applied"; return; }
  if keeps_running "$name" "$pid" "$observer"; then
    printf '%s: the Sync job keeps running and checking\n' "$name"
  else
    fail "$name: the Sync job did not keep running"
  fi
}
# restriction_stop_in <pid> <stops>: the system stopped the Sync job in this process after the
# probe counted <stops> job stops, with a reason that restricted battery use gives
# (android.app.job.JobParameters): STOP_REASON_BACKGROUND_RESTRICTION (11) or
# STOP_REASON_APP_STANDBY (12). The process outlives the stop.
restriction_stop_in() {
  probe_in "$1" "d['job']['stops'] > $2 and d['job']['stopReason'] in (11, 12)" && same_process "$1"
}

seed_uidt_work background
if plain="$(background_sync)"; then
  printf 'process kill: JobScheduler ran the Sync job again in process %s\n' "$plain"
  # Swipe from Recents: the app's task is removed the way Recents removes it.
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null && adb shell input keyevent KEYCODE_HOME
  task="$(task_list | sed -n "s/^ *taskId=\([0-9]*\): $PKG\/.*/\1/p" | sed -n 1p)" || task=
  if [ -n "$task" ] && adb shell am stack remove "$task" && wait_until 30 "the app's task is removed" app_task_gone; then
    if keeps_running "swipe from Recents" "$plain" healthy_without_task; then
      printf 'swipe from Recents: the Sync job keeps running and checking in process %s\n' "$plain"
    else
      fail "swipe from Recents: the Sync job did not keep running"
    fi
  else
    fail "swipe from Recents: could not remove the app's task"
  fi
  adb shell dumpsys battery unplug >/dev/null || fail "could not unplug the battery"
  condition Doze 'dumpsys deviceidle force-idle' healthy_in_doze
  adb shell dumpsys deviceidle unforce >/dev/null || fail "could not leave Doze"
  condition 'Battery Saver' 'cmd power set-mode 1' healthy_in_battery_saver
  adb shell cmd power set-mode 0 >/dev/null || fail "could not turn Battery Saver off"
  # Notifications denied: revoking the permission ends the process, and JobScheduler runs the job
  # again in a process that may not post notifications; its transfer must keep checking.
  pid="$(app_pid)" || pid=
  if [ -n "$pid" ] && adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS &&
    rerun_after_kill "$pid" "notifications denied" && notifications_denied; then
    if pid="$(app_pid)" && keeps_running "notifications denied" "$pid" active_without_notifications; then
      printf 'notifications denied: the Sync job runs again and keeps checking in process %s\n' "$pid"
    else
      fail "notifications denied: the Sync job did not keep running (job $(job_state || true), pid $(app_pid))"
    fi
  else
    fail "notifications denied: the Sync job did not run again (job $(job_state || true))"
  fi
  # Start a separate job with notifications enabled for the restricted-battery check.
  # BackgroundSyncTest grants permission before scheduling, and the running notification
  # confirms delivery in the process that will handle the restriction.
  stops=
  if ! { pid="$(background_sync restriction)" &&
    wait_until 30 "the new Sync job shows its running notification" job_healthy "$pid" &&
    stops="$(probe_value_in "$pid" "d['job']['stops']")"; }; then
    fail "restricted battery use: the Sync job was not running before (job $(job_state || true))"
  elif ! { adb shell am set-standby-bucket "$PKG" restricted && adb shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND ignore; }; then
    fail "could not restrict the app"
  elif wait_until 60 "the system stops the Sync job for the restriction" restriction_stop_in "$pid" "$stops" &&
    wait_until 30 "JobScheduler drops the stopped Sync job" job_gone &&
    wait_until 30 "the app ends the job and shows the stop notification" restriction_reported "$pid"; then
    printf 'restricted battery use: the system stopped the Sync job (reason %s), and the app reported it\n' \
      "$(probe_value_in "$pid" "d['job']['stopReason']" || true)"
  else
    fail "restricted battery use: no restriction stop reported (job $(job_state || true))"
    probe_read state >"$OUT/probe-restriction.txt" 2>&1 || true
    notifications >"$OUT/notifications-restriction.txt" 2>&1 || true
  fi
  adb shell dumpsys jobscheduler >"$OUT/jobscheduler-background.txt" 2>&1 || true
  adb shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null || true
  adb shell am set-standby-bucket "$PKG" active >/dev/null || true
  adb shell dumpsys battery reset >/dev/null || true
else
  adb shell dumpsys jobscheduler >"$OUT/jobscheduler-background.txt" 2>&1 || true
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
