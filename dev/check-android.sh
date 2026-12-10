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
# Lint reads sources lazily, so a source change during the build can crash its Kotlin analysis
# (docs/ci.md). The SHA-256 of every file under the source roots, by path, before and after Gradle.
# Kept in variables, so each invocation has its own and nothing is left behind.
inventory() {
  find app/src engine -type f -print0 | sort -z | xargs -0 -r sha256sum --
}
if ! before="$(inventory)"; then
  printf 'source inventory before the build failed\n' >&2
  exit 1
fi
# --continue runs every task that can still run, so one failure does not hide the others.
# Strict verification overrides a lenient or off setting in gradle.properties.
bash gradlew --no-daemon --continue --stacktrace --dependency-verification strict \
  ${AVOSKA_GRADLE_OFFLINE:+"--offline"} ${AVOSKA_GRADLE_INFO:+"$AVOSKA_GRADLE_INFO"} \
  lint testDebugUnitTest assembleDebug bundleRelease assembleDebugAndroidTest \
  checkDebugOpenSourceLicenses checkReleaseOpenSourceLicenses || status=1
# sha256sum prefixes the line with a backslash for a name it escapes; the path follows the hash.
if after="$(inventory)" && changes="$(awk '
    $0 == "" { next }
    { hash = $1; path = substr($0, length($1) + 3) }
    NR == FNR { old[path] = hash; next }
    !(path in old) { print "added " path; next }
    old[path] != hash { print "changed " path }
    { delete old[path] }
    END { for (path in old) print "removed " path }
  ' <(printf '%s\n' "$before") <(printf '%s\n' "$after") | sort)"; then
  if [ -n "$changes" ]; then
    printf 'sources changed during the build: %s; rerun on unchanged sources\n' "${changes//$'\n'/, }" >&2
    status=1
  fi
else
  printf 'source comparison after the build failed\n' >&2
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
