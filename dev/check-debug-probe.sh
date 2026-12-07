#!/usr/bin/env bash
# The end-to-end test's state probe (app.avoska.probe.EngineProbeProvider) and the resilience
# suite's engine commands (app.avoska.probe.EngineCommandProvider) ship only in the debug build: the
# debug APK's manifest has both, exported and guarded by android.permission.DUMP, and the release
# App Bundle has no trace of them, neither in its manifest nor in any other file.
#
# Usage: bash dev/check-debug-probe.sh <debug apk> <release aab>
# Needs ANDROID_HOME (aapt2 from build-tools 37.0.0) and Java (the pinned bundletool).
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ $# -eq 2 ] || { printf 'usage: %s <debug apk> <release aab>\n' "$0" >&2; exit 2; }
debug=$1
release=$2
status=0
fail() { printf 'debug probe: %s\n' "$*" >&2; status=1; }

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
aapt2="$sdk/build-tools/37.0.0/aapt2"
if [ ! -f "$debug" ]; then
  fail "no debug APK at $debug"
elif ! manifest="$("$aapt2" dump xmltree --file AndroidManifest.xml "$debug")"; then
  fail "aapt2 could not read the manifest of $debug"
else
  for entry in EngineProbeProvider:app.avoska.e2e EngineCommandProvider:app.avoska.e2e.command; do
    class=${entry%%:*}
    authority=${entry#*:}
    provider="$(python3 -I -c '
import re, sys
text = sys.stdin.read()
for block in re.split(r"\n\s*E: ", text):
    if block.startswith("provider") and "app.avoska.probe." + sys.argv[1] + "\"" in block:
        print(block)
' "$class" <<<"$manifest")"
    if [ -z "$provider" ]; then
      fail "the debug APK has no $class"
    else
      grep -q "android:authorities.*\"${authority//./\\.}\"" <<<"$provider" || fail "the authority of $class is not $authority"
      grep -q 'android:permission.*"android\.permission\.DUMP"' <<<"$provider" || fail "$class is not guarded by DUMP"
      grep -q 'android:exported.*=true' <<<"$provider" || fail "$class is not exported"
    fi
  done
fi

if [ ! -f "$release" ]; then
  fail "no release App Bundle at $release"
elif ! bundletool="$(bash "$ROOT/dev/pinned-tool.sh" bundletool)"; then
  fail "bundletool is not available"
elif ! manifest="$(java -jar "$bundletool" dump manifest --bundle="$release")"; then
  fail "bundletool could not read the manifest of $release"
else
  grep -q '<manifest' <<<"$manifest" || fail "bundletool printed no manifest for $release"
  if grep -qE 'EngineProbe|EngineCommand|app\.avoska\.e2e' <<<"$manifest"; then
    fail "the release manifest names the state probe or the engine commands"
  fi
  # Every file of the bundle, compressed or not: no class, string or resource names them.
  found="$(python3 -I - "$release" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    for name in z.namelist():
        data = z.read(name)
        needles = (b"EngineProbe", b"EngineCommand", b"app.avoska.e2e", b"engine-probe-download-requests.jsonl",
                   "EngineProbe".encode("utf-16-le"), "EngineCommand".encode("utf-16-le"))
        for needle in needles:
            if needle in data or needle in name.encode():
                print(name)
                break
PY
)" || fail "could not read $release"
  [ -z "$found" ] || fail "the release bundle names the state probe or the engine commands in: ${found//$'\n'/, }"
fi
[ "$status" -eq 0 ] && printf 'debug probe and commands: only in the debug build (%s; %s has none)\n' "$debug" "$release"
exit "$status"
