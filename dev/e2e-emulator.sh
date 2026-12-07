#!/usr/bin/env bash
# End-to-end check on an Android emulator: the debug app runs Syncthing in-process,
# pairs with a computer-side peer (Syncthing from the same pin, run on this host), accepts the
# peer's folder through the app's UI and lists the peer's files, and nothing is downloaded.
# It also verifies Sync, background completion, Stop and resume, a network pause and deselect,
# and, with E2E_VLC_APK, opening and seeking a video in VLC. See docs/verification.md.
#
# Usage: bash dev/e2e-emulator.sh [--screenshots]
#   --screenshots  also saves docs/design/screenshots/real-*.png (light and dark)
# Env: ANDROID_HOME, ANDROID_NDK_HOME (as for dev/build-app.sh).
#   E2E_API (default 36) selects the android-broker image.
#   E2E_CONNECTED=1 uses a connected x86_64 emulator (select with ANDROID_SERIAL).
#   E2E_HOST_IP overrides the address the emulator dials (default: 10.0.2.2 when connected,
#   otherwise this host's source address for its default route).
#   E2E_VLC_APK=path/to/vlc.apk adds the VLC stage (dev/fetch-vlc.sh downloads the APK).
#   E2E_TIMEOUT_SCALE (default 1) multiplies every wait's timeout.
# Results: .build/e2e/result.txt; waits and their headroom in .build/e2e/waits.jsonl and
# waits-summary.txt; logs and raw screenshots in .build/e2e/.
# dev/lint-e2e.sh checks the synchronisation rules in docs/verification.md.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/e2e"
PKG=app.avoska
FOLDER_ID=e2e-media
FOLDER_LABEL="Test media"
TRANSFER_JOB_ID=71
TRANSFER_NOTIFICATION_ID=710
TRANSFER_SCREENSHOTS="$ROOT/.build/screenshots"
WAITS="$OUT/waits.jsonl"

# Files on the peer: name and size in bytes. Sizes are decimal so the app shows round values.
PEER_FILES=(
  "Big video.mkv:67108864"
  "Big resume.mkv:67108864"
  "Notes.pdf:200000"
  "a [b] {c} #d !e.txt:1000"
  "Caf$(printf '\xc3\xa9') menu.txt:10"
  "Series/Episode 01.mkv:16000000"
  "Series/Episode 02.mkv:32000000"
)
# Sizes around the 4 KB and 16 KB page sizes, and one past a 128 KiB block.
SIZES=(4095 4096 4097 16383 16384 16385 131073)
for size in "${SIZES[@]}"; do PEER_FILES+=("Sizes/$size.bin:$size"); done

# Messages go to result.txt and to the job log (fd 3), also from observers whose output a wait
# redirects.
exec 3>&1
log() { printf '%s\n' "$*" | tee -a "$OUT/result.txt" >&3; }
check() { log "CHECK ok: $*"; }
die() {
  log "CHECK FAILED: $*"
  exit 1
}

# ---------------------------------------------------------------- waits
# An observer answers one question about the system: it returns 0 when the condition holds, 1
# when it does not, and 2 or more when it could not observe (unknown). Observers are tagged
# #@observer for dev/lint-e2e.sh and run as the predicate of wait_for or wait_until, or inside
# another observer. Unknown is retried like false and is never negated: use `not`.

# device_sh, not, log_source and wait_until come from dev/device-wait.sh.
# shellcheck source=dev/device-wait.sh
source "$ROOT/dev/device-wait.sh"

# Timeouts are wall-clock seconds times E2E_TIMEOUT_SCALE.
SCALE_US="$(python3 -I -c 'import sys; s = float(sys.argv[1]); assert s > 0; print(round(s * 1e6))' "${E2E_TIMEOUT_SCALE:-1}")" ||
  { printf 'E2E_TIMEOUT_SCALE must be a positive number\n' >&2; exit 1; }
WAIT_SCALE_US=$SCALE_US

# wait_for <seconds> <description> <observer...>: wait_until, and the run fails on timeout.
wait_for() { #@wait
  local limit=$1 what=$2
  wait_until "$@" || die "timed out after ${limit}s (scale ${E2E_TIMEOUT_SCALE:-1}) waiting for: $what; last observation: $WAIT_LAST"
}

# waits_summary: the waits that used most of their timeout, from waits.jsonl.
waits_summary() {
  [ -s "$WAITS" ] || return 0
  python3 -I - "$WAITS" <<'PY'
import json, sys
waits = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
for w in waits:
    w["used"] = w["elapsed_s"] / w["scaled_limit_s"] if w["scaled_limit_s"] else 1
done = [w for w in waits if w["result"] == "ok"]
tight = [w for w in done if w["used"] > 0.5]
print(f"{len(waits)} waits, {len(waits) - len(done)} timed out, {len(tight)} used more than half of their timeout"
      f", {sum(w['unknown'] for w in waits)} unknown observations")
print("Most used (elapsed / timeout):")
for w in sorted(waits, key=lambda w: -w["used"])[:10]:
    print(f"  {w['used']:6.0%}  {w['elapsed_s']:7.1f} s / {w['scaled_limit_s']:5.0f} s  {w['result']:7}  {w['what']}")
PY
}

peer() { # peer <method> <path> [json body]
  local args=(-fsS --max-time 30 -X "$1" -H "X-API-Key: $PEER_KEY")
  [ $# -lt 3 ] || args+=(-H 'Content-Type: application/json' -d "$3")
  curl "${args[@]}" "http://$PEER_GUI$2"
}

# adb: every call has a wall-clock timeout (ADB_TIMEOUT seconds, default 60), so a stalled device
# cannot hang an observation; a timed-out call fails like any other adb failure, and an observer
# reads that as unknown.
adb() { device_adb "${ADB_TIMEOUT:-60}" "$@"; }

json() { python3 -I -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1], {'d': d}))" "$1"; }
# json_holds <expression> <json>: 0 if the expression holds for the JSON, 1 if not, 2 if the JSON
# cannot be read or the expression fails on it.
json_holds() {
  python3 -I -c '
import json, sys
try:
    sys.exit(0 if eval(sys.argv[1], {"d": json.loads(sys.argv[2])}) else 1)
except Exception as e:
    print(f"{type(e).__name__}: {e}")
    sys.exit(2)' "$1" "$2"
}

# peer_holds <path> <expression>: an expression over the peer's REST answer.
peer_holds() { #@observer
  local out
  out="$(peer GET "$1")" || return 2
  json_holds "$2" "$out"
}
peer_up() { peer GET /rest/system/ping >/dev/null || return 2; } #@observer
peer_scanned() { peer_holds "/rest/db/status?folder=$FOLDER_ID" "d['globalFiles'] == $PEER_FILE_COUNT and d['state'] == 'idle'"; } #@observer

# ---------------------------------------------------------------- device part
# The broker sets ANDROID_SERIAL and ADB_SERVER_SOCKET for its lease.

UI_XML="$OUT/ui.xml"

# ui_dump: a fresh UI dump in UI_XML; 2 if there is none (unknown). The loaded emulator sometimes
# shows "System UI isn't responding": the dump answers Wait and reports unknown, so the wait that
# asked dumps again. The same dialog for this app fails the run.
ui_dump() { #@observer
  local result xy
  # uiautomator can exit successfully after an idle timeout, leaving the old XML in place.
  if ! result="$(adb shell uiautomator dump /sdcard/ui.xml 2>&1)" || [[ "$result" != *"dumped to: /sdcard/ui.xml"* ]]; then
    printf '%s\n' "$result" >"$OUT/ui-dump-error.txt"
    return 2
  fi
  adb exec-out cat /sdcard/ui.xml >"$UI_XML" || return 2
  ui texts >"$OUT/ui-texts.txt" || return 2
  grep -q "isn't responding" "$OUT/ui-texts.txt" || return 0
  if grep -q 'Avoska isn' "$OUT/ui-texts.txt"; then die "the app is not responding (ANR dialog)"; fi
  log "answered Wait on a system 'isn't responding' dialog"
  xy="$(ui center Wait)" || return 2
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $xy
  return 2
}

# ui <query> <arg>: queries the last dump. "center TEXT" prints the centre of the node whose text
# or content-desc is TEXT; "has TEXT" fails when there is none; "enabled TEXT" also checks whether
# the node is enabled; "texts" prints all texts; "field" prints the centre of the first input
# field; "field-text" its text; "field-focused" fails unless it has focus;
# "switch TEXT" prints the centre of the switch on the same row as TEXT; "checked TEXT" fails
# unless that switch is on. Exit status 1 is "no", 3 an unreadable dump.
ui() {
  python3 -I - "$UI_XML" "$@" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, query = sys.argv[1], sys.argv[2]
arg = sys.argv[3] if len(sys.argv) > 3 else ""
try:
    nodes = list(ET.parse(path).iter("node"))
except (OSError, ET.ParseError) as e:
    print(f"unreadable UI dump: {e}")
    sys.exit(3)
def box(n):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
    return x1, y1, x2, y2
def named(t):
    return [n for n in nodes if t and (n.get("text") == t or n.get("content-desc") == t)]
if query == "texts":
    for n in nodes:
        for k in ("text", "content-desc"):
            if n.get(k):
                print(n.get(k))
    sys.exit(0)
if query.startswith("field"):
    fields = [n for n in nodes if n.get("class") == "android.widget.EditText"]
    if not fields:
        sys.exit(1)
    f = fields[0]
    if query == "field":
        x1, y1, x2, y2 = box(f)
        print((x1 + x2) // 2, (y1 + y2) // 2)
    elif query == "field-text":
        print(f.get("text") or "")
    elif query == "field-focused":
        sys.exit(0 if f.get("focused") == "true" else 1)
    sys.exit(0)
hits = named(arg)
if not hits:
    sys.exit(1)
x1, y1, x2, y2 = box(hits[0])
if query == "has":
    sys.exit(0)
if query == "enabled":
    sys.exit(0 if hits[0].get("enabled") == "true" else 1)
if query == "center":
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
if query in ("switch", "checked"):
    cy = (y1 + y2) / 2
    switches = [n for n in nodes if n.get("checkable") == "true"]
    best = min(switches, key=lambda n: abs((box(n)[1] + box(n)[3]) / 2 - cy), default=None)
    if best is None or abs((box(best)[1] + box(best)[3]) / 2 - cy) > 120:
        sys.exit(1)
    if query == "checked":
        sys.exit(0 if best.get("checked") == "true" else 1)
    bx1, by1, bx2, by2 = box(best)
    print((bx1 + bx2) // 2, (by1 + by2) // 2)
    sys.exit(0)
sys.exit(4)
PY
}

ui_has() { ui_dump || return; ui has "$1"; } #@observer
ui_enabled() { ui_dump || return; ui enabled "$1"; } #@observer
ui_checked() { ui_dump || return; ui checked "$1"; } #@observer
paused_for_network() { #@observer
  # The notification records the reason when the job stopped. The bar shows the current reason.
  ui_dump || return
  ui has "Sync paused" || return
  grep -Fx -e 'Sync is set to Wi-Fi only' -e "$1" "$OUT/ui-texts.txt" >/dev/null
}

# located <query> <text>: the last dump has the element; its centre is in XY.
XY=
located() { #@observer
  ui_dump || return
  XY="$(ui "$1" "${2:-}")"
}
field_is() { #@observer
  local text
  ui_dump || return
  text="$(ui field-text)" || return
  [ "$text" = "$1" ]
}
field_focused() { ui_dump || return; ui field-focused; } #@observer

# type_device_id <id>: types the ID without dashes (the app accepts that) in short chunks and
# checks the field after each one: the emulator's input text drops characters under load.
type_device_id() {
  local raw=${1//-/} attempt typed chunk i
  for attempt in 1 2 3; do
    wait_for 20 "the device ID field" located field
    # shellcheck disable=SC2086 # two numbers
    adb shell input tap $XY
    wait_for 20 "the device ID field has focus" field_focused
    # Clear whatever a failed attempt left.
    if [ -n "$(ui field-text)" ]; then
      adb shell input keyevent KEYCODE_MOVE_END
      for ((i = 0; i < 70; i++)); do adb shell input keyevent KEYCODE_DEL; done
      wait_for 20 "the device ID field is empty" field_is ""
    fi
    typed=""
    for ((i = 0; i < ${#raw}; i += 8)); do
      chunk=${raw:i:8}
      adb shell input text "$chunk"
      typed+=$chunk
      wait_until 20 "the field shows '$typed'" field_is "$typed" || break
    done
    if [ "$typed" = "$raw" ] && [ "$(ui field-text)" = "$raw" ]; then
      check "typed the peer's device ID into the Add a device field (attempt $attempt)"
      return 0
    fi
    log "typing attempt $attempt left '$(ui field-text)'"
  done
  die "could not type the device ID"
}

tap() { # tap <text or content-desc>
  wait_for 15 "element '$1' on screen" located center "$1"
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $XY
}

tap_switch() { # tap_switch <row text>
  wait_for 15 "a switch next to '$1'" located switch "$1"
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $XY
}

# phone <method> <path> [json body]: the phone's own REST API, called from adb shell on the device
# (the REST API listens on the device's loopback). The address and key are read from the debug
# app's private config with run-as, the way an advanced user would edit settings in Syncthing.
# Returns 1 for a refused connection or HTTP 404, 2 for an unknown result.
phone() {
  local LC_ALL=C cfg addr key body=${3:-}
  device_sh "run-as $PKG cat files/syncthing/config.xml" && [ "$DEVICE_RC" = 0 ] || return 2
  cfg=$DEVICE_OUT
  addr="$(sed -n '/<gui /,/<\/gui>/s:.*<address>\(.*\)</address>.*:\1:p' <<<"$cfg")"
  key="$(sed -n '/<gui /,/<\/gui>/s:.*<apikey>\(.*\)</apikey>.*:\1:p' <<<"$cfg")"
  [[ "$addr" =~ ^127\.0\.0\.1:([1-9][0-9]{0,4})$ ]] && [ -n "$key" ] || return 2
  local port=${BASH_REMATCH[1]}
  ((port <= 65535)) || return 2
  device_sh "timeout 15 nc -w 10 127.0.0.1 $port 2>&1" < <(
    printf '%s %s HTTP/1.0\r\nHost: %s\r\nX-API-Key: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s' \
      "$1" "$2" "$addr" "$key" "${#body}" "$body"
  ) || return 2
  if [ "$DEVICE_RC" = 1 ] && [[ "$DEVICE_OUT" =~ ^(nc|netcat):[[:space:]]connect:[[:space:]]Connection[[:space:]]refused$ ]]; then
    return 1
  fi
  [ "$DEVICE_RC" = 0 ] || return 2
  printf '%s' "$DEVICE_RAW" | python3 -IB -c '
import json, sys

sys.path.insert(0, sys.argv[1])
from device import phone_http_response

try:
    status, body, has_length = phone_http_response(sys.stdin.buffer.read())
    if not has_length and (status != 200 or not isinstance(json.loads(body), dict)):
        raise ValueError("unframed response")
except (ValueError, RecursionError):
    sys.exit(2)
if status != 200:
    sys.exit(1 if status == 404 else 2)
sys.stdout.buffer.write(body)
' "$ROOT/dev/resilience"
}

# phone_holds <path> <expression>: an expression over the phone's REST answer.
phone_holds() { #@observer
  local out rc=0
  out="$(phone GET "$1")" || rc=$?
  [ "$rc" = 0 ] || return "$rc"
  json_holds "$2" "$out"
}
phone_rest_answers() { phone GET /rest/noauth/health >/dev/null; } #@observer
phone_has_peer() { phone GET "/rest/config/devices/$PEER_ID" >/dev/null; } #@observer

# ---------------------------------------------------------------- state probe
# The debug app's state probe (app/src/debug, app.avoska.probe.EngineProbeProvider): engine,
# transfer, job, download and reconcile counters from the app's own events, with a sequence number
# `seq` and a process nonce `boot`. probe_holds asks the probe's await for the first snapshot after
# the last one seen (or the current one after a second), keeps it in PROBE, and evaluates an
# expression over it, `d` being the snapshot. Reading the probe starts the app's process if it is
# not running. Snapshot fields: docs/verification.md.
PROBE="$OUT/probe.json"
PROBE_SEQ=-1
PROBE_BOOT=
probe_holds() { #@observer
  local out fields
  out="$(adb shell "content read --uri 'content://$PKG.e2e/await?after=$PROBE_SEQ&boot=$PROBE_BOOT&timeout=1000'")" || return 2
  fields="$(json "'%s %d' % (d['boot'], d['seq'])" <<<"$out" 2>&1)" || { printf 'probe: %s\n' "$out"; return 2; }
  PROBE_BOOT=${fields% *}
  PROBE_SEQ=${fields#* }
  printf '%s\n' "$out" >"$PROBE"
  json_holds "$1" "$out"
}
# probe_value <expression>: the expression over the snapshot the last probe_holds kept.
probe_value() { json "$1" <"$PROBE"; }
# probe_expect <message> <expression>: the snapshot the last wait returned satisfies the expression.
probe_expect() {
  json_holds "$2" "$(cat "$PROBE")" >/dev/null || die "$1 (probe: $(cat "$PROBE"))"
}
# probe_cursor: a fresh snapshot, taken before a stimulus; counters after it are compared to it.
probe_cursor() {
  wait_for 20 "the state probe answers" probe_holds True
}

# ---------------------------------------------------------------- logcat
# One logcat stream (main, system and crash buffers, epoch times) runs on the host for the whole
# device phase into LOGCAT, as a diagnostic record only: logd's live readers can skip entries
# that its buffer keeps, so no check reads the stream. Checks wait on state (the state probe,
# dumpsys, files); a claim about the log reads the buffer whole after the fact (`logcat -d`).
start_log_record() { #@diagnostics
  log_source
  LOGCAT="$OUT/logcat-stream.txt"
  adb logcat -c
  # The stream runs for the whole phase, so it bypasses the adb wrapper's timeout.
  command adb logcat -b main,system,crash -D -v epoch >"$LOGCAT" 2>"$OUT/logcat-stream-error.txt" &
  LOGCAT_PID=$!
}

# crash_interval_start: writes a unique marker into the crash buffer itself; app_crashed covers the
# crash buffer from that marker on (dev/crash-coverage.py).
CRASH_MARKER=
crash_interval_start() { #@diagnostics
  log_source
  CRASH_MARKER="crash-interval-$(date +%s)-$$-$RANDOM"
  python3 -I "$ROOT/dev/crash-coverage.py" mark "$CRASH_MARKER" || die "could not mark the crash buffer"
}
# app_crashed: the crash buffer, read whole now, has an entry of this app after the interval's
# marker. Unknown (so `refute` fails) when the marker is gone: the buffer was cleared or rotated,
# and a crash could be lost. An after-the-fact claim, never a wait.
app_crashed() { #@after
  log_source
  local out rc=0
  out="$(adb logcat -d -b crash -v epoch)" || return 2
  printf '%s\n' "${out//$'\r'/}" >"$OUT/crash.txt"
  python3 -I "$ROOT/dev/crash-coverage.py" check "$OUT/crash.txt" "$CRASH_MARKER" "$PKG" || rc=$?
  case $rc in
    0) return 1 ;;
    1) return 0 ;;
    *) return 2 ;;
  esac
}

# device_millis VAR: the device's wall clock in ms, read just before a trigger, for stop_within.
device_millis() {
  local ns
  ns="$(adb shell date +%s%N | tr -d '\r')"
  [[ "$ns" =~ ^[0-9]{19}$ ]] || die "the device clock reads '$ns'"
  printf -v "$1" '%s' "${ns:0:13}"
}
# stop_within <device_millis> <what>: Syncthing must stop within STOP_LIMIT_MS of the trigger (the
# process lifecycle waits 700 ms before ON_STOP; Stop itself takes about 1 s). The stop time is the
# probe's `stoppedAt` in the snapshot of the wait that saw the stop; both times come from the
# device clock, so the harness's polling does not count.
STOP_LIMIT_MS=5000
stop_within() {
  local ms
  ms=$(( $(probe_value "d['engine']['stoppedAt']") - $1 ))
  log "Syncthing stopped ${ms} ms after $2 (limit ${STOP_LIMIT_MS} ms, device clock)"
  ((ms <= STOP_LIMIT_MS)) || die "Syncthing took ${ms} ms to stop after $2"
}

# night_mode <yes|no>: sets night mode and waits until the app has redrawn: uiautomator's dump
# waits for the UI to be idle.
night_mode() {
  adb shell cmd uimode night "$1"
  wait_for 10 "night mode is $1" night_mode_is "$1"
  wait_for 20 "the UI is idle in night mode $1" ui_dump
}

screenshot() { # screenshot <name>: light and dark
  local theme
  for theme in light dark; do
    if [ "$theme" = dark ]; then night_mode yes; else night_mode no; fi
    adb exec-out screencap -p >"$OUT/screens/real-$1-$theme.png"
  done
  night_mode no
}

transfer_screenshot() {
  mkdir -p "$TRANSFER_SCREENSHOTS"
  adb exec-out screencap -p >"$TRANSFER_SCREENSHOTS/$1.png"
}

# library_file <name>: the path of a published file under files/library, empty if none; 2 if the
# device could not be asked. files/ exists from the app's first start; files/library may not.
library_file() {
  local out path pattern=$1
  # Escape find's pattern metacharacters, then quote for the remote shell.
  pattern=${pattern//\\/\\\\}
  pattern=${pattern//\*/\\*}
  pattern=${pattern//\?/\\?}
  pattern=${pattern//\[/\\[}
  out="$(device_read "run-as $PKG find files -path 'files/library/*' -type f -name $(device_quote "$pattern")")" || return 2
  [ -n "$out" ] || return 0
  while IFS= read -r path; do
    if [[ "$path" != files/library/* || "${path##*/}" != "$1" ]]; then
      printf 'unexpected published path: %s\n' "$path" >&2
      return 2
    fi
  done <<<"$out"
  printf '%s' "${out%%$'\n'*}"
}
library_has() { #@observer
  local path
  path="$(library_file "$1")" || return
  [ -n "$path" ]
}

# matches_peer_file <path in the folder>: the app's copy has the peer file's SHA-256. The device
# computes the digest, so no file streams over adb; a cut read or a malformed digest is unknown.
matches_peer_file() { #@observer
  local name=$1 path digest expected
  path="$(library_file "${name##*/}")" || return
  [ -n "$path" ] || return 1
  device_sh "run-as $PKG sha256sum $(device_quote "$path")" || { printf '%s\n' "$DEVICE_OUT"; return 2; }
  digest=${DEVICE_OUT%% *}
  if [ "$DEVICE_RC" != 0 ] || [[ ! "$digest" =~ ^[0-9a-f]{64}$ ]]; then
    printf 'sha256sum on the device (status %s): %s\n' "$DEVICE_RC" "${DEVICE_OUT:0:300}"
    return 2
  fi
  expected="$(sha256sum "$PEER_DIR/$name")" || return 2
  [ "$digest" = "${expected%% *}" ]
}

has_part() { #@observer
  local out
  out="$(device_read "run-as $PKG find files -path 'files/library/*' -name '*.part' -type f -size +0c")" || return 2
  [ -n "$out" ]
}

library_regular_files() {
  device_read "run-as $PKG find files -path 'files/library/*' -type f"
}

uidt_running() { #@observer
  adb shell dumpsys jobscheduler "$PKG" >"$OUT/jobscheduler.txt" || return 2
  grep -q 'Active jobs:' "$OUT/jobscheduler.txt" || return 2
  awk '/Active jobs:/{active=1} /User-initiated jobs:|Pending jobs:|Recently completed jobs:/{active=0}
       active && /app\.avoska.*SyncJobService/{found=1} END{exit !found}' "$OUT/jobscheduler.txt"
}

# Until onStartJob returns the job is still binding, and `timeout` answers "No matching executing
# jobs found." without stopping it; once it matches, the job is stopped, so retrying is safe.
time_out_transfer_job() { #@observer
  local out
  out="$(adb shell cmd jobscheduler timeout -u 0 "$PKG" "$TRANSFER_JOB_ID")" || return 2
  out=${out//$'\r'/}
  printf '%s\n' "$out" >>"$OUT/jobscheduler-timeout.txt"
  [ -n "$out" ] || return 2
  [[ "$out" != *"No matching executing jobs"* ]]
}

running_notification_matches() { #@observer
  local list key
  list="$(adb shell cmd notification list)" || return 2
  key="$(awk -F'|' -v pkg="$PKG" -v id="$TRANSFER_NOTIFICATION_ID" '$2 == pkg && $3 == id {print}' <<<"${list//$'\r'/}")"
  key=${key%%$'\n'*}
  [ -n "$key" ] || return 1
  adb shell "cmd notification get '$key'" >"$OUT/running-notification.txt" || return 2
  grep -Eq "$1" "$OUT/running-notification.txt"
}

# The shade: expand and collapse are confirmed by the focused window.
shade_open() { #@observer
  focused_window || return
  [[ "$FOCUS" == *NotificationShade* ]]
}
open_shade() {
  adb shell cmd statusbar expand-notifications
  wait_for 15 "the notification shade is open" shade_open
}
close_shade() {
  adb shell cmd statusbar collapse
  wait_for 15 "the notification shade is closed" not shade_open
}
go_home() {
  adb shell input keyevent KEYCODE_HOME
  wait_for 15 "the launcher has focus" not avoska_on_top
}
open_app() {
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 30 "Avoska has focus" avoska_on_top
}

select_and_sync() {
  wait_for 25 "the previous transfer has left the Sync bar" ui_has "Sync"
  tap_switch "$1"
  # The row changes before the engine's refreshed plan; a tap on the disabled button does nothing.
  wait_for 25 "Sync enabled for $1" ui_enabled "Sync"
  tap "Sync"
  wait_for 30 "UIDT starts for $1" uidt_running
}

# A finite allowance keeps the in-flight job below publication even at full peer speed.
# One 4 MiB allowance covers a durable batch, and neither Series episode fits in it.
hold_transfer() {
  python3 -I "$ROOT/dev/e2e/peer_gate.py" set "$GATE_PORT" "${1:-4194304}"
}

peer_paused() { peer_holds "/rest/config/devices/$PHONE_ID" "d['paused']"; } #@observer

pause_peer() {
  peer PATCH "/rest/config/devices/$PHONE_ID" '{"paused":true}' >/dev/null
  wait_for 20 "the phone is marked paused on the peer" peer_paused
  wait_for 20 "the peer has disconnected the phone" not peer_connected
}

open_peer_gate() {
  python3 -I "$ROOT/dev/e2e/peer_gate.py" set "$GATE_PORT" open
  peer PATCH "/rest/config/devices/$PHONE_ID" '{"paused":false}' >/dev/null
  wait_for 20 "the phone is marked unpaused on the peer" not peer_paused
}

transfer_cases() {
  local stops wifi_drop restart ends published starts moves
  wait_for 25 "Sync available for Notes.pdf" ui_enabled "Sync"
  probe_cursor
  ends=$(probe_value "d['job']['ends']")
  published=$(probe_value "d['downloads']['published']")
  tap "Sync"
  wait_for 45 "Notes.pdf published" matches_peer_file "Notes.pdf"
  wait_for 30 "the Sync job for Notes.pdf ends" probe_holds "d['job']['ends'] > $ends"
  probe_expect "the Sync of Notes.pdf published more than Notes.pdf" \
    "d['job']['result'] == 'Finished(files=1)' and d['downloads']['published'] == $published + 1 and d['downloads']['last'] == 'Notes.pdf'"
  check "Sync publishes the selected file byte-for-byte, and only that file"

  probe_cursor
  ends=$(probe_value "d['job']['ends']")
  stops=$(probe_value "d['engine']['stops']")
  hold_transfer
  select_and_sync "Big video.mkv"
  wait_for 25 "the running job has staged bytes" has_part
  transfer_screenshot sync-running
  pause_peer
  go_home
  wait_for 10 "UIDT job stays running at Home" uidt_running
  open_shade
  # Progress updates can keep the shade busy throughout uiautomator's idle wait.
  wait_for 20 "running notification" running_notification_matches 'android\.title=.*Syncing · [0-9]+%'
  transfer_screenshot notification
  close_shade
  open_peer_gate
  wait_for 130 "background download publishes Big video.mkv" matches_peer_file "Big video.mkv"
  check "UIDT remains active at Home and publishes the file byte-for-byte"
  wait_for 30 "the background session stops after its job" probe_holds "d['engine']['stops'] > $stops"
  wait_for 20 "the background job ends with Big video.mkv published" \
    probe_holds "d['job']['ends'] > $ends and d['job']['result'] == 'Finished(files=1)' and d['downloads']['last'] == 'Big video.mkv'"
  second_mark restart
  open_app
  wait_for 45 "peer has a new connection after background completion" peer_connected_since "$restart"

  probe_cursor
  ends=$(probe_value "d['job']['ends']")
  published=$(probe_value "d['downloads']['published']")
  hold_transfer
  select_and_sync "Big resume.mkv"
  wait_for 25 "resume fixture stages its first blocks" has_part
  pause_peer
  wait_for 15 "waiting notification after pausing the peer" \
    running_notification_matches 'android\.text=.*Waiting for a device'
  go_home
  open_shade
  wait_for 15 "notification Stop action" ui_has "Stop"
  probe_cursor
  stops=$(probe_value "d['engine']['stops']")
  tap "Stop"
  close_shade
  wait_for 25 "Stop closes Syncthing in the background" probe_holds "d['engine']['stops'] > $stops"
  wait_for 10 "the partial download remains after Stop" has_part
  wait_for 20 "the job ended by Stop with nothing published and Syncthing stopped" \
    probe_holds "d['job']['ends'] > $ends and d['job']['result'] == 'Stopped' and d['downloads']['published'] == $published and not d['engine']['running']"
  open_peer_gate
  check "Stop ends UIDT and Syncthing and preserves a partial file"

  second_mark restart
  open_app
  wait_for 45 "peer has a new connection for resume" peer_connected_since "$restart"
  wait_for 25 "Sync resumes the pending file" ui_enabled "Sync"
  probe_cursor
  starts=$(probe_value "d['job']['starts']")
  hold_transfer 0
  tap "Sync"
  wait_for 25 "UIDT resumes the pending file" uidt_running
  wait_for 25 "the resume job has started" probe_holds "d['job']['starts'] == $starts + 1"
  pause_peer
  second_mark wifi_drop
  adb shell svc wifi disable
  wait_for 15 "Wi-Fi is off" not wifi_on
  wait_for 35 "network pause in the app" paused_for_network "No network connection"
  transfer_screenshot sync-paused
  open_shade
  wait_for 20 "network pause in notification" paused_for_network "The network connection was lost"
  transfer_screenshot notification-paused
  close_shade
  adb shell svc wifi enable
  wait_for 15 "Wi-Fi is on" wifi_on
  open_peer_gate
  wait_for 120 "Wi-Fi returns and the peer has a new connection to the phone" peer_connected_since "$wifi_drop"
  wait_for 45 "the app allows Resume on Wi-Fi" ui_enabled "Resume"
  wait_for 10 "the transfer stays paused for the network, with no job started since the resume" \
    probe_holds "d['transfer']['phase'] == 'PAUSED' and d['transfer']['pause'] == 'NETWORK' and d['job']['starts'] == $starts + 1"
  open_shade
  wait_for 20 "notification Resume action" ui_has "Resume"
  tap "Resume"
  wait_for 130 "resumed download matches the peer" matches_peer_file "Big resume.mkv"
  wait_for 20 "the engine published the resumed download reusing staged blocks" \
    probe_holds "d['downloads']['published'] == $published + 1 and d['downloads']['last'] == 'Big resume.mkv' and d['downloads']['reused'] > 0"
  check "Sync pauses when Wi-Fi is lost, waits for Resume, and completes using staged blocks"

  # Exercise the failure surface with a real system stop without waiting for the inactivity timer.
  wait_for 35 "peer is connected after the Wi-Fi drop before the failure fixture" peer_connected_since "$wifi_drop"
  wait_for 25 "the resumed transfer has ended" ui_has "Sync"
  tap_switch "Series"
  wait_for 20 "Sync available for the failure fixture" ui_enabled "Sync"
  hold_transfer
  tap "Sync"
  wait_for 20 "UIDT starts for failure fixture" uidt_running
  wait_for 25 "the failure fixture stages its first blocks" has_part
  pause_peer
  wait_for 20 "the system times out the executing transfer job" time_out_transfer_job
  wait_for 30 "failure in Sync bar" ui_has "Sync failed"
  transfer_screenshot sync-failed
  open_shade
  wait_for 15 "failure notification" ui_has "Sync failed"
  transfer_screenshot notification-failed
  close_shade
  check "system stop reports a failure in the bar and notification"
  open_peer_gate
  wait_for 45 "the peer reconnects after the system stop" peer_connected

  # A completed selection receives updated bytes via WorkManager, then follows a rename.
  head -c 230000 /dev/urandom >"$PEER_DIR/Notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  wait_for 90 "WorkManager replaces edited Notes.pdf without Sync" matches_peer_file "Notes.pdf"
  wait_for 25 "the automatic update has ended" ui_has "Sync"
  check "a selected file is updated by WorkManager without pressing Sync"
  probe_cursor
  moves=$(probe_value "d['reconcile']['moves']")
  published=$(probe_value "d['downloads']['published']")
  mv -- "$PEER_DIR/Notes.pdf" "$PEER_DIR/Updated notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  wait_for 45 "renamed file is moved locally" matches_peer_file "Updated notes.pdf"
  wait_for 10 "the old published path is gone" not library_has 'Notes.pdf'
  wait_for 20 "the folder read that moved the copy leaves nothing to fetch, and nothing was published" \
    probe_holds "d['reconcile']['moves'] > $moves and d['reconcile']['auto'].get('$FOLDER_ID') == 0 and d['downloads']['published'] == $published and d['transfer']['phase'] == 'IDLE'"
  wait_for 10 "the selection follows the rename" \
    device_json_holds files/selection.json "d['folders']['$FOLDER_ID'].get('Updated notes.pdf', False)"
  check "rename moves the file without fetching and preserves selection"

  mv -- "$PEER_DIR/Updated notes.pdf" "$PEER_DIR/../deleted-notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  wait_for 45 "phone receives an explicit tombstone" \
    phone_holds "/rest/db/file?folder=$FOLDER_ID&file=Updated%20notes.pdf" "d['global'].get('deleted', False)"
  wait_for 45 "tombstoned file disappears from the list" not ui_has "Updated notes.pdf"
  wait_for 10 "the tombstoned copy stays while the session runs" library_has 'Updated notes.pdf'
  probe_cursor
  stops=$(probe_value "d['engine']['stops']")
  go_home
  wait_for 30 "the browsing session stops after the deletion" probe_holds "d['engine']['stops'] > $stops"
  wait_for 10 "the tombstoned copy is cleaned up" not library_has 'Updated notes.pdf'
  check "a tombstoned copy is cleaned up when browsing ends"
  second_mark restart
  open_app
  wait_for 45 "peer has a new connection after rename and delete" peer_connected_since "$restart"
}

wifi_on() { #@observer
  local state
  state="$(adb shell settings get global wifi_on)" || return 2
  [ "${state//$'\r'/}" != 0 ]
}

# device_json_holds <file under the app's data> <expression>
device_json_holds() { #@observer
  local out
  out="$(device_read "run-as $PKG cat $(device_quote "$1")")" || return 2
  printf '%s\n' "$out" >"$OUT/$(basename "$1")"
  json_holds "$2" "$out"
}

peer_connected() { peer_holds /rest/system/connections "d['connections'].get('$PHONE_ID', {}).get('connected', False)"; } #@observer

clock_reached() { [ "$(date +%s)" -ge "$1" ]; } #@observer

# second_mark VAR: set VAR to the next whole second and wait until the clock reaches it. Call it
# right before a restart or drop and pass VAR to peer_connected_since. Syncthing reports startedAt
# in whole seconds, so a connection set up before the mark has startedAt <= VAR - 1 and any
# connection set up after the trigger has startedAt >= VAR.
second_mark() {
  local mark
  mark=$(( $(date +%s) + 1 ))
  wait_for 3 "the clock reaches the next second" clock_reached "$mark"
  printf -v "$1" '%s' "$mark"
}

# peer_connected_since <second_mark>: the peer has a connection to the phone that it set up after
# the mark. The peer keeps a stale connection until it notices the drop, so only a newer one
# proves the phone is back. The peer runs on this host, so both use the host clock (a fraction
# in startedAt, if any, is cut to microseconds for fromisoformat).
peer_connected_since() { #@observer
  local out
  out="$(peer GET /rest/system/connections)" || return 2
  python3 -I -c '
import datetime, json, re, sys
try:
    c = json.loads(sys.argv[3])["connections"].get(sys.argv[1], {})
    if not c.get("connected"):
        print("not connected")
        sys.exit(1)
    started = re.sub(r"(\.\d{6})\d+", r"\1", c["startedAt"])
    t = datetime.datetime.fromisoformat(started).timestamp()
    print("connection started at " + c["startedAt"])
    sys.exit(0 if t >= int(sys.argv[2]) else 1)
except Exception as e:
    print(f"{type(e).__name__}: {e}")
    sys.exit(2)' "$PHONE_ID" "$1" "$out"
}

# files_listed: every peer entry and the expected sizes are on the Files screen.
files_listed() { #@observer
  local entry name size
  ui_dump || return
  cp -- "$OUT/ui-texts.txt" "$OUT/files-texts.txt"
  for entry in "${PEER_FILES[@]}"; do
    name="${entry%:*}"
    # The transfer cases check the second large file separately.
    [[ "$name" == "Big resume.mkv" ]] && continue
    [[ "$name" == */* ]] && name="${name%%/*}"
    ui has "$name" || return
  done
  for size in "67.1 MB" "200 KB" "1 KB" "10 B"; do
    grep -q "^$size" "$OUT/files-texts.txt" || return 1
  done
}

series_listed() { #@observer
  ui_dump || return
  ui has "Episode 01.mkv" && ui has "Episode 02.mkv" || return
  grep -q '^16 MB' "$OUT/ui-texts.txt" && grep -q '^32 MB' "$OUT/ui-texts.txt"
}

# sync_bar_shows_free_space: the idle Sync bar's hint is "<size> free on device", which a failure
# replaces with its own text.
sync_bar_shows_free_space() { #@observer
  ui_dump || return
  grep -Eq '^[0-9.,]+ [KMGT]?B free on device$' "$OUT/ui-texts.txt"
}

offer_shown() { ui_dump || return; ui has "Accept" && ui has "$FOLDER_LABEL"; } #@observer

# Discovery and relays set to Off: one restart, Syncthing's options say so, and the peer at its
# static address connects again.
network_servers_off() {
  wait_for 20 "Files screen" ui_has "Settings"
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Discovery and relays"
  tap "Discovery and relays"
  wait_for 20 "Discovery and relays screen" ui_has "Public servers"
  tap "Off"
  local starts restart
  probe_cursor
  starts=$(probe_value "d['engine']['starts']")
  second_mark restart
  tap "Save"
  wait_for 30 "Syncthing restarted with the new servers" probe_holds "d['engine']['starts'] > $starts and d['engine']['running']"
  wait_for 30 "global discovery, relays and STUN off" phone_holds /rest/config/options \
    "not d['globalAnnounceEnabled'] and not d['relaysEnabled'] and d['stunServers'] in ([], [''])"
  wait_for 60 "a new connection at the static address" peer_connected_since "$restart"
  probe_cursor
  probe_expect "Syncthing restarted once for one change" "d['engine']['starts'] == $starts + 1"
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Settings shows Off" ui_has "Discovery and relays"
  adb shell input keyevent KEYCODE_BACK
  check "Discovery and relays Off: one restart, discovery, relays and STUN off, the peer reconnects"
}

# deselect_with_dialog <row>: an on-device entry asks before its local copy goes.
deselect_with_dialog() {
  tap_switch "$1"
  wait_for 15 "remove confirmation for $1" ui_has "Remove from device?"
}

removal_settled() { #@observer
  library_regular_files >"$OUT/removal-library.txt" || return 2
  device_read "run-as $PKG cat files/catalogue.json" >"$OUT/removal-catalogue.json" || return 2
  device_read "run-as $PKG cat files/selection.json" >"$OUT/removal-selection.json" || return 2
  [ ! -s "$OUT/removal-library.txt" ] || return 1
  json_holds "d['folders'] == {}" "$(cat "$OUT/removal-catalogue.json")" || return
  json_holds "d.get('removing', {}) == {}" "$(cat "$OUT/removal-selection.json")"
}

deselect_cases() {
  # A partial download mid-Sync: the part goes, the job ends without a failure.
  local ends
  wait_for 25 "Sync available for Series" ui_enabled "Sync"
  probe_cursor
  ends=$(probe_value "d['job']['ends']")
  hold_transfer
  tap "Sync"
  wait_for 25 "UIDT starts for Series" uidt_running
  wait_for 25 "Series stages a part" has_part
  pause_peer
  tap_switch "Series"
  wait_for 15 "the Series switch turns off" not ui_checked "Series"
  wait_for 30 "the Sync job ends after the deselect" not uidt_running
  wait_for 20 "the app reports the end of the Series job" probe_holds "d['job']['ends'] > $ends"
  probe_expect "deselecting during a Sync ended the job with a failure" "not d['job']['result'].startswith('Failed')"
  # The idle bar shows the free space where it would show a failure.
  wait_for 20 "the Sync bar shows the free space, not a failure" sync_bar_shows_free_space
  wait_for 20 "the part of the deselected folder is gone" not has_part
  wait_for 10 "no deselected episode remains" not library_has "Episode 01.mkv"
  wait_for 10 "no deselected episode remains" not library_has "Episode 02.mkv"
  open_peer_gate
  wait_for 45 "the peer reconnects after deselect" peer_connected
  check "deselecting a folder mid-Sync removes its parts and copies and ends the job without a failure"

  # On-device files ask first; then the copy, its catalogue entry and its space go.
  deselect_with_dialog "Big video.mkv"
  transfer_screenshot deselect-confirm
  tap "Remove"
  wait_for 20 "Big video.mkv removed" not library_has "Big video.mkv"
  transfer_screenshot deselect-done
  deselect_with_dialog "Big resume.mkv"
  tap "Remove"
  wait_for 20 "Big resume.mkv removed" not library_has "Big resume.mkv"
  # The catalogue entry and the removal journal are cleared after the file is gone.
  wait_for 20 "no file under files/library, an empty catalogue and removal journal (see .build/e2e/removal-*)" \
    removal_settled
  check "deselecting on-device files asks first and leaves no file under files/library, an empty catalogue and journal"
}

# Files at page-size boundaries arrive byte for byte; deselecting the folder removes them again.
sizes_case() {
  local starts ends size
  wait_for 25 "the previous transfer has left the Sync bar" ui_has "Sync"
  tap_switch "Sizes"
  wait_for 25 "Sync enabled for Sizes" ui_enabled "Sync"
  # Seven small files can finish between two looks at the job, so the probe's counters, taken
  # before the tap, show that this Sync job started and ended.
  probe_cursor
  starts=$(probe_value "d['job']['starts']")
  ends=$(probe_value "d['job']['ends']")
  tap "Sync"
  wait_for 30 "the Sync job for Sizes starts" probe_holds "d['job']['starts'] > $starts"
  for size in "${SIZES[@]}"; do
    wait_for 60 "Sizes/$size.bin matches the peer" matches_peer_file "Sizes/$size.bin"
  done
  wait_for 30 "the Sync job for Sizes ends" probe_holds "d['job']['ends'] > $ends"
  probe_expect "the Sync of Sizes finished with every file" "d['job']['result'] == 'Finished(files=${#SIZES[@]})'"
  check "files of ${SIZES[*]} bytes arrive with the peer's SHA-256"
  deselect_with_dialog "Sizes"
  tap "Remove"
  wait_for 20 "no file under files/library, an empty catalogue and removal journal after Sizes" removal_settled
  check "deselecting Sizes removes its files"
}

# ---------------------------------------------------------------- VLC stage (E2E_VLC_APK)
VLC=org.videolan.vlc
CLIP="Colour clip.avi"
RAW="$OUT/frame.raw"

# The dumps are read whole before grep: under pipefail, grep -m1 or -q closing the pipe early
# fails the pipeline with SIGPIPE on dumpsys, whatever matched.
# top_activity: the resumed activity, from a complete dump; false when that dump shows none.
top_activity() { #@observer
  local dump
  dump="$(device_dump 'dumpsys activity activities')" || return 2
  if [[ "$dump" != "ACTIVITY MANAGER ACTIVITIES"* ]]; then
    printf 'unexpected activity dump: %s\n' "${dump:0:300}"
    return 2
  fi
  grep -m1 -E '(topResumedActivity|mResumedActivity)[=:][[:blank:]]*ActivityRecord\{' <<<"$dump" || return 1
}
# focused_window: FOCUS is the focused window. It runs in this shell, not in $(...), so its die
# ends the run. A system "isn't responding" dialog in focus is answered with Wait (in ui_dump) and
# the answer is unknown; the same dialog for this app fails the run.
FOCUS=
focused_window() { #@observer
  local dump
  FOCUS=
  dump="$(adb shell dumpsys window)" || return 2
  FOCUS="$(grep -m1 'mCurrentFocus=' <<<"${dump//$'\r'/}")" || return 2
  if [[ "$FOCUS" == *"Application Not Responding: "* ]]; then
    [[ "$FOCUS" != *"Application Not Responding: $PKG"* ]] || die "the app is not responding (ANR dialog)"
    ui_dump
    return 2
  fi
}
avoska_on_top() { #@observer
  focused_window || return
  [[ "$FOCUS" == *" $PKG/"* ]]
}

# vlc_playing: VLC is on top with the clip's content URI. If another app also plays video, the
# system "Open with" dialog is answered with VLC, just once.
vlc_playing() { #@observer
  local top activities
  top="$(top_activity)" || return
  if grep -qE 'ResolverActivity|ChooserActivity|intentresolver' <<<"$top"; then
    log "VLC: the system asked which app opens the clip"
    tap "VLC"
    ui_dump && ui has "Just once" && tap "Just once"
    return 1
  fi
  [[ "$top" == *"$VLC/"* ]] || return 1
  activities="$(adb shell dumpsys activity activities)" || return 2
  [[ "$activities" == *"dat=content://$PKG.files/"* ]]
}

FRAME=-1
# FRAME_FROM and FRAME_AT bound the moment of the last capture (epoch seconds, before and after).
FRAME_FROM=0
FRAME_AT=0
frame_index() { #@observer
  FRAME_FROM=$(date +%s)
  adb exec-out screencap >"$RAW" || return 2
  FRAME_AT=$(date +%s)
  FRAME="$(python3 -I "$ROOT/dev/e2e-clip.py" index "$RAW")" || return 2
  [ "$FRAME" -ge 0 ]
}

# seeked_past <colour> <since>: the screen shows a colour that playback alone cannot reach. The
# clip shows one colour per 10 s, so playing from <colour> (captured no earlier than <since>,
# epoch seconds) reaches at most <colour> + 1 + elapsed/10 by the end of this capture; a seek
# must show at least one more. The +1 covers the whole seconds that date +%s drops.
seeked_past() { #@observer
  frame_index || return
  local elapsed=$((FRAME_AT - $2 + 1))
  [ "$FRAME" -ge $(($1 + 2 + elapsed / 10)) ]
}

# VLC's first playback shows player tips with Next and a Close control.
vlc_tips_or_frame() { #@observer
  if ui_dump && { ui has "Close" || ui has "Video player tips" || ui has "Got it"; }; then return 0; fi
  frame_index
}

# vlc_session_playing: VLC's media session reports PLAYING. Its session is new on this first
# open, since VLC was force-stopped after the warm-up.
vlc_session_playing() { #@observer
  local dump
  dump="$(adb shell dumpsys media_session | tr -d '\r')" || return 2
  printf '%s\n' "$dump" >"$OUT/media-session.txt"
  awk -v pkg="package=$VLC" '/package=/{vlc = ($1 == pkg)} vlc && /state=PlaybackState \{state=PLAYING\(3\)/{f=1} END{exit !f}' <<<"$dump"
}

# vlc_first_run_screen: answers one of VLC's first-run screens; false once none is left.
vlc_first_run_screen() { #@observer
  ui_dump || return
  local text
  for text in "Got it" Close Next; do
    # "Got it" is Android's own "Viewing full screen" note, in case the setting did not stop it.
    if ui has "$text"; then
      tap "$text"
      log "VLC: answered '$text' on a first-run screen"
      return 2
    fi
  done
  return 0
}

save_ui() { #@diagnostics
  log_source
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && adb exec-out cat /sdcard/ui.xml >"$OUT/$1" || true
}

dismiss_vlc_first_run() {
  wait_for 30 "VLC shows the clip or its first-run tips" vlc_tips_or_frame
  wait_for 30 "VLC's first-run screens are answered" vlc_first_run_screen
  if ! wait_until 30 "VLC plays the clip" vlc_session_playing; then
    save_ui vlc-first-run-ui.xml
    die "VLC did not start playing the clip after its first-run screens (see .build/e2e/vlc-first-run-ui.xml and media-session.txt)"
  fi
  wait_until 20 "a colour of the clip on screen" frame_index ||
    die "VLC plays the clip but no colour of it is on screen (see .build/e2e/frame.raw)"
}

# subtitle_sample: one capture of the video's lower third; true after the 8th. The wait primitive
# spaces the samples about a second apart, since VLC's controls fade out meanwhile. SUBTITLE_BEST
# is the most near-white pixels seen: an observation, never a failure.
SUBTITLE_BEST=0
SUBTITLE_SAMPLES=0
subtitle_sample() { #@observer
  local n
  adb exec-out screencap >"$RAW" && n="$(python3 -I "$ROOT/dev/e2e-clip.py" subtitle "$RAW")" || return 2
  SUBTITLE_SAMPLES=$((SUBTITLE_SAMPLES + 1))
  if ((n > SUBTITLE_BEST)); then SUBTITLE_BEST=$n; fi
  ((SUBTITLE_SAMPLES >= 8))
}
subtitle_pixels() {
  SUBTITLE_BEST=0
  SUBTITLE_SAMPLES=0
  wait_until 30 "8 samples of the subtitle area" subtitle_sample || true
}

open_clip() {
  tap "$CLIP"
  wait_for 120 "VLC opens the clip from a content URI" vlc_playing
}

# VLC's font cache lies in its private data, which only root reads (the emulator image is
# userdebug). vlc_cache_walk enters VLC's data directory as root and walks down to the cache
# directory, listing each level, and prints one verdict last: AVOSKA-DENIED (a level could not be
# entered or listed, or there is no root), AVOSKA-ABSENT (a listed level lacks the next one: not
# created yet) or AVOSKA-LISTED after the cache directory's listing. The device script travels
# base64-encoded, so no quoting reaches the device's shell.
vlc_cache_walk() {
  local script
  script="$(base64 -w0 <<SH
exec 2>&1
[ "\$(id -u)" = 0 ] || { echo "AVOSKA-DENIED no root: \$(id)"; exit 0; }
cd /data/data/$VLC && ls -a >/dev/null || { echo "AVOSKA-DENIED /data/data/$VLC"; exit 0; }
for c in app_vlc .cache fontconfig; do
  names="\$(ls -a)" || { echo "AVOSKA-DENIED \$PWD"; exit 0; }
  printf '%s\n' "\$names" | grep -qxF "\$c" || { echo "AVOSKA-ABSENT \$PWD/\$c"; exit 0; }
  cd "\$c" && ls -a >/dev/null || { echo "AVOSKA-DENIED \$PWD/\$c"; exit 0; }
done
ls -l && echo AVOSKA-LISTED || echo "AVOSKA-DENIED \$PWD"
SH
)"
  adb shell "echo $script | base64 -d | su 0 sh" 2>&1
}
# vlc_root_access: before the wait, root enters and lists VLC's data directory; anything else ends
# the run with the capability error.
vlc_root_access() {
  local out
  out="$(vlc_cache_walk)" || true
  out=${out//$'\r'/}
  [[ "${out##*$'\n'}" == AVOSKA-ABSENT* || "${out##*$'\n'}" == AVOSKA-LISTED ]] ||
    die "the VLC stage needs a root shell that enters and lists VLC's private data (userdebug image): $out"
}
VLC_FONT_CACHE=
vlc_font_cache_built() { #@observer
  local out
  out="$(vlc_cache_walk)" || { printf '%s\n' "$out"; return 2; }
  out=${out//$'\r'/}
  case $out in
    *AVOSKA-ABSENT*) return 1 ;;
    *AVOSKA-LISTED) ;;
    *AVOSKA-DENIED*) die "could not read VLC's font cache directory: $out" ;;
    *) printf '%s\n' "$out"; return 2 ;;
  esac
  # fontconfig writes the cache under a temporary name and renames it when it is complete.
  out="$(grep -E '[.]cache-[0-9]+$' <<<"$out")" || return 1
  VLC_FONT_CACHE=$out
}

vlc_stage() {
  [ -n "${E2E_VLC_APK:-}" ] || return 0
  ADB_TIMEOUT=300 adb install -r "$E2E_VLC_APK" >/dev/null
  adb shell pm grant "$VLC" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  local package version
  package="$(adb shell dumpsys package "$VLC" | tr -d '\r')"
  version="$(grep -m1 versionName <<<"$package" || true)"
  log "VLC: ${version// /}"
  # On its first start VLC builds a font cache before it opens any media; on a slow runner that
  # took 49 s. A launcher start builds it and keeps it on disk, outside the playback waits.
  vlc_root_access
  adb shell am start -W -n "$VLC/.StartActivity" >/dev/null
  wait_for 120 "VLC builds its font cache on its first start" vlc_font_cache_built
  log "VLC: font cache $VLC_FONT_CACHE"
  adb shell am force-stop "$VLC"
  # Offline mode was left on: turn it off and reconnect.
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Offline mode"
  local restart
  second_mark restart
  tap_switch "Offline mode"
  wait_for 20 "Offline mode is off" not ui_checked "Offline mode"
  adb shell input keyevent KEYCODE_BACK
  wait_for 90 "a new connection after offline mode" peer_connected_since "$restart"
  wait_for 30 "Clips folder" ui_has "Clips"
  tap "Clips"
  wait_for 20 "Clips folder content" ui_has "$CLIP"
  tap_switch "Colour clip.srt"
  wait_for 25 "Sync available for the subtitles" ui_enabled "Sync"
  tap "Sync"
  wait_for 60 "subtitles on the device" library_has "Colour clip.srt"
  wait_for 30 "the subtitle Sync has ended" not uidt_running

  # The first open downloads the clip, then opens it; it also meets VLC's first-run tips.
  open_clip
  check "tapping a video not on the device downloads it and opens it in VLC through content://$PKG.files"
  dismiss_vlc_first_run
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Back returns to Avoska" avoska_on_top

  open_clip
  wait_until 20 "a colour of the clip on screen" frame_index || die "no colour of the clip on screen"
  local i0 t0
  i0=$FRAME
  t0=$FRAME_FROM
  transfer_screenshot vlc-playing
  check "VLC plays the clip (colour $i0)"
  # Each fast forward jumps several seconds; four of them outrun playback by more than one colour.
  for _ in 1 2 3 4; do adb shell input keyevent KEYCODE_MEDIA_FAST_FORWARD; done
  wait_until 8 "the screen shows a colour past playback" seeked_past "$i0" "$t0" ||
    die "VLC did not seek: colour $i0 at $t0, last $FRAME at $FRAME_AT, which playback alone explains"
  transfer_screenshot vlc-after-seek
  local session position
  session="$(adb shell dumpsys media_session | tr -d '\r')" || true
  position="$(grep -m1 -oE 'position=[0-9]+' <<<"$session" || true)"
  log "VLC media session: $position"
  check "VLC seeks forward (colour $i0 to $FRAME in $((FRAME_AT - t0)) s, more than playback covers)"
  local clipdata extra
  subtitle_pixels
  clipdata=$SUBTITLE_BEST
  transfer_screenshot vlc-subtitles-clipdata
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Back returns to Avoska" avoska_on_top
  check "Back from VLC returns to Avoska"

  adb shell run-as "$PKG" touch files/debug-subtitles-extra
  open_clip
  wait_until 20 "a colour of the clip on screen" frame_index || die "no colour of the clip on screen"
  subtitle_pixels
  extra=$SUBTITLE_BEST
  transfer_screenshot vlc-subtitles-extra
  adb shell input keyevent KEYCODE_BACK
  adb shell run-as "$PKG" rm files/debug-subtitles-extra
  wait_for 20 "Back returns to Avoska" avoska_on_top
  log "SUBTITLES clip data: $clipdata near-white pixels in the video's lower third ($( ((clipdata >= 200)) && echo shown || echo not shown))"
  log "SUBTITLES subtitles_location extra: $extra near-white pixels ($( ((extra >= 200)) && echo shown || echo not shown))"
}

# ---------------------------------------------------------------- device setup
booted() { #@observer
  local v
  v="$(adb shell getprop sys.boot_completed)" || return 2
  [ "${v//$'\r'/}" = 1 ]
}
screen_awake() { #@observer
  local power
  power="$(adb shell dumpsys power)" || return 2
  [[ "$power" == *"mWakefulness=Awake"* ]]
}

# setting <namespace> <key> <value> [optional]: sets an Android setting and reads it back. An
# optional setting that does not hold is logged; any other fails the run.
setting() {
  local got
  adb shell settings put "$1" "$2" "$3"
  got="$(adb shell settings get "$1" "$2")"
  got=${got//$'\r'/}
  if [ "$got" = "$3" ]; then
    log "device: $1 $2 = $3"
  elif [ "${4:-}" = optional ]; then
    log "device: $1 $2 reads '$got' after setting '$3'; this image does not support it"
  else
    die "device setting $1 $2 reads '$got' after setting '$3'"
  fi
}

night_mode_is() { #@observer
  local mode
  mode="$(adb shell cmd uimode night)" || return 2
  [[ "$mode" == *"Night mode: $1"* ]]
}

device_setup() {
  wait_for 600 "the emulator has booted" booted
  local scale
  for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    setting global "$scale" 0
  done
  # Awake on any power source, so the screen never sleeps during a run.
  setting global stay_on_while_plugged_in 7
  # VLC plays full screen; Android would cover it with a one-time "Viewing full screen" note.
  setting secure immersive_mode_confirmations confirmed
  # Asks Android to hide crash and "isn't responding" dialogs; ui_dump and focused_window answer
  # one that still shows.
  setting global hide_error_dialogs 1 optional
  setting global sysui_demo_allowed 1
  adb shell input keyevent KEYCODE_WAKEUP
  wait_for 20 "the screen is on" screen_awake
  adb shell wm dismiss-keyguard
  adb shell cmd uimode night no
  wait_for 10 "night mode is off" night_mode_is no
}

PHONE_ID=

selection_has() { device_json_holds files/selection.json "'''$1''' in str(d)"; } #@observer

peer_sees_phone_complete() { #@observer
  local out
  out="$(peer GET "/rest/db/completion?folder=$FOLDER_ID&device=$PHONE_ID")" || return 2
  printf '%s\n' "$out" >"$OUT/peer-completion.json"
  json_holds "d['completion'] == 100 and d['needBytes'] == 0" "$out"
}

# The phone's database: nothing local, nothing needed, every peer file known.
phone_db_empty() { #@observer
  local rc=0
  PHONE_STATUS="$(phone GET "/rest/db/status?folder=$FOLDER_ID")" || rc=$?
  [ "$rc" = 0 ] || return "$rc"
  json_holds "d['globalFiles'] == $PEER_FILE_COUNT and d['localBytes'] == 0 and d['needBytes'] == 0 and d['state'] == 'idle'" "$PHONE_STATUS"
}

device_main() {
  device_setup
  log "device: $(adb shell getprop ro.build.fingerprint | tr -d '\r')"
  log "device: ABI $(adb shell getprop ro.product.cpu.abi | tr -d '\r'), PAGE_SIZE $(adb shell getconf PAGE_SIZE | tr -d '\r'), kernel $(adb shell uname -r | tr -d '\r')"
  adb uninstall "$PKG" >/dev/null 2>&1 || true
  ADB_TIMEOUT=300 adb install -t "$APK" >/dev/null
  check "debug APK installed"
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
  local demo=(am broadcast -a com.android.systemui.demo -e command)
  adb shell "${demo[@]}" enter >/dev/null
  adb shell "${demo[@]}" clock -e hhmm 1200 >/dev/null
  adb shell "${demo[@]}" notifications -e visible false >/dev/null
  start_log_record
  crash_interval_start

  # 1. Syncthing starts inside the installed app.
  open_app
  wait_for 60 "Syncthing started in the app" probe_holds "d['engine']['running'] and d['engine']['deviceId']"
  PHONE_ID=$(probe_value "d['engine']['deviceId']")
  check "Syncthing started in-process, phone device ID $PHONE_ID"
  # libgojni.so is stored uncompressed and mapped straight from base.apk, so its name is not in
  # /proc/pid/maps: look for a base.apk mapping whose file offset lies inside the library's bytes
  # in the APK (GOJNI_RANGE, computed on the host).
  local pid maps
  pid="$(adb shell pidof "$PKG" | tr -d '\r')"
  adb shell run-as "$PKG" cat "/proc/$pid/maps" | tr -d '\r' >"$OUT/maps.txt"
  maps="$(python3 -I - "$OUT/maps.txt" "$GOJNI_RANGE" <<'PY'
import sys
start, end = map(int, sys.argv[2].split(":"))
for line in open(sys.argv[1]):
    f = line.split()
    if len(f) >= 6 and f[5].endswith("/base.apk") and start <= int(f[2], 16) < end:
        print(line.strip())
        break
PY
)"
  [ -n "$maps" ] || die "libgojni.so (base.apk bytes $GOJNI_RANGE) is not mapped in the app process"
  log "maps: $maps"
  check "libgojni.so mapped in the app process from base.apk (pid $pid)"

  # 2. The peer adds the phone and shares its folder with it.
  peer PUT "/rest/config/devices/$PHONE_ID" "{\"deviceID\":\"$PHONE_ID\",\"name\":\"e2e phone\",\"addresses\":[\"dynamic\"]}" >/dev/null
  peer PATCH "/rest/config/folders/$FOLDER_ID" "{\"devices\":[{\"deviceID\":\"$PEER_ID\"},{\"deviceID\":\"$PHONE_ID\"}]}" >/dev/null
  check "peer shares '$FOLDER_LABEL' with the phone"

  # 3. Pairing through the app's UI: first launch shows Add a device.
  wait_for 30 "Add a device screen" ui_has "Add device"
  type_device_id "$PEER_ID"
  # Enter is the field's Done action, which adds the device like the Add device button (the
  # keyboard may cover the button).
  adb shell input keyevent KEYCODE_ENTER
  wait_for 30 "phone config has the peer" phone_has_peer
  check "peer device added through the app UI (Add a device screen)"
  # The emulator dials the configured host address; no discovery runs on the peer.
  phone PATCH "/rest/config/devices/$PEER_ID" "{\"addresses\":[\"tcp://$PEER_BEP\"]}" >/dev/null || die "could not set the peer address"
  check "static peer address tcp://$PEER_BEP set on the phone (adb shell, REST)"
  wait_for 90 "phone connected to the peer" peer_connected
  check "phone and peer connected"

  # 4. The folder offer appears and is accepted in the app.
  wait_for 60 "folder offer with the label '$FOLDER_LABEL' on screen" offer_shown
  check "folder offer shown on the Connect a folder screen"
  if [ "$SCREENSHOTS" = 1 ]; then screenshot folder-offer; fi
  tap "Accept"
  wait_for 60 "Files screen lists the peer's files" ui_has "Big video.mkv"
  wait_for 20 "Files screen lists every peer entry with its size (see .build/e2e/files-texts.txt)" files_listed
  check "Files screen shows the peer names and sizes, including special characters"
  if [ "$SCREENSHOTS" = 1 ]; then screenshot files; fi
  tap "Series"
  wait_for 20 "Series folder lists both episodes with their sizes" series_listed
  check "subdirectory Series lists both episodes and their sizes"
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Files screen after Back" ui_has "Notes.pdf"

  # 5. Accepting downloaded nothing; the folder is receive-only with `*` ignores.
  wait_for 30 "phone folder is receive-only" phone_holds "/rest/config/folders/$FOLDER_ID" "d['type'] == 'receiveonly'"
  wait_for 30 "phone folder ignores *" phone_holds "/rest/db/ignores?folder=$FOLDER_ID" "d['ignore'] == ['*']"
  check "phone folder: receive-only, ignores [*]"

  # Select one file: the intent is stored, nothing is armed or downloaded.
  tap_switch "Notes.pdf"
  wait_for 20 "Notes.pdf switch turns on" ui_checked "Notes.pdf"
  wait_for 20 "selection stored in files/selection.json" selection_has "Notes.pdf"
  check "selecting Notes.pdf stored the intent in files/selection.json: $(cat "$OUT/selection.json")"
  wait_for 20 "the phone's database is idle with every peer file and no local or needed bytes" phone_db_empty
  json "'globalFiles=%s globalBytes=%s localFiles=%s localBytes=%s needFiles=%s needBytes=%s state=%s' % (d['globalFiles'], d['globalBytes'], d['localFiles'], d['localBytes'], d['needFiles'], d['needBytes'], d['state'])" <<<"$PHONE_STATUS" | tee -a "$OUT/result.txt" >/dev/null
  local files
  files="$(device_read "run-as $PKG find files/folders -type f")" || die "could not read the app folder inventory"
  log "files under files/folders: ${files//$'\n'/, }"
  [[ "$files" =~ ^files/folders/$FOLDER_ID-[0-9a-f]{12}/\.stignore$ ]] || die "unexpected files in the app's folder directory"
  check "nothing downloaded: phone has $PEER_FILE_COUNT global files, 0 local bytes, need 0; only .stignore on disk"
  # The peer learns the phone's state from its next index update.
  wait_for 30 "the peer sees the phone at 100% (see .build/e2e/peer-completion.json)" peer_sees_phone_complete
  log "peer's view of the phone: $(json "'completion=%s needItems=%s needBytes=%s' % (d['completion'], d['needItems'], d['needBytes'])" <"$OUT/peer-completion.json")"
  check "peer sees the phone at 100% with nothing needed"

  transfer_cases
  deselect_cases
  sizes_case

  # 6. Leaving the screen stops Syncthing; coming back starts it again.
  local xy restart starts stops t0
  probe_cursor
  stops=$(probe_value "d['engine']['stops']")
  device_millis t0
  go_home
  wait_for 20 "Syncthing stopped after HOME" probe_holds "d['engine']['stops'] > $stops"
  stop_within "$t0" HOME
  wait_for 30 "REST closed in the background" not phone_rest_answers
  wait_for 30 "peer sees the phone disconnected" not peer_connected
  pid="$(adb shell pidof "$PKG" | tr -d '\r')" || pid=
  [ -z "$pid" ] || log "app process still alive in the background (pid $pid), Syncthing stopped"
  check "app in background: Syncthing stopped, REST API closed, peer sees the phone disconnected"
  probe_cursor
  starts=$(probe_value "d['engine']['starts']")
  second_mark restart
  open_app
  wait_for 30 "Syncthing started again" probe_holds "d['engine']['starts'] > $starts and d['engine']['running']"
  wait_for 60 "a new connection after the return" peer_connected_since "$restart"
  check "app visible again: Syncthing restarted and reconnected"
  network_servers_off

  # 7. Offline mode: Syncthing stops and stays stopped.
  wait_for 20 "Files screen" ui_has "Settings"
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Offline mode"
  wait_for 15 "the Offline mode switch" located switch "Offline mode"
  xy=$XY
  probe_cursor
  stops=$(probe_value "d['engine']['stops']")
  device_millis t0
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $xy
  wait_for 20 "Syncthing stopped in offline mode" probe_holds "d['engine']['stops'] > $stops"
  stop_within "$t0" "offline mode"
  wait_for 30 "REST closed in offline mode" not phone_rest_answers
  # The peer notices the closed connection on its own schedule.
  wait_for 30 "peer sees the phone disconnected in offline mode" not peer_connected
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Files screen in offline mode" ui_has "Offline mode"
  check "offline mode: Syncthing stopped and stays stopped, Files status says Offline mode"

  # 8. Offline mode survives the process: a cold start stays offline.
  local boot
  probe_cursor
  boot=$(probe_value "d['boot']")
  adb shell am force-stop "$PKG"
  open_app
  wait_for 20 "Files screen after a cold start" ui_has "Offline mode"
  # The engine reports each evaluation of its session inputs before it acts on it. Once it has
  # evaluated visible and offline with no decision to start in this process, Syncthing has not
  # started and does not start while offline mode stays on.
  wait_for 20 "the new process's engine sees the app visible in offline mode and never decided to start Syncthing" \
    probe_holds "d['boot'] != '$boot' and d['session']['visible'] and d['session']['offline'] and d['session']['startDecisions'] == 0 and d['engine']['starts'] == 0"
  check "offline mode survives a process restart: Syncthing not started, Files says Offline mode"

  refute "the app crashed (see .build/e2e/crash.txt)" app_crashed
  check "no crash in the crash buffer"
  vlc_stage
  refute "the app crashed during the VLC stage (see .build/e2e/crash.txt)" app_crashed
  adb shell "${demo[@]}" exit >/dev/null
  log "E2E PASSED"
}

# refute <message> <observer...>: a negative claim at a barrier the caller has reached. The run
# fails if the observer holds or cannot observe. dev/lint-e2e.sh counts each use as a one-shot
# read, until gates and the state probe replace them.
refute() {
  local what=$1 rc=0
  shift
  "$@" >"$OUT/refute-last.txt" 2>&1 || rc=$?
  case $rc in
    0) die "$what" ;;
    1) return 0 ;;
    *) die "could not observe whether: $what (status $rc)" ;;
  esac
}

if [ "${1:-}" = --device ]; then
  save_diagnostic() { #@diagnostics
    log_source
    local name=$1 tmp
    shift
    if tmp="$(mktemp "$OUT/.diagnostic.XXXXXX")"; then
      if "$@" >"$tmp" && mv -- "$tmp" "$OUT/$name"; then
        return 0
      fi
      unlink -- "$tmp" || true
    fi
    log "Could not collect $name" || true
  }

  # Collect diagnostics before the broker or the emulator action tears the device down.
  save_device_diagnostics() { #@diagnostics
    log_source
    local screenshot=failure.png
    [ "$1" != 0 ] || screenshot=final.png
    save_diagnostic "$screenshot" adb exec-out screencap -p
    save_diagnostic logcat.txt adb logcat -d
    [ -z "${LOGCAT_PID:-}" ] || kill "$LOGCAT_PID" 2>/dev/null || true
    save_diagnostic activities.txt adb shell dumpsys activity activities
    save_diagnostic windows.txt adb shell dumpsys window
  }
  trap 'save_device_diagnostics $?' EXIT
  device_main
  exit
fi

# ---------------------------------------------------------------- host part

SCREENSHOTS=0
[ "${1:-}" = --screenshots ] && SCREENSHOTS=1
DEVICE_TOOL=android-broker
if [ "${E2E_CONNECTED:-0}" = 1 ]; then DEVICE_TOOL=adb; fi
for tool in "$DEVICE_TOOL" curl python3 go; do
  command -v "$tool" >/dev/null || { printf '%s is required\n' "$tool" >&2; exit 1; }
done
[ "$SCREENSHOTS" = 0 ] || command -v convert >/dev/null || { printf 'convert (ImageMagick) is required for --screenshots\n' >&2; exit 1; }
# This directory contains only artifacts and fixtures generated by this check.
python3 -I - "$ROOT" <<'PY'
from pathlib import Path
from shutil import rmtree
import sys

build = Path(sys.argv[1]) / ".build"
out = build / "e2e"
if build.is_symlink() or out.is_symlink():
    sys.exit("Refusing to clean a symlinked e2e output path")
if out.exists():
    rmtree(out)
PY
mkdir -p "$OUT/screens" "$OUT/peer"
start=$(date +%s)
log "e2e: preparing the app and peer ($DEVICE_TOOL)"

if [ "$DEVICE_TOOL" = adb ]; then
  adb get-state >/dev/null || die "connect an emulator and select it with ANDROID_SERIAL"
  HOST_IP="${E2E_HOST_IP:-10.0.2.2}"
else
  HOST_IP="${E2E_HOST_IP:-$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')}"
fi
[ -n "$HOST_IP" ] || { printf 'could not find the host address; set E2E_HOST_IP\n' >&2; exit 1; }
BIND_IP="$HOST_IP"
if [ "$DEVICE_TOOL" = adb ] && [ "$HOST_IP" = 10.0.2.2 ]; then BIND_IP=127.0.0.1; fi

cd "$ROOT"
./gradlew --console=plain "${AVOSKA_GRADLE_INFO:--q}" --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} assembleDebug
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
# Byte range of the x86_64 bridge library inside the APK, start:end, for the maps check.
GOJNI_RANGE="$(python3 -I - "$APK" <<'PY'
import struct, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z, open(sys.argv[1], "rb") as f:
    info = z.getinfo("lib/x86_64/libgojni.so")
    f.seek(info.header_offset)
    name_len, extra_len = struct.unpack("<HH", f.read(30)[26:30])
    start = info.header_offset + 30 + name_len + extra_len
    print(f"{start}:{start + info.compress_size}")
PY
)"
(cd engine && go test -c -tags noassets -o "$OUT/peer.test" .)

# The peer: the harness test binary in helper mode, i.e. stock Syncthing from the pinned module,
# with discovery, relays, NAT, usage and crash reporting off.
free_ports() {
  python3 -I -c '
import socket
with socket.socket() as gui, socket.socket() as bep:
    gui.bind(("127.0.0.1", 0))
    bep.bind(("127.0.0.1", 0))
    print(gui.getsockname()[1], bep.getsockname()[1])
'
}
PEER_RUN="$(mktemp -d "$OUT/peer/run.XXXXXX")"
peer_pid=
cleanup_peer() {
  if [ -n "${gate_pid:-}" ]; then
    kill "$gate_pid" 2>/dev/null || true
    wait "$gate_pid" 2>/dev/null || true
  fi
  if [ -n "$peer_pid" ]; then
    kill "$peer_pid" 2>/dev/null || true
    wait "$peer_pid" 2>/dev/null || true
  fi
  python3 -I -c 'from shutil import rmtree; import sys; rmtree(sys.argv[1])' "$PEER_RUN"
  waits_summary >"$OUT/waits-summary.txt" || true
  cat "$OUT/waits-summary.txt"
}
trap cleanup_peer EXIT
PEER_HOME="$PEER_RUN/home"
PEER_DIR="$PEER_RUN/folder"
ports="$(free_ports)"
read -r gui_port bep_port <<<"$ports"
PEER_GUI="127.0.0.1:$gui_port"
PEER_LISTEN="127.0.0.1:$bep_port"
PEER_KEY="$(python3 -I -c 'import secrets; print(secrets.token_hex(16))')"
mkdir -p "$PEER_HOME" "$PEER_DIR/.stfolder"
for entry in "${PEER_FILES[@]}"; do
  name="${entry%:*}"
  mkdir -p "$(dirname "$PEER_DIR/$name")"
  head -c "${entry##*:}" /dev/urandom >"$PEER_DIR/$name"
done
PEER_FILE_COUNT=${#PEER_FILES[@]}
if [ -n "${E2E_VLC_APK:-}" ]; then
  [ -f "$E2E_VLC_APK" ] || { printf 'E2E_VLC_APK: no file %s\n' "$E2E_VLC_APK" >&2; exit 1; }
  # A colour-coded clip and its subtitles, generated rather than committed.
  python3 -I "$ROOT/dev/e2e-clip.py" make "$PEER_DIR/Clips"
  PEER_FILE_COUNT=$((PEER_FILE_COUNT + 2))
fi
cat >"$PEER_HOME/config.xml" <<EOF
<configuration version="52">
    <gui enabled="true" tls="false">
        <address>$PEER_GUI</address>
        <apikey>$PEER_KEY</apikey>
    </gui>
    <options>
        <listenAddress>tcp://$PEER_LISTEN</listenAddress>
        <globalAnnounceEnabled>false</globalAnnounceEnabled>
        <localAnnounceEnabled>false</localAnnounceEnabled>
        <relaysEnabled>false</relaysEnabled>
        <natEnabled>false</natEnabled>
        <urAccepted>-1</urAccepted>
        <crashReportingEnabled>false</crashReportingEnabled>
        <autoUpgradeIntervalH>0</autoUpgradeIntervalH>
        <startBrowser>false</startBrowser>
    </options>
</configuration>
EOF
ENGINE_HELPER_HOME="$PEER_HOME" "$OUT/peer.test" -test.run='^$' >"$OUT/peer.log" 2>&1 &
peer_pid=$!
wait_for 60 "peer REST API" peer_up
PEER_ID="$(peer GET /rest/system/status | json "d['myID']")"
peer PATCH "/rest/config/devices/$PEER_ID" '{"name":"Test computer"}' >/dev/null
peer PUT "/rest/config/folders/$FOLDER_ID" "{\"id\":\"$FOLDER_ID\",\"label\":\"$FOLDER_LABEL\",\"path\":\"$PEER_DIR\",\"type\":\"sendreceive\",\"fsWatcherEnabled\":false}" >/dev/null
wait_for 60 "peer scanned its folder" peer_scanned
gate_ready() { #@observer
  [ -s "$PEER_RUN/gate" ] || return 2
  read -r relay_port GATE_PORT <"$PEER_RUN/gate" || return 2
}
python3 -I "$ROOT/dev/e2e/peer_gate.py" serve "$BIND_IP" "${PEER_LISTEN##*:}" "$PEER_RUN/gate" >"$OUT/peer-gate.log" 2>&1 &
gate_pid=$!
wait_for 15 "peer gate listens" gate_ready
PEER_BEP="$HOST_IP:$relay_port"
log "peer: device $PEER_ID, listening on tcp://$PEER_BEP, folder '$FOLDER_LABEL' with ${#PEER_FILES[@]} files"

export E2E_TIMEOUT_SCALE="${E2E_TIMEOUT_SCALE:-1}"
export APK GOJNI_RANGE GATE_PORT PEER_ID PEER_KEY PEER_GUI PEER_BEP PEER_DIR OUT SCREENSHOTS PEER_FILE_COUNT
if [ "$DEVICE_TOOL" = adb ]; then
  bash "$ROOT/dev/e2e-emulator.sh" --device
else
  android-broker run --device phone --api "${E2E_API:-36}" --wait 900 -- bash "$ROOT/dev/e2e-emulator.sh" --device
fi

if [ "$SCREENSHOTS" = 1 ]; then
  for png in "$OUT"/screens/*.png; do
    convert "$png" -resize 540x960 -strip -colors 256 "PNG8:$ROOT/docs/design/screenshots/$(basename "$png")"
  done
  log "saved $(find "$OUT/screens" -name '*.png' | wc -l) screenshots in docs/design/screenshots"
fi
log "e2e: exit 0 after $(( $(date +%s) - start ))s"
