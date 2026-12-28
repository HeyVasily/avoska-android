#!/usr/bin/env bash
# Searches for new failing inputs of the bridge's fuzz targets (engine/bridge/fuzz_test.go).
# See docs/verification.md, "Exploratory checks".
#
# Usage: bash dev/fuzz-engine.sh [time per target, default 30s] [target...]
#
# Go writes a failing input to engine/bridge/testdata/fuzz/<target>/. Commit it with the fix:
# from then on every run of the bridge tests checks it.
# Results: .build/engine/fuzz.log, .build/engine/fuzz.verdict.json.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/engine"
mkdir -p "$OUT"
cd "$ROOT/engine"
time="${1:-30s}"
targets=("${@:2}")
if [ "${#targets[@]}" = 0 ]; then
  listed="$(go test -tags noassets -list '^Fuzz' ./bridge)"
  mapfile -t targets < <(grep '^Fuzz' <<<"$listed")
  [ "${#targets[@]}" -gt 0 ] || { printf 'no fuzz targets\n' >&2; exit 1; }
fi
# The partial download target syncs files to disk, which only a memory file system does fast.
if [ -d /dev/shm ]; then export TMPDIR=/dev/shm; fi
status=0
: >"$OUT/fuzz.log"
for target in "${targets[@]}"; do
  printf '== %s\n' "$target"
  go test -tags noassets ./bridge -run '^$' -fuzz "^$target\$" -fuzztime "$time" -fuzzminimizetime 5s \
    -parallel "${FUZZ_WORKERS:-4}" 2>&1 | tee -a "$OUT/fuzz.log" || status=$?
done
exec python3 -B "$ROOT/dev/explore/findings.py" fuzz "$OUT/fuzz.log" "$status" "$OUT/fuzz.verdict.json"
