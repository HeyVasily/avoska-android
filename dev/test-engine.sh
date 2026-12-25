#!/usr/bin/env bash
# Host-side Syncthing behaviour tests (engine/). Builds the test binary, then
# runs it in a loopback-only network namespace when unshare is available, so
# nothing can reach beyond 127.0.0.1.
#
# Usage: bash dev/test-engine.sh [go test flags, e.g. -test.run 'TestPaused']
#
#   --race runs the bridge package three times in random order with Go's race detector instead
#   (docs/verification.md, "Exploratory checks"); go test flags follow it.
#
# Heavier runs (see engine/README.md):
#   ENGINE_CYCLES=50                     start/stop cycles (default 20)
#   ENGINE_INDEX_SCALE=1                opt in to the 20 GB index test
#   ENGINE_LOG=1                         Syncthing debug logs to stderr
#   ENGINE_NETNS=0                       do not use a network namespace
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/engine"
mkdir -p "$OUT"
cd "$ROOT/engine"

race=0
if [ "${1:-}" = --race ]; then
  race=1
  shift
  go test -c -race -tags noassets -o "$OUT/bridge-race.test" ./bridge
else
  go vet -tags noassets ./...
  go test -c -tags noassets -o "$OUT/engine.test" .
  go test -c -tags noassets -o "$OUT/bridge.test" ./bridge
fi
# The relay server from the pinned module, for the local peer tests.
go build -o "$OUT/strelaysrv" github.com/syncthing/syncthing/cmd/strelaysrv
export ENGINE_RELAY_BIN="$OUT/strelaysrv"

wrap=()
# The namespace needs unshare (unprivileged user namespaces) and ip (to bring
# up loopback inside it). Without either, fall back and say so.
if [ "${ENGINE_NETNS:-1}" = 0 ]; then
  printf 'network namespace disabled (ENGINE_NETNS=0)\n' >&2
elif ! command -v ip >/dev/null; then
  printf 'warning: ip not found; running without a network namespace (set ENGINE_NETNS=0 to silence)\n' >&2
elif ! unshare -rn ip link set lo up 2>/dev/null; then
  printf 'warning: unshare -rn not permitted; running without a network namespace (set ENGINE_NETNS=0 to silence)\n' >&2
else
  printf 'running in a loopback-only network namespace\n'
  # shellcheck disable=SC2016 # expanded by the inner shell
  wrap=(unshare -rn sh -c 'ip link set lo up && exec "$@"' sh)
fi

start=$(date +%s)
status=0
if [ "$race" = 1 ]; then
  # A process for each pass, so one that crashes or hangs leaves the others and its exit code.
  passes=3
  for pass in $(seq "$passes"); do
    status=0
    (cd bridge && "${wrap[@]}" "$OUT/bridge-race.test" -test.shuffle=on -test.timeout=8m "$@") 2>&1 || status=$?
    printf '\nrace pass %d exited %d\n' "$pass" "$status"
  done | tee "$OUT/race.log"
  exec python3 -B "$ROOT/dev/explore/findings.py" race "$OUT/race.log" "$passes" "$OUT/race.verdict.json"
fi
# Run the bridge package tests first, then the host integration suite.
{
  (cd bridge && "${wrap[@]}" "$OUT/bridge.test" -test.v -test.count=1 -test.timeout=5m) || exit 1
  "${wrap[@]}" "$OUT/engine.test" -test.v -test.count=1 -test.timeout=60m "$@"
} 2>&1 | sed -u -e '/^=== \(RUN\|PAUSE\|CONT\)/d' | tee "$OUT/test.log" || status=$?
printf 'engine tests: exit %d after %ds (log: .build/engine/test.log)\n' "$status" "$(( $(date +%s) - start ))"
exit "$status"
