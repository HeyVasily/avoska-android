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
# Results: .build/e2e/result.txt; logs and raw screenshots in .build/e2e/.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/e2e"
PKG=app.avoska
FOLDER_ID=e2e-media
FOLDER_LABEL="Test media"
TRANSFER_JOB_ID=71
TRANSFER_NOTIFICATION_ID=710
TRANSFER_SCREENSHOTS="$ROOT/.build/screenshots"

# Files on the peer: name and size in bytes. Sizes are decimal so the app shows round values.
PEER_FILES=(
  "Big video.mkv:67108864"
  "Big resume.mkv:67108864"
  "Notes.pdf:200000"
  "a [b] {c} #d !e.txt:1000"
  "Caf$(printf '\xc3\xa9') menu.txt:10"
  "Series/Episode 01.mkv:2000000"
  "Series/Episode 02.mkv:16000000"
)

log() { printf '%s\n' "$*" | tee -a "$OUT/result.txt"; }
check() { log "CHECK ok: $*"; }
die() {
  log "CHECK FAILED: $*"
  exit 1
}

# wait_for <seconds> <description> <command...>: retries the command every second.
wait_for() {
  local timeout=$1 what=$2 i
  shift 2
  for ((i = 0; i < timeout; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  die "timed out after ${timeout}s waiting for: $what"
}

peer() { # peer <method> <path> [json body]
  local args=(-fsS -X "$1" -H "X-API-Key: $PEER_KEY")
  [ $# -lt 3 ] || args+=(-H 'Content-Type: application/json' -d "$3")
  curl "${args[@]}" "http://$PEER_GUI$2"
}

peer_scanned() {
  peer GET "/rest/db/status?folder=$FOLDER_ID" | json "d['globalFiles'] == $PEER_FILE_COUNT and d['state'] == 'idle'" | grep True >/dev/null
}

json() { python3 -I -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1], {'d': d}))" "$1"; }

# ---------------------------------------------------------------- device part
# The broker sets ANDROID_SERIAL and ADB_SERVER_SOCKET for its lease.

UI_XML="$OUT/ui.xml"

ui_dump() {
  local attempt xy result
  for attempt in 1 2 3; do
    # uiautomator can exit successfully after an idle timeout, leaving the old XML in place.
    if ! result="$(adb shell uiautomator dump /sdcard/ui.xml 2>&1)" || [[ "$result" != *"dumped to: /sdcard/ui.xml"* ]]; then
      printf '%s\n' "$result" >"$OUT/ui-dump-error.txt"
      return 1
    fi
    adb exec-out cat /sdcard/ui.xml >"$UI_XML"
    grep -q "isn&apos;t responding\|isn't responding" "$UI_XML" || return 0
    # The loaded emulator sometimes shows "System UI isn't responding"; wait it out. The same
    # dialog for this app is a failure.
    if grep -q 'Avoska isn' "$UI_XML"; then die "the app is not responding (ANR dialog)"; fi
    log "dismissed a system 'isn't responding' dialog (attempt $attempt)"
    xy="$(ui center Wait)" || return 1
    # shellcheck disable=SC2086 # two numbers
    adb shell input tap $xy
    sleep 2
  done
  return 1
}

# ui <query> <arg>: queries the last dump. "center TEXT" prints the centre of the node whose text
# or content-desc is TEXT; "has TEXT" fails when there is none; "enabled TEXT" also checks whether
# the node is enabled; "texts" prints all texts;
# "switch TEXT" prints the centre of the switch on the same row as TEXT; "checked TEXT" fails
# unless that switch is on.
ui() {
  python3 -I - "$UI_XML" "$@" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, query = sys.argv[1], sys.argv[2]
arg = sys.argv[3] if len(sys.argv) > 3 else ""
nodes = list(ET.parse(path).iter("node"))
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
sys.exit(2)
PY
}

ui_has() { ui_dump && ui has "$1"; }
ui_lacks() { ui_dump && ! ui has "$1"; }
ui_enabled() { ui_dump && ui enabled "$1"; }
paused_for_network() {
  # The notification records the reason when the job stopped. The bar shows the current reason.
  ui_dump && ui has "Sync paused" && ui texts | grep -Fx -e 'Sync is set to Wi-Fi only' -e "$1" >/dev/null
}
renamed_note_hidden() { ui_dump && ! ui has "Updated notes.pdf"; }

# field_text: the text of the first input field in a fresh dump.
field_text() {
  ui_dump || return 1
  python3 -I - "$UI_XML" <<'PY'
import sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.argv[1]).iter("node"):
    if n.get("class") == "android.widget.EditText":
        print(n.get("text") or "")
        break
PY
}

field_is() { [ "$(field_text)" = "$1" ]; }

# type_device_id <id>: types the ID without dashes (the app accepts that) in short chunks and
# checks the field after each one: the emulator's input text drops characters under load.
type_device_id() {
  local raw=${1//-/} attempt typed chunk xy i t
  for attempt in 1 2 3; do
    ui_dump
    xy="$(python3 -I - "$UI_XML" <<'PY'
import re, sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.argv[1]).iter("node"):
    if n.get("class") == "android.widget.EditText":
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PY
)"
    [ -n "$xy" ] || die "no device ID field"
    # shellcheck disable=SC2086 # two numbers
    adb shell input tap $xy
    sleep 2
    # Clear whatever a failed attempt left.
    if [ -n "$(field_text)" ]; then
      adb shell input keyevent KEYCODE_MOVE_END
      for ((i = 0; i < 70; i++)); do adb shell input keyevent KEYCODE_DEL; done
    fi
    typed=""
    for ((i = 0; i < ${#raw}; i += 8)); do
      chunk=${raw:i:8}
      adb shell input text "$chunk"
      typed+=$chunk
      for ((t = 0; t < 20; t++)); do field_is "$typed" && break; sleep 1; done
      field_is "$typed" || break
    done
    if field_is "$raw"; then
      check "typed the peer's device ID into the Add a device field (attempt $attempt)"
      return 0
    fi
    log "typing attempt $attempt left '$(field_text)'"
  done
  die "could not type the device ID"
}

tap() { # tap <text or content-desc>
  local xy
  { ui_dump && xy="$(ui center "$1")"; } || die "no element '$1' on screen"
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $xy
}

tap_switch() { # tap_switch <row text>
  local xy
  { ui_dump && xy="$(ui switch "$1")"; } || die "no switch next to '$1'"
  # shellcheck disable=SC2086
  adb shell input tap $xy
}

# phone <method> <path> [json body]: the phone's own REST API, called from adb shell on the device
# (the REST API listens on the device's loopback). The address and key are read from the debug
# app's private config with run-as, the way an advanced user would edit settings in Syncthing.
phone() {
  local cfg addr key body=${3:-} req
  cfg="$(adb shell run-as "$PKG" cat files/syncthing/config.xml)"
  addr="$(sed -n '/<gui /,/<\/gui>/s:.*<address>\(.*\)</address>.*:\1:p' <<<"$cfg" | head -1)"
  key="$(sed -n '/<gui /,/<\/gui>/s:.*<apikey>\(.*\)</apikey>.*:\1:p' <<<"$cfg" | head -1)"
  [ -n "$addr" ] && [ -n "$key" ] || return 1
  req="$OUT/request.http"
  printf '%s %s HTTP/1.0\r\nHost: %s\r\nX-API-Key: %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s' \
    "$1" "$2" "$addr" "$key" "${#body}" "$body" >"$req"
  adb push "$req" /data/local/tmp/avoska-request.http >/dev/null
  adb shell "nc -w 10 ${addr%:*} ${addr#*:} < /data/local/tmp/avoska-request.http" >"$OUT/response.http" || return 1
  head -1 "$OUT/response.http" | grep ' 200 ' >/dev/null || return 1
  sed '1,/^\r\{0,1\}$/d' "$OUT/response.http"
}

phone_rest_down() { ! phone GET /rest/noauth/health >/dev/null 2>&1; }

logcat_has() { adb logcat -d -s AvoskaEngine:I | grep "$1" >/dev/null; }
started_count() { adb logcat -d -s AvoskaEngine:I | grep -c 'Syncthing started' || true; }
stopped_count() { adb logcat -d -s AvoskaEngine:I | grep -c 'Syncthing stopped in' || true; }
reused_count() { adb logcat -d -s AvoskaEngine:I | grep -Ec 'blocks reused=[1-9][0-9]*' || true; }
# The file can match the peer before the app logs its publication (next progress poll).
reused_since() { [ "$(reused_count)" -gt "$1" ]; }

peer_connected() { peer GET /rest/system/connections | json "d['connections'].get('$PHONE_ID', {}).get('connected', False)" | grep True >/dev/null; }
peer_disconnected() { ! peer_connected; }
phone_has_peer() { phone GET "/rest/config/devices/$PEER_ID"; }
stopped_since() { [ "$(stopped_count)" -gt "$1" ]; }
# mark_trigger <what>: logs a marker on the device just before a trigger, for stop_within.
mark_trigger() { adb shell log -t AvoskaE2E "trigger $1"; }
# stop_within <what>: Syncthing must stop within STOP_LIMIT_MS of the trigger's marker (the
# process lifecycle waits 700 ms before ON_STOP; Stop itself takes about 1 s). Both times come
# from logcat, so the harness's polling does not count.
STOP_LIMIT_MS=5000
stop_within() {
  local ms
  ms="$(adb logcat -d -v epoch -s AvoskaE2E:I AvoskaEngine:I | tr -d '\r' |
    awk -v m="AvoskaE2E: trigger $1" 'index($0, m) {t0 = $1; t1 = ""; next}
      t0 != "" && t1 == "" && /Syncthing stopped in/ {t1 = $1}
      END {if (t0 == "" || t1 == "") exit 1; printf "%d\n", (t1 - t0) * 1000}')" ||
    die "no stop after the $1 marker in logcat"
  log "Syncthing stopped ${ms} ms after $1 (limit ${STOP_LIMIT_MS} ms, logcat times)"
  ((ms <= STOP_LIMIT_MS)) || die "Syncthing took ${ms} ms to stop after $1"
}
started_since() { [ "$(started_count)" -gt "$1" ]; }

screenshot() { # screenshot <name>: light and dark
  local theme
  for theme in light dark; do
    if [ "$theme" = dark ]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
    sleep 3
    adb exec-out screencap -p >"$OUT/screens/real-$1-$theme.png"
  done
  adb shell cmd uimode night no
  sleep 2
}


transfer_screenshot() {
  mkdir -p "$TRANSFER_SCREENSHOTS"
  adb exec-out screencap -p >"$TRANSFER_SCREENSHOTS/$1.png"
}

library_file() {
  adb shell run-as "$PKG" find files/library -type f -name "'$1'" 2>/dev/null | tr -d '\r' || true
}

matches_peer_file() {
  local name=$1 path hash expected
  path="$(library_file "$name")"
  [ -n "$path" ] || return 1
  hash="$(adb shell -T "run-as $PKG cat '$path'" | sha256sum | cut -d ' ' -f1)"
  expected="$(sha256sum "$PEER_DIR/$name" | cut -d ' ' -f1)"
  [ "$hash" = "$expected" ]
}

has_part() {
  adb shell run-as "$PKG" find files/library -name '*.part' -type f -size +0c | grep -q '\.part'
}

library_regular_files() {
  adb shell run-as "$PKG" find files/library -type f 2>/dev/null | tr -d '\r' || true
}

uidt_running() {
  adb shell dumpsys jobscheduler "$PKG" >"$OUT/jobscheduler.txt"
  awk '/Active jobs:/{active=1} /User-initiated jobs:|Pending jobs:|Recently completed jobs:/{active=0}
       active && /app\.avoska.*SyncJobService/{found=1} END{exit !found}' "$OUT/jobscheduler.txt"
}

# Until onStartJob returns the job is still binding, and `timeout` answers "No matching executing
# jobs found." without stopping it; once it matches, the job is stopped, so retrying is safe.
time_out_transfer_job() {
  local out
  out="$(adb shell cmd jobscheduler timeout -u 0 "$PKG" "$TRANSFER_JOB_ID" | tr -d '\r')"
  printf '%s\n' "$out" >>"$OUT/jobscheduler-timeout.txt"
  [ -n "$out" ] && [[ "$out" != *"No matching executing jobs"* ]]
}

running_notification_matches() {
  local key
  key="$(adb shell cmd notification list | tr -d '\r' |
    awk -F'|' -v pkg="$PKG" -v id="$TRANSFER_NOTIFICATION_ID" '$2 == pkg && $3 == id {print; exit}')"
  [ -n "$key" ] || return 1
  adb shell "cmd notification get '$key'" >"$OUT/running-notification.txt" &&
    grep -Eq "$1" "$OUT/running-notification.txt"
}

select_and_sync() {
  wait_for 25 "the previous transfer has left the Sync bar" ui_has "Sync"
  tap_switch "$1"
  # The row changes before the engine's refreshed plan; a tap on the disabled button does nothing.
  wait_for 25 "Sync enabled for $1" ui_enabled "Sync"
  tap "Sync"
  wait_for 30 "UIDT starts for $1" uidt_running
}

transfer_cases() {
  local before count
  wait_for 25 "Sync available for Notes.pdf" ui_enabled "Sync"
  tap "Sync"
  wait_for 45 "Notes.pdf published" matches_peer_file "Notes.pdf"
  [ -z "$(library_file 'Big video.mkv')" ] || die "unselected file was downloaded"
  check "Sync publishes the selected file byte-for-byte, with the unselected file absent"

  select_and_sync "Big video.mkv"
  wait_for 25 "the running job has staged bytes" has_part
  transfer_screenshot sync-running
  adb shell input keyevent KEYCODE_HOME
  uidt_running || die "UIDT job did not stay running at Home"
  adb shell cmd statusbar expand-notifications
  # Progress updates can keep the shade busy throughout uiautomator's idle wait.
  wait_for 20 "running notification" running_notification_matches 'android\.title=.*Syncing · [0-9]+%'
  transfer_screenshot notification
  adb shell cmd statusbar collapse
  wait_for 130 "background download publishes Big video.mkv" matches_peer_file "Big video.mkv"
  check "UIDT remains active at Home and publishes the file byte-for-byte"
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 45 "peer reconnects after background completion" peer_connected

  select_and_sync "Big resume.mkv"
  wait_for 25 "resume fixture stages its first blocks" has_part
  # Hold the job at a stable notification while exercising its Stop button.
  peer PATCH "/rest/config/devices/$PHONE_ID" '{"paused":true}' >/dev/null
  wait_for 15 "waiting notification after pausing the peer" \
    running_notification_matches 'android\.text=.*Waiting for a device'
  adb shell input keyevent KEYCODE_HOME
  adb shell cmd statusbar expand-notifications
  wait_for 15 "notification Stop action" ui_has "Stop"
  before="$(stopped_count)"
  tap "Stop"
  adb shell cmd statusbar collapse
  wait_for 25 "Stop closes Syncthing in the background" stopped_since "$before"
  has_part || die "Stop discarded the partial download"
  [ -z "$(library_file 'Big resume.mkv')" ] || die "fixture completed before Stop"
  peer PATCH "/rest/config/devices/$PHONE_ID" '{"paused":false}' >/dev/null
  check "Stop ends UIDT and Syncthing and preserves a partial file"

  count="$(reused_count)"
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 45 "peer reconnects for resume" peer_connected
  wait_for 25 "Sync resumes the pending file" ui_enabled "Sync"
  tap "Sync"
  wait_for 25 "UIDT resumes the pending file" uidt_running
  adb shell svc wifi disable
  wait_for 35 "network pause in the app" paused_for_network "No network connection"
  transfer_screenshot sync-paused
  adb shell cmd statusbar expand-notifications
  wait_for 20 "network pause in notification" paused_for_network "The network connection was lost"
  transfer_screenshot notification-paused
  adb shell cmd statusbar collapse
  adb shell svc wifi enable
  wait_for 45 "Wi-Fi returns and reconnects to the peer" peer_connected
  wait_for 45 "the app allows Resume on Wi-Fi" ui_enabled "Resume"
  uidt_running && die "UIDT resumed automatically"
  adb shell cmd statusbar expand-notifications
  wait_for 20 "notification Resume action" ui_has "Resume"
  tap "Resume"
  wait_for 130 "resumed download matches the peer" matches_peer_file "Big resume.mkv"
  wait_for 20 "the engine reports reusing staged blocks for the resumed download" reused_since "$count"
  check "Sync pauses when Wi-Fi is lost, waits for Resume, and completes using staged blocks"

  # Exercise the failure surface with a real system stop without waiting for the inactivity timer.
  wait_for 35 "peer reconnects before failure fixture" peer_connected
  wait_for 25 "the resumed transfer has ended" ui_has "Sync"
  tap_switch "Series"
  wait_for 20 "Sync available for the failure fixture" ui_enabled "Sync"
  tap "Sync"
  wait_for 20 "UIDT starts for failure fixture" uidt_running
  wait_for 20 "the system times out the executing transfer job" time_out_transfer_job
  wait_for 30 "failure in Sync bar" ui_has "Sync failed"
  transfer_screenshot sync-failed
  adb shell cmd statusbar expand-notifications
  wait_for 15 "failure notification" ui_has "Sync failed"
  transfer_screenshot notification-failed
  adb shell cmd statusbar collapse
  check "system stop reports a failure in the bar and notification"

  # A completed selection receives updated bytes via WorkManager, then follows a rename.
  head -c 230000 /dev/urandom >"$PEER_DIR/Notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  wait_for 90 "WorkManager replaces edited Notes.pdf without Sync" matches_peer_file "Notes.pdf"
  wait_for 25 "the automatic update has ended" ui_has "Sync"
  check "a selected file is updated by WorkManager without pressing Sync"
  local publications
  publications="$(adb logcat -d -s AvoskaEngine:I | grep -c 'Download published')"
  mv -- "$PEER_DIR/Notes.pdf" "$PEER_DIR/Updated notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  wait_for 45 "renamed file is moved locally" matches_peer_file "Updated notes.pdf"
  [ -z "$(library_file 'Notes.pdf')" ] || die "old published path remains after rename"
  [ "$(adb logcat -d -s AvoskaEngine:I | grep -c 'Download published')" = "$publications" ] ||
    die "rename triggered a content download"
  adb shell run-as "$PKG" cat files/selection.json |
    json "d['folders']['$FOLDER_ID'].get('Updated notes.pdf', False)" | grep -q True ||
    die "rename lost selection"
  check "rename moves the file without fetching and preserves selection"

  mv -- "$PEER_DIR/Updated notes.pdf" "$PEER_DIR/../deleted-notes.pdf"
  peer POST "/rest/db/scan?folder=$FOLDER_ID" >/dev/null
  note_tombstone() {
    phone GET "/rest/db/file?folder=$FOLDER_ID&file=Updated%20notes.pdf" |
      json "d['global'].get('deleted', False)" | grep -q True
  }
  wait_for 45 "phone receives an explicit tombstone" note_tombstone
  wait_for 45 "tombstoned file disappears from the list" renamed_note_hidden
  [ -n "$(library_file 'Updated notes.pdf')" ] || die "tombstoned copy removed before the session ended"
  before="$(stopped_count)"
  adb shell input keyevent KEYCODE_HOME
  wait_for 30 "the browsing session stops after the deletion" stopped_since "$before"
  [ -z "$(library_file 'Updated notes.pdf')" ] || die "tombstoned copy remains after the session ended"
  check "a tombstoned copy is cleaned up when browsing ends"
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 45 "peer reconnects after rename and delete" peer_connected
}

uidt_idle() { ! uidt_running; }
ui_checked() { ui_dump && ui checked "$1"; }
selection_has() { adb shell run-as "$PKG" cat files/selection.json | tee "$OUT/selection.json" | grep -F "$1" >/dev/null; }

# files_listed: every peer entry and the expected sizes are on the Files screen.
files_listed() {
  local entry name size
  ui_dump || return 1
  ui texts >"$OUT/files-texts.txt"
  for entry in "${PEER_FILES[@]}"; do
    name="${entry%:*}"
    # The transfer cases check the second large file separately.
    [[ "$name" == "Big resume.mkv" ]] && continue
    [[ "$name" == */* ]] && name="${name%%/*}"
    ui has "$name" || return 1
  done
  for size in "67.1 MB" "200 KB" "1 KB" "10 B"; do
    grep -q "^$size" "$OUT/files-texts.txt" || return 1
  done
}

peer_sees_phone_complete() {
  peer GET "/rest/db/completion?folder=$FOLDER_ID&device=$PHONE_ID" >"$OUT/peer-completion.json" &&
    json "d['completion'] == 100 and d['needBytes'] == 0" <"$OUT/peer-completion.json" | grep True >/dev/null
}

phone_servers_off() {
  phone GET /rest/config/options |
    json "not d['globalAnnounceEnabled'] and not d['relaysEnabled'] and d['stunServers'] in ([], [''])" | grep -q True
}

# Discovery and relays set to Off: one restart, Syncthing's options say so, and the peer at its
# static address connects again.
network_servers_off() {
  wait_for 20 "Files screen" ui_has "Settings"
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Discovery and relays"
  tap "Discovery and relays"
  wait_for 20 "Discovery and relays screen" ui_has "Public servers"
  tap "Off"
  local before
  before="$(started_count)"
  tap "Save"
  wait_for 30 "Syncthing restarted with the new servers" started_since "$before"
  wait_for 30 "global discovery, relays and STUN off" phone_servers_off
  wait_for 60 "reconnected at the static address" peer_connected
  [ "$(started_count)" -eq $((before + 1)) ] || die "Syncthing restarted $(($(started_count) - before)) times for one change"
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Settings shows Off" ui_has "Discovery and relays"
  adb shell input keyevent KEYCODE_BACK
  check "Discovery and relays Off: one restart, discovery, relays and STUN off, the peer reconnects"
}
no_part() { ! has_part; }
library_lacks() { [ -z "$(library_file "$1")" ]; }
library_has() { [ -n "$(library_file "$1")" ]; }

SERIES_ANSWER=
series_deselect_answered() {
  ui_dump || return 1
  if ui has "Remove from device?"; then
    SERIES_ANSWER=dialog
  elif ui has "Series" && ! ui checked "Series"; then
    SERIES_ANSWER=off
  else
    return 1
  fi
}

# deselect_with_dialog <row>: an on-device entry asks before its local copy goes.
deselect_with_dialog() {
  tap_switch "$1"
  wait_for 15 "remove confirmation for $1" ui_has "Remove from device?"
}

removal_settled() {
  library_regular_files >"$OUT/removal-library.txt"
  adb shell run-as "$PKG" cat files/catalogue.json >"$OUT/removal-catalogue.json"
  adb shell run-as "$PKG" cat files/selection.json >"$OUT/removal-selection.json"
  [ ! -s "$OUT/removal-library.txt" ] &&
    json "d['folders'] == {}" <"$OUT/removal-catalogue.json" | grep -q True &&
    json "d.get('removing', {}) == {}" <"$OUT/removal-selection.json" | grep -q True
}

deselect_cases() {
  # A partial download mid-Sync: the part goes, the job ends without a failure.
  wait_for 25 "Sync available for Series" ui_enabled "Sync"
  tap "Sync"
  wait_for 25 "UIDT starts for Series" uidt_running
  wait_for 25 "Series stages a part" has_part
  tap_switch "Series"
  # Two exclusive outcomes: the confirmation (an episode was already published), or the switch off.
  wait_for 15 "the Series deselect asks or takes effect" series_deselect_answered
  if [ "$SERIES_ANSWER" = dialog ]; then
    log "Series had a published episode, so its deselect asked first"
    tap "Remove"
    wait_for 15 "the confirmation closes" ui_lacks "Remove from device?"
  fi
  wait_for 30 "the Sync job ends after the deselect" uidt_idle
  wait_for 20 "the part of the deselected folder is gone" no_part
  library_lacks "Episode 01.mkv" && library_lacks "Episode 02.mkv" || die "a deselected episode remains"
  ui_dump
  ! ui has "Sync failed" || die "deselecting during a Sync reported a failure"
  check "deselecting a folder mid-Sync removes its parts and copies and ends the job without a failure"

  # On-device files ask first; then the copy, its catalogue entry and its space go.
  deselect_with_dialog "Big video.mkv"
  transfer_screenshot deselect-confirm
  tap "Remove"
  wait_for 20 "Big video.mkv removed" library_lacks "Big video.mkv"
  transfer_screenshot deselect-done
  deselect_with_dialog "Big resume.mkv"
  tap "Remove"
  wait_for 20 "Big resume.mkv removed" library_lacks "Big resume.mkv"
  # The catalogue entry and the removal journal are cleared after the file is gone.
  wait_for 20 "no file under files/library, an empty catalogue and removal journal (see .build/e2e/removal-*)" \
    removal_settled
  check "deselecting on-device files asks first and leaves no file under files/library, an empty catalogue and journal"
}

# ---------------------------------------------------------------- VLC stage (E2E_VLC_APK)
VLC=org.videolan.vlc
CLIP="Colour clip.avi"
RAW="$OUT/frame.raw"

# The dumps are read whole before grep: under pipefail, grep -m1 or -q closing the pipe early
# fails the pipeline with SIGPIPE on dumpsys, whatever matched.
top_activity() {
  local dump
  dump="$(adb shell dumpsys activity activities | tr -d '\r')" || return 1
  grep -m1 -E 'topResumedActivity|mResumedActivity' <<<"$dump"
}
focused_window() {
  local dump
  dump="$(adb shell dumpsys window | tr -d '\r')" || return 1
  grep -m1 'mCurrentFocus=' <<<"$dump"
}
avoska_on_top() { [[ "$(focused_window)" == *" $PKG/"* ]]; }

# vlc_playing: VLC is on top with the clip's content URI. If another app also plays video, the
# system "Open with" dialog is answered with VLC, just once.
vlc_playing() {
  local top
  top="$(top_activity)"
  if grep -qE 'ResolverActivity|ChooserActivity|intentresolver' <<<"$top"; then
    log "VLC: the system asked which app opens the clip"
    tap "VLC"
    ui_dump && ui has "Just once" && tap "Just once"
    return 1
  fi
  local activities
  [[ "$top" == *"$VLC/"* ]] &&
    activities="$(adb shell dumpsys activity activities)" &&
    [[ "$activities" == *"dat=content://$PKG.files/"* ]]
}

FRAME=-1
# FRAME_FROM and FRAME_AT bound the moment of the last capture (epoch seconds, before and after).
FRAME_FROM=0
FRAME_AT=0
frame_index() {
  FRAME_FROM=$(date +%s)
  adb exec-out screencap >"$RAW" || return 1
  FRAME_AT=$(date +%s)
  FRAME="$(python3 -I "$ROOT/dev/e2e-clip.py" index "$RAW")"
  [ "$FRAME" -ge 0 ]
}

# seeked_past <colour> <since>: the screen shows a colour that playback alone cannot reach. The
# clip shows one colour per 10 s, so playing from <colour> (captured no earlier than <since>,
# epoch seconds) reaches at most <colour> + 1 + elapsed/10 by the end of this capture; a seek
# must show at least one more. The +1 covers the whole seconds that date +%s drops.
seeked_past() {
  frame_index || return 1
  local elapsed=$((FRAME_AT - $2 + 1))
  [ "$FRAME" -ge $(($1 + 2 + elapsed / 10)) ]
}

# wait_until <seconds> <command...>: like wait_for, but returns failure instead of failing the
# run, and keeps the command's variables (it runs in this shell).
wait_until() {
  local timeout=$1 i
  shift
  for ((i = 0; i < timeout; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

# VLC's first playback shows player tips with Next and a Close control.
vlc_tips_or_frame() { { ui_dump && { ui has "Close" || ui has "Video player tips" || ui has "Got it"; }; } || frame_index; }

# vlc_session_playing: VLC's media session reports PLAYING. Its session is new on this first
# open, since VLC was force-stopped after the warm-up.
vlc_session_playing() {
  local dump
  dump="$(adb shell dumpsys media_session | tr -d '\r')" || return 1
  printf '%s\n' "$dump" >"$OUT/media-session.txt"
  awk -v pkg="package=$VLC" '/package=/{vlc = ($1 == pkg)} vlc && /state=PlaybackState \{state=PLAYING\(3\)/{f=1} END{exit !f}' <<<"$dump"
}

vlc_font_cache_built() {
  local dump
  dump="$(adb logcat -d -s VLC/FontCache:I)" || return 1
  grep 'Font cache built' <<<"$dump" >/dev/null
}

dismiss_vlc_first_run() {
  local i
  wait_for 30 "VLC shows the clip or its first-run tips" vlc_tips_or_frame
  for i in 1 2 3 4 5 6; do
    ui_dump || continue
    if ui has "Got it"; then
      # Android's own "Viewing full screen" note, in case the setting below did not stop it.
      tap "Got it"
    elif ui has "Close"; then
      tap "Close"
    elif ui has "Next"; then
      tap "Next"
    else
      break
    fi
    log "VLC: dismissed a first-run screen (step $i)"
  done
  if ! wait_until 30 vlc_session_playing; then
    ui_dump || true
    cp -- "$UI_XML" "$OUT/vlc-first-run-ui.xml" 2>/dev/null || true
    die "VLC did not start playing the clip after its first-run screens (see .build/e2e/vlc-first-run-ui.xml and media-session.txt)"
  fi
  wait_until 20 frame_index || die "VLC plays the clip but no colour of it is on screen (see .build/e2e/frame.raw)"
}

# subtitle_pixels: the most near-white pixels in the video's lower third over 8 frames, about a
# second apart, since VLC's controls fade out meanwhile. An observation, never a failure.
subtitle_pixels() {
  local best=0 n i
  for ((i = 0; i < 8; i++)); do
    adb exec-out screencap >"$RAW" || continue
    n="$(python3 -I "$ROOT/dev/e2e-clip.py" subtitle "$RAW")"
    ((n > best)) && best=$n
    sleep 1
  done
  printf '%s\n' "$best"
}

open_clip() {
  tap "$CLIP"
  wait_for 120 "VLC opens the clip from a content URI" vlc_playing
}

vlc_stage() {
  [ -n "${E2E_VLC_APK:-}" ] || return 0
  adb install -r "$E2E_VLC_APK" >/dev/null
  adb shell pm grant "$VLC" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  log "VLC: $(adb shell dumpsys package "$VLC" | tr -d '\r' | grep -m1 versionName | tr -d ' ')"
  # On its first start VLC builds a font cache before it opens any media; on a slow runner that
  # took 49 s. A launcher start builds it and keeps it on disk, outside the playback waits.
  adb shell am start -W -n "$VLC/.StartActivity" >/dev/null
  wait_for 120 "VLC builds its font cache on its first start" vlc_font_cache_built
  log "VLC: $(adb logcat -d -s VLC/FontCache:I | tr -d '\r' | grep -m1 'Font cache built' | sed 's/.*VLC\/FontCache: //')"
  adb shell am force-stop "$VLC"
  # VLC plays full screen; Android would cover it with a one-time "Viewing full screen" note.
  adb shell settings put secure immersive_mode_confirmations confirmed
  # Offline mode was left on: turn it off and reconnect.
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Offline mode"
  tap_switch "Offline mode"
  adb shell input keyevent KEYCODE_BACK
  wait_for 90 "reconnected after offline mode" peer_connected
  wait_for 30 "Clips folder" ui_has "Clips"
  tap "Clips"
  wait_for 20 "Clips folder content" ui_has "$CLIP"
  tap_switch "Colour clip.srt"
  wait_for 25 "Sync available for the subtitles" ui_enabled "Sync"
  tap "Sync"
  wait_for 60 "subtitles on the device" library_has "Colour clip.srt"
  wait_for 30 "the subtitle Sync has ended" uidt_idle

  # The first open downloads the clip, then opens it; it also meets VLC's first-run tips.
  open_clip
  check "tapping a video not on the device downloads it and opens it in VLC through content://$PKG.files"
  dismiss_vlc_first_run
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Back returns to Avoska" avoska_on_top

  open_clip
  wait_until 20 frame_index || die "no colour of the clip on screen"
  local i0 t0
  i0=$FRAME
  t0=$FRAME_FROM
  transfer_screenshot vlc-playing
  check "VLC plays the clip (colour $i0)"
  # Each fast forward jumps several seconds; four of them outrun playback by more than one colour.
  for _ in 1 2 3 4; do adb shell input keyevent KEYCODE_MEDIA_FAST_FORWARD; done
  wait_until 8 seeked_past "$i0" "$t0" ||
    die "VLC did not seek: colour $i0 at $t0, last $FRAME at $FRAME_AT, which playback alone explains"
  transfer_screenshot vlc-after-seek
  log "VLC media session: $(adb shell dumpsys media_session | tr -d '\r' | grep -m1 -oE 'position=[0-9]+' || true)"
  check "VLC seeks forward (colour $i0 to $FRAME in $((FRAME_AT - t0)) s, more than playback covers)"
  local clipdata extra
  clipdata="$(subtitle_pixels)"
  transfer_screenshot vlc-subtitles-clipdata
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Back returns to Avoska" avoska_on_top
  check "Back from VLC returns to Avoska"

  adb shell run-as "$PKG" touch files/debug-subtitles-extra
  open_clip
  wait_until 20 frame_index || die "no colour of the clip on screen"
  extra="$(subtitle_pixels)"
  transfer_screenshot vlc-subtitles-extra
  adb shell input keyevent KEYCODE_BACK
  adb shell run-as "$PKG" rm files/debug-subtitles-extra
  wait_for 20 "Back returns to Avoska" avoska_on_top
  log "SUBTITLES clip data: $clipdata near-white pixels in the video's lower third ($( ((clipdata >= 200)) && echo shown || echo not shown))"
  log "SUBTITLES subtitles_location extra: $extra near-white pixels ($( ((extra >= 200)) && echo shown || echo not shown))"
}

device_main() {
  adb wait-for-device
  until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$scale" 0
  done
  log "device: $(adb shell getprop ro.build.fingerprint | tr -d '\r')"
  log "device: ABI $(adb shell getprop ro.product.cpu.abi | tr -d '\r'), PAGE_SIZE $(adb shell getconf PAGE_SIZE | tr -d '\r'), kernel $(adb shell uname -r | tr -d '\r')"
  adb uninstall "$PKG" >/dev/null 2>&1 || true
  adb install -t "$APK" >/dev/null
  check "debug APK installed"
  adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
  adb shell settings put global sysui_demo_allowed 1
  local demo=(am broadcast -a com.android.systemui.demo -e command)
  adb shell "${demo[@]}" enter >/dev/null
  adb shell "${demo[@]}" clock -e hhmm 1200 >/dev/null
  adb shell "${demo[@]}" notifications -e visible false >/dev/null
  adb shell cmd uimode night no
  adb logcat -c

  # 1. Syncthing starts inside the installed app.
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 60 "Syncthing started in the app (logcat)" logcat_has 'Syncthing started: device'
  PHONE_ID="$(adb logcat -d -s AvoskaEngine:I | sed -n 's/.*Syncthing started: device \([A-Z0-9-]*\),.*/\1/p' | head -1)"
  log "logcat: $(adb logcat -d -s AvoskaEngine:I | grep -m1 'Syncthing started' | sed 's/.*AvoskaEngine: //')"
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
  wait_for 60 "folder offer on screen" ui_has "Accept"
  ui_has "$FOLDER_LABEL" || die "the offer does not show the label '$FOLDER_LABEL'"
  check "folder offer shown on the Connect a folder screen"
  if [ "$SCREENSHOTS" = 1 ]; then screenshot folder-offer; fi
  tap "Accept"
  wait_for 60 "Files screen lists the peer's files" ui_has "Big video.mkv"
  wait_for 20 "Files screen lists every peer entry with its size (see .build/e2e/files-texts.txt)" files_listed
  check "Files screen shows the peer names and sizes, including special characters"
  if [ "$SCREENSHOTS" = 1 ]; then screenshot files; fi
  tap "Series"
  wait_for 20 "Series folder content" ui_has "Episode 01.mkv"
  ui has "Episode 02.mkv" || die "Episode 02.mkv missing"
  ui texts | grep '^2 MB' >/dev/null || die "Episode 01 size missing"
  ui texts | grep '^16 MB' >/dev/null || die "Episode 02 size missing"
  check "subdirectory Series lists both episodes and their sizes"
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Files screen after Back" ui_has "Notes.pdf"

  # 5. Accepting downloaded nothing; the folder is receive-only with `*` ignores.
  local folder ignores status completion
  folder="$(phone GET "/rest/config/folders/$FOLDER_ID")"
  json "d['type']" <<<"$folder" | grep -x "receiveonly" >/dev/null || die "folder config: $folder"
  ignores="$(phone GET "/rest/db/ignores?folder=$FOLDER_ID")"
  json "d['ignore']" <<<"$ignores" | grep -x "\['\*'\]" >/dev/null || die "ignores: $ignores"
  check "phone folder: receive-only, ignores [*]"

  # Select one file: the intent is stored, nothing is armed or downloaded.
  tap_switch "Notes.pdf"
  wait_for 20 "Notes.pdf switch turns on" ui_checked "Notes.pdf"
  wait_for 20 "selection stored in files/selection.json" selection_has "Notes.pdf"
  check "selecting Notes.pdf stored the intent in files/selection.json: $(cat "$OUT/selection.json")"
  sleep 5
  status="$(phone GET "/rest/db/status?folder=$FOLDER_ID")"
  json "'globalFiles=%s globalBytes=%s localFiles=%s localBytes=%s needFiles=%s needBytes=%s state=%s' % (d['globalFiles'], d['globalBytes'], d['localFiles'], d['localBytes'], d['needFiles'], d['needBytes'], d['state'])" <<<"$status" | tee -a "$OUT/result.txt" >/dev/null
  json "d['globalFiles'] == $PEER_FILE_COUNT and d['localBytes'] == 0 and d['needBytes'] == 0" <<<"$status" | grep True >/dev/null || die "phone db status: $status"
  local files
  files="$(adb shell run-as "$PKG" find files/folders -type f | tr -d '\r')"
  log "files under files/folders: ${files//$'\n'/, }"
  [[ "$files" =~ ^files/folders/$FOLDER_ID-[0-9a-f]{12}/\.stignore$ ]] || die "unexpected files in the app's folder directory"
  check "nothing downloaded: phone has $PEER_FILE_COUNT global files, 0 local bytes, need 0; only .stignore on disk"
  # The peer learns the phone's state from its next index update.
  wait_for 30 "the peer sees the phone at 100% (see .build/e2e/peer-completion.json)" peer_sees_phone_complete
  completion="$(cat "$OUT/peer-completion.json")"
  log "peer's view of the phone: $(json "'completion=%s needItems=%s needBytes=%s' % (d['completion'], d['needItems'], d['needBytes'])" <<<"$completion")"
  check "peer sees the phone at 100% with nothing needed"

  transfer_cases
  deselect_cases

  # 6. Leaving the screen stops Syncthing; coming back starts it again.
  local before xy
  before="$(stopped_count)"
  mark_trigger HOME
  adb shell input keyevent KEYCODE_HOME
  wait_for 20 "Syncthing stopped after HOME" stopped_since "$before"
  stop_within HOME
  log "logcat: $(adb logcat -d -s AvoskaEngine:I | grep 'Syncthing stopped in' | tail -1 | sed 's/.*AvoskaEngine: //')"
  phone_rest_down || die "REST still answers in the background"
  wait_for 30 "peer sees the phone disconnected" peer_disconnected
  adb shell pidof "$PKG" >/dev/null && log "app process still alive in the background (pid $(adb shell pidof "$PKG" | tr -d '\r')), Syncthing stopped"
  check "app in background: Syncthing stopped, REST API closed, peer sees the phone disconnected"
  before="$(started_count)"
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 30 "Syncthing started again" started_since "$before"
  wait_for 60 "reconnected" peer_connected
  check "app visible again: Syncthing restarted and reconnected"
  network_servers_off

  # 7. Offline mode: Syncthing stops and stays stopped.
  wait_for 20 "Files screen" ui_has "Settings"
  tap "Settings"
  wait_for 20 "Settings screen" ui_has "Offline mode"
  before="$(stopped_count)"
  { ui_dump && xy="$(ui switch "Offline mode")"; } || die "no switch next to 'Offline mode'"
  mark_trigger "offline mode"
  # shellcheck disable=SC2086 # two numbers
  adb shell input tap $xy
  wait_for 20 "Syncthing stopped in offline mode" stopped_since "$before"
  stop_within "offline mode"
  sleep 3
  phone_rest_down || die "REST answers in offline mode"
  # The peer notices the closed connection on its own schedule.
  wait_for 30 "peer sees the phone disconnected in offline mode" peer_disconnected
  adb shell input keyevent KEYCODE_BACK
  wait_for 20 "Files screen in offline mode" ui_has "Offline mode"
  check "offline mode: Syncthing stopped and stays stopped, Files status says Offline mode"

  # 8. Offline mode survives the process: a cold start stays offline.
  adb shell am force-stop "$PKG"
  before="$(started_count)"
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null
  wait_for 20 "Files screen after a cold start" ui_has "Offline mode"
  sleep 5
  started_since "$before" && die "Syncthing started after a cold start in offline mode"
  check "offline mode survives a process restart: Syncthing not started, Files says Offline mode"

  if adb logcat -d -b crash | grep "$PKG" >/dev/null; then
    adb logcat -d -b crash | tee -a "$OUT/result.txt"
    die "the app crashed"
  fi
  check "no crash in logcat"
  vlc_stage
  if adb logcat -d -b crash | grep "$PKG" >/dev/null; then
    adb logcat -d -b crash | tee -a "$OUT/result.txt"
    die "the app crashed during the VLC stage"
  fi
  adb shell "${demo[@]}" exit >/dev/null
  log "E2E PASSED"
}

if [ "${1:-}" = --device ]; then
  save_diagnostic() {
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
  save_device_diagnostics() {
    local status=$? screenshot=failure.png
    [ "$status" != 0 ] || screenshot=final.png
    save_diagnostic "$screenshot" adb exec-out screencap -p
    save_diagnostic logcat.txt adb logcat -d
    save_diagnostic activities.txt adb shell dumpsys activity activities
    save_diagnostic windows.txt adb shell dumpsys window
  }
  trap save_device_diagnostics EXIT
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
free_port() { python3 -I -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }
PEER_RUN="$(mktemp -d "$OUT/peer/run.XXXXXX")"
peer_pid=
cleanup_peer() {
  if [ -n "$peer_pid" ]; then
    kill "$peer_pid" 2>/dev/null || true
    wait "$peer_pid" 2>/dev/null || true
  fi
  python3 -I -c 'from shutil import rmtree; import sys; rmtree(sys.argv[1])' "$PEER_RUN"
}
trap cleanup_peer EXIT
PEER_HOME="$PEER_RUN/home"
PEER_DIR="$PEER_RUN/folder"
PEER_GUI="127.0.0.1:$(free_port)"
PEER_BEP="$HOST_IP:$(free_port)"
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
        <listenAddress>tcp://$BIND_IP:${PEER_BEP##*:}</listenAddress>
        <globalAnnounceEnabled>false</globalAnnounceEnabled>
        <localAnnounceEnabled>false</localAnnounceEnabled>
        <relaysEnabled>false</relaysEnabled>
        <natEnabled>false</natEnabled>
        <maxSendKbps>1024</maxSendKbps>
        <limitBandwidthInLan>true</limitBandwidthInLan>
        <urAccepted>-1</urAccepted>
        <crashReportingEnabled>false</crashReportingEnabled>
        <autoUpgradeIntervalH>0</autoUpgradeIntervalH>
        <startBrowser>false</startBrowser>
    </options>
</configuration>
EOF
ENGINE_HELPER_HOME="$PEER_HOME" "$OUT/peer.test" -test.run='^$' >"$OUT/peer.log" 2>&1 &
peer_pid=$!
wait_for 60 "peer REST API" peer GET /rest/system/ping
PEER_ID="$(peer GET /rest/system/status | json "d['myID']")"
peer PATCH "/rest/config/devices/$PEER_ID" '{"name":"Test computer"}' >/dev/null
peer PUT "/rest/config/folders/$FOLDER_ID" "{\"id\":\"$FOLDER_ID\",\"label\":\"$FOLDER_LABEL\",\"path\":\"$PEER_DIR\",\"type\":\"sendreceive\",\"fsWatcherEnabled\":false}" >/dev/null
wait_for 60 "peer scanned its folder" peer_scanned
log "peer: device $PEER_ID, listening on tcp://$PEER_BEP, folder '$FOLDER_LABEL' with ${#PEER_FILES[@]} files"

export APK GOJNI_RANGE PEER_ID PEER_KEY PEER_GUI PEER_BEP PEER_DIR OUT SCREENSHOTS PEER_FILE_COUNT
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
