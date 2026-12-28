#!/usr/bin/env bash
# Opens every debug scene and walks the app at random on a connected emulator.
# See docs/verification.md, "Exploratory checks".
#
# Usage: bash dev/walk.sh [--scenes all|none|NAME,...] [--seed N [--episode N]] [--minutes N]
# Results: .build/explore/result.txt, trails.txt with every action, finding-*.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
./gradlew --console=plain "${AVOSKA_GRADLE_INFO:--q}" --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} assembleDebug
exec python3 -B -m dev.explore.walk --apk app/build/outputs/apk/debug/app-debug.apk \
  --screens e2e/build/outputs/apk/debug/e2e-debug.apk "$@"
