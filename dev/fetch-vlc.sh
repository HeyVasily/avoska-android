#!/usr/bin/env bash
# Downloads the latest VLC release from F-Droid for the end-to-end VLC stage (docs/ci.md):
# the newest version code whose APK has x86_64 libraries. F-Droid publishes one APK per ABI
# with neighbouring version codes. Runs before the emulator boots, so a failed fetch is its own
# failure, not a test failure.
#
# Usage: bash dev/fetch-vlc.sh OUT.apk
set -euo pipefail
out=${1:?usage: fetch-vlc.sh OUT.apk}
package=org.videolan.vlc
work="$(mktemp -d)"
trap 'python3 -I -c "from shutil import rmtree; import sys; rmtree(sys.argv[1])" "$work"' EXIT
fetch() { curl -fsSL --retry 4 --retry-delay 5 --retry-all-errors -o "$2" "$1"; }

fetch "https://f-droid.org/api/v1/packages/$package" "$work/package.json"
# Every listed version, newest first; the suggested one is among them.
mapfile -t codes < <(python3 -I -c '
import json, sys
d = json.load(open(sys.argv[1]))
codes = sorted({p["versionCode"] for p in d.get("packages", [])} | {d["suggestedVersionCode"]}, reverse=True)
print("\n".join(map(str, codes[:8])))' "$work/package.json")
[ "${#codes[@]}" -gt 0 ] || { printf 'fetch-vlc: F-Droid lists no versions\n' >&2; exit 1; }

for code in "${codes[@]}"; do
  apk="$work/$code.apk"
  fetch "https://f-droid.org/repo/${package}_$code.apk" "$apk" || continue
  name="$(python3 -I - "$apk" "$work/package.json" "$code" <<'PY'
import json, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    if not any(n.startswith("lib/x86_64/") for n in z.namelist()):
        sys.exit(1)
for p in json.load(open(sys.argv[2])).get("packages", []):
    if str(p["versionCode"]) == sys.argv[3]:
        print(p["versionName"])
        break
PY
)" || continue
  mv -- "$apk" "$out"
  printf 'fetch-vlc: VLC %s (version code %s) for x86_64 in %s\n' "${name:-unknown}" "$code" "$out"
  exit 0
done
printf 'fetch-vlc: no x86_64 APK among version codes %s\n' "${codes[*]}" >&2
exit 1
