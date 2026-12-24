#!/usr/bin/env bash
# Measures the app with a folder of many files on a connected emulator (docs/ci.md, "Large folders").
#
# Usage: bash dev/large-folders.sh --files N [--download M] [--ram MIB]
# Env: ANDROID_HOME, ANDROID_NDK_HOME (as for dev/build-app.sh); ANDROID_SERIAL selects the emulator,
#   which must reach this host at 10.0.2.2 (E2E_HOST_IP overrides it).
# Results: .build/large-folders/ (summary.md, result.json, logcat).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/large-folders"
cd "$ROOT"
mkdir -p "$OUT"
./gradlew --console=plain "${AVOSKA_GRADLE_INFO:--q}" --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} assembleDebug
(cd engine && go test -c -tags noassets -o "$ROOT/.build/large-folders-peer.test" .)
exec python3 dev/large-folders/measure.py "$@" --apk "$ROOT/app/build/outputs/apk/debug/app-debug.apk" \
  --peer "$ROOT/.build/large-folders-peer.test" --out "$OUT" --host-ip "${E2E_HOST_IP:-10.0.2.2}"
