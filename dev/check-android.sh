#!/usr/bin/env bash
# Android build checks: Lint, unit tests, a debug build, the release App Bundle and the instrumented
# test APK (compiled only; it runs on an emulator in .github/workflows/emulator.yml), then the
# 16 KB checks on the debug APK and on the APKs generated from the bundle, and that the state probe
# is in the debug build only.
# Runs every step and reports each failure. Does nothing until the Gradle project exists.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 1
if [ ! -f gradlew ]; then
  printf 'no Gradle project yet: Android checks skipped\n'
  exit 0
fi
status=0
# Lint reads sources lazily, so an edit during the build can crash its Kotlin analysis (docs/ci.md).
mkdir -p .build && touch .build/check-android-start
# --continue runs every task that can still run, so one failure does not hide the others.
# Strict verification overrides a lenient or off setting in gradle.properties.
bash gradlew --no-daemon --continue --stacktrace --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} ${AVOSKA_GRADLE_INFO:+"$AVOSKA_GRADLE_INFO"} \
  lint testDebugUnitTest assembleDebug bundleRelease assembleDebugAndroidTest \
  checkDebugOpenSourceLicenses checkReleaseOpenSourceLicenses || status=1
changed="$(find app/src engine -type f -newer .build/check-android-start | sort | paste -sd ' ')"
if [ -n "$changed" ]; then
  printf 'sources changed during the build: %s; rerun on unchanged sources\n' "$changed" >&2
  status=1
fi
# The expected outputs by name, so a missing one fails instead of being skipped.
bash dev/check-16kb.sh app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/bundle/release/app-release.aab || status=1
# The end-to-end test's state probe is in the debug APK and nowhere in the release bundle.
bash dev/check-debug-probe.sh app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/bundle/release/app-release.aab || status=1
python3 -B dev/test-license-check.py || status=1
exit "$status"
