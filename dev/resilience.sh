#!/usr/bin/env bash
# Resilience suite on an Android emulator: seeded rounds of peer changes, app actions and faults
# during sync, each round checked against the invariants. See docs/verification.md.
#
# Usage: bash dev/resilience.sh [--profile rounds|index|large|api37|relay] [--seed N] [--rounds R]
#   --seed N    the scenario's seed (default: a random one, printed first); a failure prints it
#               with the replay command, which names the API (E2E_API) of the failed run
#   --rounds R  rounds per run (default 3)
# Env: ANDROID_HOME, ANDROID_NDK_HOME (as for dev/build-app.sh).
#   E2E_CONNECTED=1 uses a connected x86_64 emulator (select with ANDROID_SERIAL); otherwise the
#   script leases one from android-broker (E2E_API, default 36). The relay profile requires the
#   connected emulator and its runner loopback alias.
#   E2E_HOST_IP overrides the address the emulator dials (as in dev/e2e-emulator.sh).
#   E2E_TIMEOUT_SCALE (default 1) multiplies every wait's timeout.
#   RESILIENCE_ROUND_BUDGET (seconds, connected emulator only) ends the run after that long and
#   writes budget.json to the results.
# Results: .build/resilience/ (result.txt, verdict.json, scenario.json, trace.jsonl, waits.jsonl,
# logcat and peer logs, a snapshot per checkpoint).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/resilience"
args=()
profile=rounds
shrink=0
while [ $# -gt 0 ]; do
  case $1 in
    --shrink)
      shrink=1
      shift
      ;;
    --profile)
      profile="${2:?--profile needs a value}"
      args+=("$1" "$profile")
      shift 2
      ;;
    --trace)
      trace="$(realpath -m -- "${2:?--trace needs a value}")"
      output="$(realpath -m -- "$OUT")"
      case "$trace" in
        "$output"|"$output/"*)
          printf 'Copy the trace outside .build/resilience before replaying it\n' >&2
          exit 2
          ;;
      esac
      args+=("$1" "$trace")
      shift 2
      ;;
    --seed|--rounds)
      if [ $# -lt 2 ] || ! [[ "$2" =~ ^[0-9]+$ ]]; then printf '%s needs a number\n' "$1" >&2; exit 2; fi
      args+=("$1" "$2")
      shift 2
      ;;
    *) printf 'unknown argument: %s\n' "$1" >&2; exit 2 ;;
  esac
done

DEVICE_TOOL=android-broker
if [ "${E2E_CONNECTED:-0}" = 1 ]; then DEVICE_TOOL=adb; fi
if [ "$profile" = relay ] && [ "$DEVICE_TOOL" != adb ]; then
  printf 'The relay profile needs a connected emulator with runner loopback at 10.0.2.2. Set E2E_CONNECTED=1.\n' >&2
  exit 2
fi
for tool in "$DEVICE_TOOL" python3 go; do
  command -v "$tool" >/dev/null || { printf '%s is required\n' "$tool" >&2; exit 1; }
done
if [ "$DEVICE_TOOL" = adb ]; then
  timeout 30 adb get-state >/dev/null || { printf 'connect an emulator and select it with ANDROID_SERIAL\n' >&2; exit 1; }
  HOST_IP="${E2E_HOST_IP:-10.0.2.2}"
else
  # The broker's adb server runs in another network namespace: the peer listens on this host's address.
  HOST_IP="${E2E_HOST_IP:-$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')}"
fi
[ -n "$HOST_IP" ] || { printf 'could not find the host address; set E2E_HOST_IP\n' >&2; exit 1; }
BIND_IP="$HOST_IP"
if [ "$DEVICE_TOOL" = adb ] && [ "$HOST_IP" = 10.0.2.2 ]; then BIND_IP=127.0.0.1; fi

cd "$ROOT"
if [ "$shrink" = 0 ]; then
  # This directory holds only what the previous run of this script wrote.
  python3 -I - "$ROOT" <<'PY'
from pathlib import Path
from shutil import rmtree
import sys

build = Path(sys.argv[1]) / ".build"
out = build / "resilience"
if build.is_symlink() or out.is_symlink():
    sys.exit("Refusing to clean a symlinked resilience output path")
if out.exists():
    rmtree(out)
PY
  mkdir -p "$OUT"
  ./gradlew --console=plain "${AVOSKA_GRADLE_INFO:--q}" --dependency-verification strict \
    ${AVOSKA_GRADLE_OFFLINE:+"--offline"} assembleDebug assembleDebugAndroidTest
  (cd engine && go test -c -tags noassets -o "$OUT/peer.test" .)
  if [ "$profile" = relay ]; then
    (
      cd engine
      go mod download github.com/syncthing/syncthing
      syncthing_src="$(go list -m -f '{{.Dir}}' github.com/syncthing/syncthing)"
      go -C "$syncthing_src" build -mod=readonly -o "$OUT/" ./cmd/stdiscosrv ./cmd/strelaysrv
    )
  fi
fi

if [ "${RESILIENCE_REPLAY:-0}" = 1 ]; then args+=(--trace "$ROOT/.build/resilience-replay.json"); fi
run=(python3 "$ROOT/dev/resilience/run.py" "${args[@]}" --apk "$ROOT/app/build/outputs/apk/debug/app-debug.apk"
  --viewer "$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
  --peer "$OUT/peer.test" --out "$OUT" --host-ip "$HOST_IP" --bind-ip "$BIND_IP")
if [ "$shrink" = 1 ]; then
  [ "$DEVICE_TOOL" = adb ] || { printf 'shrink requires a connected CI emulator\n' >&2; exit 2; }
  [ -f "$OUT/peer.test" ] || { printf 'shrink requires the artifacts of the failing run\n' >&2; exit 2; }
  python3 "$ROOT/dev/resilience/replay.py" --source "$OUT" --output "$ROOT/.build/resilience-shrink" -- "${run[@]}"
elif [ "$DEVICE_TOOL" = adb ]; then
  if [ -n "${RESILIENCE_ROUND_BUDGET:-}" ]; then
    # A run that outlasts its budget is recorded, so CI reports a budget failure (replay.py).
    status=0 started=$SECONDS
    timeout --kill-after=10 "$RESILIENCE_ROUND_BUDGET" "${run[@]}" || status=$?
    # 124: timeout ended the run; 137: it had to kill it after the grace period.
    if [ "$status" = 124 ] || { [ "$status" = 137 ] && [ $((SECONDS - started)) -ge "$RESILIENCE_ROUND_BUDGET" ]; }; then
      if [ -f "$OUT/verdict.json" ]; then
        # The verdict came first: it decides, and only the teardown was cut short.
        printf '::warning::The %s s budget cut the teardown after the verdict; diagnostics may be missing\n' \
          "$RESILIENCE_ROUND_BUDGET"
        status=1
        if python3 -I -c 'import json, sys; sys.exit(json.load(open(sys.argv[1]))["result"] != "pass")' \
          "$OUT/verdict.json"; then
          status=0
        fi
      else
        printf '{"budget": %s, "exit": %s}\n' "$RESILIENCE_ROUND_BUDGET" "$status" >"$OUT/budget.json"
        printf 'RESILIENCE BUDGET: the run outlasted its %s s budget\n' "$RESILIENCE_ROUND_BUDGET" >&2
      fi
    fi
    exit "$status"
  else
    "${run[@]}"
  fi
else
  android-broker run --device phone --api "${E2E_API:-36}" --wait 900 -- "${run[@]}"
fi
