#!/usr/bin/env bash
# Measures Syncthing's maintenance on the database that TestDatabaseMaintenance kept, on a connected
# x86_64 emulator with a root shell (docs/ci.md, "Large folders").
#
# Usage: ENGINE_DATABASE_DIR=DIR bash dev/large-folders-database.sh
# Env: ANDROID_NDK_HOME; ANDROID_SERIAL selects the emulator.
# Results: .build/large-folders/database-device.log.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/.build/large-folders"
DEVICE=/data/local/tmp/database
mkdir -p "$OUT"
cd "$ROOT/engine"
CGO_ENABLED=1 GOOS=android GOARCH=amd64 \
  CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android34-clang" \
  go test -c -tags noassets -ldflags=-checklinkname=0 -o "$ROOT/.build/engine-android.test" .
adb root
adb wait-for-device
adb shell mkdir -p "$DEVICE/tmp"
adb push "$ROOT/.build/engine-android.test" "$DEVICE/engine.test" >/dev/null
adb push "$ENGINE_DATABASE_DIR" "$DEVICE/kept" >/dev/null
adb shell "cd $DEVICE && HOME=$DEVICE TMPDIR=$DEVICE/tmp ENGINE_DATABASE_DIR=$DEVICE/kept ./engine.test \
  -test.v -test.timeout=120m -test.run '^TestMaintenanceInterrupted\$'" 2>&1 | tee "$OUT/database-device.log"
