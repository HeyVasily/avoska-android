#!/usr/bin/env bash
# End-to-end check on an Android emulator: the debug app runs Syncthing in-process,
# pairs with a computer-side peer (Syncthing from the same pin, run on this host), automatically accepts the
# peer's folder through the app's UI and lists the peer's files, and nothing is downloaded.
# It also verifies Sync, background completion, Stop and resume, a network pause, deselect and interrupted pairing,
# or, with E2E_VLC_APK, opening and seeking a video in VLC. See docs/verification.md.
#
# Usage: bash dev/e2e-emulator.sh [--screenshots]
#   --screenshots  also saves docs/design/screenshots/real-*.png (light and dark) and,
#                  with E2E_CONNECTED=1, the player scenes of dev/screenshots.sh
# Env: ANDROID_HOME, ANDROID_NDK_HOME (as for dev/build-app.sh).
#   E2E_API (default 36) selects the android-broker image.
#   E2E_CONNECTED=1 uses a connected x86_64 emulator (select with ANDROID_SERIAL).
#   E2E_HOST_IP overrides the address the emulator dials (default: 10.0.2.2 when connected,
#   otherwise this host's source address for its default route).
#   E2E_VLC_APK=path/to/vlc.apk runs the VLC scenario (dev/fetch-vlc.sh downloads the APK).
#   E2E_SCENARIOS=main|backup runs one part of the suite (default: both); upgrade instead installs
#     this build over the last release (dev/build-previous-release.sh) and checks that it goes on.
#   E2E_TIMEOUT_SCALE (default 1) multiplies every wait's timeout.
#   E2E_DELAY_SEED replays seeded delays between device actions. E2E_LANE labels the result.
# Results: .build/e2e/result.txt; waits and their headroom in .build/e2e/waits.jsonl and
# waits-summary.txt; logs and raw screenshots in .build/e2e/.
# dev/lint-e2e.sh checks the synchronisation rules in docs/verification.md.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/e2e"
FOLDER_ID=e2e-media
FOLDER_LABEL="Test media"
WAITS="$OUT/waits.jsonl"

# Files on the peer: name and size in bytes.
PEER_FILES=(
  "Big video.mkv:67108864"
  "Big resume.mkv:67108864"
  "Notes.pdf:200000"
  "a [b] {c} #d !e.txt:16000000"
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
  local limit
  limit=$(wait_budget 30) || return 124
  local args=(-fsS --max-time "$limit" -X "$1" -H "X-API-Key: $PEER_KEY")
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
# 10.0.2.2, the emulator's alias for its host, is on the guest's own 10.0.2.0/24 network. Any
# other host address is routed; the phone then lists it in Syncthing's alwaysLocalNets.
PEER_ON_LINK=0
if [ "$HOST_IP" = 10.0.2.2 ]; then PEER_ON_LINK=1; fi

cd "$ROOT"
./gradlew --console=plain "${AVOSKA_GRADLE_INFO:--q}" --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} assembleDebug
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
SCREENS_APK="$ROOT/e2e/build/outputs/apk/debug/e2e-debug.apk"
# Byte range of the x86_64 bridge library inside the APK, start:end, for the maps check.
gojni_range() {
  python3 -I - "$1" <<'PY'
import struct, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z, open(sys.argv[1], "rb") as f:
    info = z.getinfo("lib/x86_64/libgojni.so")
    f.seek(info.header_offset)
    name_len, extra_len = struct.unpack("<HH", f.read(30)[26:30])
    start = info.header_offset + 30 + name_len + extra_len
    print(f"{start}:{start + info.compress_size}")
PY
}
GOJNI_RANGE="$(gojni_range "$APK")"
if [ "${E2E_SCENARIOS:-}" = upgrade ]; then
  bash dev/build-previous-release.sh
  export NEW_APK="$APK" NEW_GOJNI_RANGE="$GOJNI_RANGE" OLD_VERSION
  APK="$ROOT/.build/previous-release/app-debug.apk"
  GOJNI_RANGE="$(gojni_range "$APK")"
  OLD_VERSION="$(cat "$ROOT/.build/previous-release/tag")"
fi
(cd engine && go test -c -tags noassets -o "$OUT/peer.test" . && go build -o "$OUT/strelaysrv" github.com/syncthing/syncthing/cmd/strelaysrv)

# The peer: the harness test binary in helper mode, i.e. stock Syncthing from the pinned module,
# with local discovery and a private relay, and global discovery, NAT, usage and crash reporting off.
# free_ports <count>: distinct free TCP ports, all reserved until every one is chosen.
free_ports() {
  python3 -I -c '
import socket, sys
sockets = [socket.socket() for _ in range(int(sys.argv[1]))]
for s in sockets:
    s.bind(("127.0.0.1", 0))
print(*(s.getsockname()[1] for s in sockets))
for s in sockets:
    s.close()
' "$1"
}
PEER_RUN="$(mktemp -d "$OUT/peer/run.XXXXXX")"
peer_pid=
cleanup_peer() {
  if [ -n "${relay_pid:-}" ]; then
    kill "$relay_pid" 2>/dev/null || true
    wait "$relay_pid" 2>/dev/null || true
  fi
  if [ -n "${gate_pid:-}" ]; then
    kill "$gate_pid" 2>/dev/null || true
    wait "$gate_pid" 2>/dev/null || true
  fi
  if [ -n "${wan_gate_pid:-}" ]; then
    kill "$wan_gate_pid" 2>/dev/null || true
    wait "$wan_gate_pid" 2>/dev/null || true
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
# The peer's GUI and BEP ports and the relay's listen and status ports, chosen together.
read -r gui_port bep_port relay_listen relay_status <<<"$(free_ports 4)"
PEER_GUI="127.0.0.1:$gui_port"
PEER_LISTEN="127.0.0.1:$bep_port"
PEER_KEY="$(python3 -I -c 'import secrets; print(secrets.token_hex(16))')"
# A relay the peer joins and the phone could use: the phone must still connect directly.
# Each side joins sessions at the address it reached the relay on.
mkdir -p "$PEER_RUN/relay"
"$OUT/strelaysrv" -listen "$BIND_IP:$relay_listen" -ext-address "0.0.0.0:$relay_listen" -keys "$PEER_RUN/relay" \
  -pools= -status-srv="127.0.0.1:$relay_status" -protocol tcp4 >"$OUT/relay.log" 2>&1 &
relay_pid=$!
relay_ready() { (exec 3<>"/dev/tcp/$BIND_IP/$relay_listen") 2>/dev/null || return 2; } #@observer
wait_for 30 "relay listens" relay_ready
# The relay logs its URI before it listens.
RELAY_ID="$(sed -n 's/.*URI: .*[?&]id=\([A-Z0-9-]*\).*/\1/p' "$OUT/relay.log")"
[ -n "$RELAY_ID" ] || die "no relay ID in $OUT/relay.log"
PEER_RELAY="relay://$BIND_IP:$relay_listen/?id=$RELAY_ID"
PHONE_RELAY="relay://$HOST_IP:$relay_listen/?id=$RELAY_ID"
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
        <listenAddress>$PEER_RELAY</listenAddress>
        <globalAnnounceEnabled>false</globalAnnounceEnabled>
        <localAnnounceEnabled>true</localAnnounceEnabled>
        <relaysEnabled>true</relaysEnabled>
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
relay_joined() { #@observer
  local out
  out="$(curl -fsS --max-time 5 "http://127.0.0.1:$relay_status/status")" || return 2
  json_holds "d['numConnections'] >= 1" "$out"
}
wait_for 60 "the peer joined the relay" relay_joined
gate_ready() { #@observer
  [ -s "$PEER_RUN/gate" ] || return 2
  read -r relay_port GATE_PORT <"$PEER_RUN/gate" || return 2
}
python3 -I "$ROOT/dev/e2e/peer_gate.py" serve "$BIND_IP" "${PEER_LISTEN##*:}" "$PEER_RUN/gate" >"$OUT/peer-gate.log" 2>&1 &
gate_pid=$!
wait_for 15 "peer gate listens" gate_ready
PEER_BEP="$HOST_IP:$relay_port"
# A peer address the phone does not count as local, for the mobile data case: the host's routed
# address, outside the guest's 10.0.2.0/24. In broker mode that is HOST_IP itself, which the case
# drops from alwaysLocalNets while it runs.
PEER_WAN_BEP="$PEER_BEP"
WAN_GATE_PORT="$GATE_PORT"
if [ "$PEER_ON_LINK" = 1 ]; then
  WAN_IP="$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')"
  [ -n "$WAN_IP" ] || die "could not find the host's routed address for the mobile data case"
  wan_gate_ready() { #@observer
    [ -s "$PEER_RUN/wan-gate" ] || return 2
    read -r wan_port WAN_GATE_PORT <"$PEER_RUN/wan-gate" || return 2
  }
  python3 -I "$ROOT/dev/e2e/peer_gate.py" serve "$WAN_IP" "${PEER_LISTEN##*:}" "$PEER_RUN/wan-gate" >"$OUT/peer-wan-gate.log" 2>&1 &
  wan_gate_pid=$!
  wait_for 15 "routed peer gate listens" wan_gate_ready
  PEER_WAN_BEP="$WAN_IP:$wan_port"
fi
# The peer's local discovery packet, written by the test binary from the pinned Syncthing's format.
PEER_ANNOUNCED="tcp://$PEER_BEP $PHONE_RELAY"
PEER_ANNOUNCEMENT="$OUT/announcement.bin"
ENGINE_ANNOUNCE_TO="$PEER_ANNOUNCEMENT" ENGINE_ANNOUNCE="$PEER_ID $PEER_ANNOUNCED" "$OUT/peer.test" -test.run='^$'
log "peer: device $PEER_ID, listening on tcp://$PEER_BEP, folder '$FOLDER_LABEL' with ${#PEER_FILES[@]} files"

export E2E_TIMEOUT_SCALE="${E2E_TIMEOUT_SCALE:-1}"
export APK SCREENS_APK GOJNI_RANGE GATE_PORT PEER_ID PEER_KEY PEER_GUI PEER_BEP PEER_ON_LINK PEER_ANNOUNCED PEER_ANNOUNCEMENT PEER_DIR OUT SCREENSHOTS PEER_FILE_COUNT
export BIND_IP HOST_IP PEER_RUN PEER_WAN_BEP WAN_GATE_PORT
E2E_PEER_NAMES="$(printf '%s\n' "${PEER_FILES[@]%:*}")"
E2E_SIZES="${SIZES[*]}"
export E2E_PEER_NAMES E2E_SIZES
if [ "$DEVICE_TOOL" = adb ]; then
  python3 -B -m dev.e2e.run
else
  android-broker run --device phone --api "${E2E_API:-36}" --wait 900 -- python3 -B -m dev.e2e.run
fi

if [ "$SCREENSHOTS" = 1 ]; then
  # The demo scenes of the player too, on the same emulator.
  [ "$DEVICE_TOOL" != adb ] || bash "$ROOT/dev/screenshots.sh" --capture "$APK" "$OUT/screens" player player-bar
  for png in "$OUT"/screens/*.png; do
    convert "$png" -resize 540x960 -strip -colors 256 "PNG8:$ROOT/docs/design/screenshots/$(basename "$png")"
  done
  log "saved $(find "$OUT/screens" -name '*.png' | wc -l) screenshots in docs/design/screenshots"
fi
log "e2e: exit 0 after $(( $(date +%s) - start ))s"
