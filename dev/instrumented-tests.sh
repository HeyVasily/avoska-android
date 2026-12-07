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
# The script's own output also goes to the results, next to the logs it explains.
exec > >(tee "$OUT/output.txt") 2>&1
status=0
# WAIT_DEADLINE: the SECONDS value at which the current wait ends; the waits below set it with
# `local`, so it holds for everything they call. Inside a wait every adb call gets at most the time
# left, and none starts once it has run out.
WAIT_DEADLINE=
adb() {
  [ -n "$WAIT_DEADLINE" ] || { command adb "$@"; return; }
  local left=$((WAIT_DEADLINE - SECONDS))
  [ "$left" -gt 0 ] || { printf 'adb %s: not started, the wait has run out of time\n' "$*" >&2; return 124; }
  timeout -k 2 "$left" adb "$@"
}
fail() { printf '::error::%s\n' "$*"; status=1; }
die() { fail "$*"; exit 1; }
# device_sh, not, log_source and wait_until (dev/device-wait.sh); wait_until sets WAIT_DEADLINE.
# shellcheck source=dev/device-wait.sh
source "$ROOT/dev/device-wait.sh"
# The device log and crash log are kept whatever happens, also when an adb command ends the
# script early. crash.txt appears only after a complete read, so the trap reads it again
# unless the crash check below saved it.
read_crash_log() {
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
save_logs() {
  log_source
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
crash_interval_start
RUNNER="$PKG.test/androidx.test.runner.AndroidJUnitRunner"
# Classes that dev/instrumented-tests.sh runs on their own, later.
SEPARATE=app.avoska.engine.EngineDatabaseTest,app.avoska.engine.GoCrashTest,app.avoska.transfer.BackgroundSyncTest
start=$(date +%s)
adb shell am instrument -w -e pageSize "$expected" -e gojniRange "$range" -e notClass "$SEPARATE" \
  "$RUNNER" | tr -d '\r' | tee "$OUT/instrument.txt"
printf 'instrumented tests: %ds\n' "$(( $(date +%s) - start ))"
grep -qE '^OK \([1-9][0-9]* tests?\)$' "$OUT/instrument.txt" || fail "instrumented tests failed (see above)"
for screenshot in open-source-software-settings-light open-source-software-settings-dark \
  open-source-software-light open-source-software-dark syncthing-license-light syncthing-license-dark; do
  adb exec-out run-as "$PKG" cat "files/$screenshot.png" > "$OUT/$screenshot.png" ||
    fail "could not collect $screenshot.png"
done

# check_crashes <when> <name>: fails on an app crash in the crash log since the interval's marker,
# or when the marker is gone; then clears the log and starts the next interval.
check_crashes() {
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

# app_pid: the pid of the app's main process, empty when it is not running.
app_pid() { adb shell pidof "$PKG" | tr -d '\r' || true; }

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
  local WAIT_DEADLINE=${WAIT_DEADLINE:-$((SECONDS + 10))} uri="content://$PKG.e2e/$1" out
  [ "$1" = await ] && uri="$uri?timeout=1000"
  out="$(adb shell "content read --uri '$uri'" 2>&1)" ||
    { printf 'probe read failed: %s\n' "${out//$'\r'/}"; return 2; }
  out=${out//$'\r'/}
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
  pid="$(app_pid)"
  [ -n "$pid" ] || { printf 'the app did not start\n' >&2; return 1; }
  # A force-stopped process is gone, so the probe answers from the new one.
  snapshot="$(probe_until 180 "d['engine']['running'] and d['engine']['deviceId']")" ||
    { printf 'Syncthing did not start in pid %s\n' "$pid" >&2; return 1; }
  if [ "$1" = stop ]; then
    adb shell input keyevent KEYCODE_HOME || return 1
    probe_until 60 "not d['engine']['running'] and d['engine']['stops'] > 0" >/dev/null ||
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
  # The trace goes to the log before Syncthing starts, so once the probe shows Syncthing running
  # in the new process, the log buffer, read whole, has it.
  if [ -n "$pid" ] && probe_until 60 "d['engine']['running']" >/dev/null &&
    panic_log="$(adb logcat -d --pid="$pid" | tr -d '\r')" &&
    line="$(grep -F AvoskaGoCrash <<<"$panic_log" | grep -F 'panic: PanicForTest: instrumented crash marker')"; then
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

app_running() { [ -n "$(app_pid)" ]; }
# output_has_local <text> <needle>: the text contains the needle. Outputs are read whole before
# grep -q, so an early exit of grep cannot fail a pipeline.
output_has_local() { grep -qF -- "$2" <<<"$1"; }
# output_has <shell command> <text>: the command's output contains the text.
output_has() {
  local out
  out="$(adb shell "$1")" || return 1
  output_has_local "$out" "$2"
}

# The Sync job (SyncJobService.JOB_ID) and its notifications (TransferNotifications).
SYNC_JOB=71 JOB_RUNNING_ID=710 RESULT_ID=712

# job_state: JobScheduler's state of the Sync job: active, ready, waiting and so on, or "gone"
# when JobScheduler no longer has it. Fails when the probe itself fails.
job_state() {
  local out rc=0
  out="$(adb shell cmd jobscheduler get-job-state "$PKG" "$SYNC_JOB" 2>&1)" || rc=$?
  out="${out//$'\r'/}"
  if [ "$rc" -eq 0 ]; then
    sed -n 1p <<<"$out"
  elif output_has_local "$out" "Could not find job $SYNC_JOB"; then
    printf 'gone\n'
  else
    printf 'the JobScheduler probe failed (%s): %s\n' "$rc" "$out" >&2
    return 1
  fi
}
job_active() { [ "$(job_state)" = active ]; }
# job_gone: JobScheduler reports that it no longer has the Sync job; a failed probe is not an end.
job_gone() { [ "$(job_state)" = gone ]; }
# notifications: one snapshot of the device's notifications; fails when it cannot be read.
notifications() {
  local out
  out="$(adb shell dumpsys notification --noredact)" || return 1
  printf '%s\n' "${out//$'\r'/}"
}
# app_notification <snapshot> <id>: the record of the app's notification with this id in the
# snapshot; empty when the app does not show it.
app_notification() {
  awk -v key="pkg=$PKG user=" -v id="id=$2" '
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
  local out rc=0
  out="$(adb shell pidof "$PKG" 2>&1)" || rc=$?
  out="${out//$'\r'/}"
  if [ "$rc" -eq 0 ]; then
    [ "$out" = "$1" ]
  elif [ "$rc" -eq 1 ] && [ -z "$out" ]; then
    return 1
  else
    return 2
  fi
}
# job_active_seen: JobScheduler reports the Sync job active.
job_active_seen() {
  local state
  state="$(job_state)" || return 2
  [ "$state" = active ]
}
# job_healthy <pid>: the Sync job runs in this process and shows its running notification and no
# result, both in one notification snapshot.
job_healthy() {
  local snapshot
  same_process "$1" || return
  job_active_seen || return
  snapshot="$(notifications)" || return 2
  [ -n "$(app_notification "$snapshot" "$JOB_RUNNING_ID")" ] && [ -z "$(app_notification "$snapshot" "$RESULT_ID")" ]
}
# keeps_running <what> <pid> <observer>: the job's transfer in the process makes CHECKS_AHEAD more
# checks past the first count its state probe shows, and `observer <pid>` (the job's health and the
# device condition) holds at every poll until then. A confirmed loss fails at once; a poll that
# cannot read the observer or the count is retried until the deadline and counts no progress.
CHECKS_AHEAD=10
CHECKS=
checks_known() { CHECKS="$(checks_in "$1")"; }
keeps_running() {
  local what=$1 pid=$2 observer=$3 from now rc last WAIT_DEADLINE
  wait_until 30 "$what: the probe shows transfer checks" checks_known "$pid" || return 1
  from=$CHECKS
  WAIT_DEADLINE=$((SECONDS + 90))
  while :; do
    rc=0
    "$observer" "$pid" >"$OUT/wait-last.txt" 2>&1 || rc=$?
    last="$(cat "$OUT/wait-last.txt")"
    case $rc in
      0) if now="$(checks_in "$pid" 2>&1)" && [ "$now" -ge $((from + CHECKS_AHEAD)) ]; then return 0; fi
        last="checks: $now" ;;
      2) ;;
      *) printf '%s: the Sync job or the condition ended (job %s, pid %s): %s\n' "$what" "$(job_state || true)" "$(app_pid)" "$last" >&2
        return 1 ;;
    esac
    [ "$SECONDS" -lt "$WAIT_DEADLINE" ] || break
    sleep 1
    # No poll starts after the deadline, so the message keeps the last attempted observation.
    [ "$SECONDS" -lt "$WAIT_DEADLINE" ] || break
  done
  printf '%s: the transfer made no progress past %s checks in 90s; last observation: %s\n' "$what" "$from" "$last" >&2
  return 1
}
restarted_from() {
  local pid
  pid="$(app_pid)"
  [ -n "$pid" ] && [ "$pid" != "$1" ] && job_active && job_running_in "$pid"
}
# process_gone <pid>: a completed pidof shows the app without that process.
process_gone() {
  device_sh "pidof $PKG" || { printf '%s\n' "$DEVICE_OUT"; return 2; }
  case $DEVICE_RC in
    0) [[ " $DEVICE_OUT " != *" $1 "* ]] ;;
    1) [ -z "$DEVICE_OUT" ] || { printf 'pidof failed: %s\n' "$DEVICE_OUT"; return 2; } ;;
    *) printf 'pidof exited %s: %s\n' "$DEVICE_RC" "$DEVICE_OUT"; return 2 ;;
  esac
}
# job_settled <old pid>: the job runs in a new process, or JobScheduler has noticed the old one end.
job_settled() {
  local state
  restarted_from "$1" && return 0
  state="$(job_state)" || return 1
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
app_task_gone() {
  device_sh "am stack list" || { printf '%s\n' "$DEVICE_OUT"; return 2; }
  if [ "$DEVICE_RC" != 0 ] || [[ "$DEVICE_OUT" != *"taskId="* ]]; then
    printf 'unexpected task list (status %s): %s\n' "$DEVICE_RC" "${DEVICE_OUT:0:300}"
    return 2
  fi
  ! output_has_local "$DEVICE_OUT" "$PKG/"
}
jobs_see_doze() {
  local out
  out="$(adb shell dumpsys jobscheduler)" || return 2
  out="$(grep -A1 -F 'DeviceIdleJobsController:' <<<"$out")" || return 2
  output_has_local "$out" 'Idle mode: true'
}
battery_saver_on() {
  local out
  out="$(adb shell settings get global low_power)" || return 2
  [ "${out//$'\r'/}" = 1 ]
}
notifications_denied() {
  local out
  out="$(adb shell dumpsys package "$PKG")" || return 2
  output_has_local "$out" 'android.permission.POST_NOTIFICATIONS: granted=false'
}
# Observers for keeps_running: the Sync job's health and the device condition, each <pid>.
healthy_without_task() { job_healthy "$1" || return; app_task_gone; }
healthy_in_doze() { job_healthy "$1" || return; jobs_see_doze; }
healthy_in_battery_saver() { job_healthy "$1" || return; battery_saver_on; }
# The process may not post notifications, so the job's own state stands for its health.
active_without_notifications() { same_process "$1" || return; job_active_seen || return; notifications_denied; }
# stop_shown: one notification snapshot shows the app's "Sync stopped" result and no running
# notification.
stop_shown() {
  local snapshot result
  snapshot="$(notifications)" || return 1
  result="$(app_notification "$snapshot" "$RESULT_ID")"
  [ -n "$result" ] && output_has_local "$result" 'android.title=String (Sync stopped)' &&
    [ -z "$(app_notification "$snapshot" "$JOB_RUNNING_ID")" ]
}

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
  # BackgroundSyncTest's own condition: the transfer runs and the app is in the background.
  probe_until 120 "d['job']['starts'] > 0 and d['transfer']['phase'] == 'RUNNING' and not d['session']['visible']" >/dev/null ||
    { printf 'the Sync job did not start\n' >&2; return 1; }
  adb shell run-as "$PKG" kill -9 "$pid" || return 1
  wait "$instrument" || true
  rerun_after_kill "$pid" "process kill" || return 1
  app_pid
}

# condition <name> <apply> <observer>: applies a device condition from a shell command and waits
# until `observer <pid>` sees it with a healthy Sync job; the job must keep running in the same
# process, and the condition must hold, while its transfer makes progress.
condition() {
  local name=$1 apply=$2 observer=$3 pid
  pid="$(app_pid)"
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
  probe_in "$1" "d['job']['stops'] > $2 and d['job']['stopReason'] in (11, 12)" && [ "$(app_pid)" = "$1" ]
}

if plain="$(background_sync)"; then
  printf 'process kill: JobScheduler ran the Sync job again in process %s\n' "$plain"
  # Swipe from Recents: the app's task is removed the way Recents removes it.
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null && adb shell input keyevent KEYCODE_HOME
  task="$(adb shell am stack list | tr -d '\r' | sed -n "s/^ *taskId=\([0-9]*\): $PKG\/.*/\1/p" | sed -n 1p)"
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
  pid="$(app_pid)"
  if adb shell pm revoke "$PKG" android.permission.POST_NOTIFICATIONS &&
    rerun_after_kill "$pid" "notifications denied" && notifications_denied; then
    pid="$(app_pid)"
    if keeps_running "notifications denied" "$pid" active_without_notifications; then
      printf 'notifications denied: the Sync job runs again and keeps checking in process %s\n' "$pid"
    else
      fail "notifications denied: the Sync job did not keep running (job $(job_state || true), pid $(app_pid))"
    fi
  else
    fail "notifications denied: the Sync job did not run again (job $(job_state || true))"
  fi
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || fail "could not grant notifications again"
  # Restricted battery use: the system stops the live job for the restriction, and the app says
  # so in its notification. This process started without the notification permission, so its
  # running notification is not checked here.
  pid="$(app_pid)"
  stops=
  if ! { [ -n "$pid" ] && job_active && job_running_in "$pid" && stops="$(probe_value_in "$pid" "d['job']['stops']")"; }; then
    fail "restricted battery use: the Sync job was not running before (job $(job_state || true))"
  elif ! { adb shell am set-standby-bucket "$PKG" restricted && adb shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND ignore; }; then
    fail "could not restrict the app"
  elif wait_until 60 "the system stops the Sync job for the restriction" restriction_stop_in "$pid" "$stops" &&
    wait_until 30 "JobScheduler drops the stopped Sync job" job_gone &&
    wait_until 30 "the app shows the stop and no running notification" stop_shown; then
    printf 'restricted battery use: the system stopped the Sync job (reason %s), and the app reported it\n' \
      "$(probe_value_in "$pid" "d['job']['stopReason']" || true)"
  else
    fail "restricted battery use: no restriction stop reported (job $(job_state || true))"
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
