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
print("\n".join(map(str, codes)))' "$work/package.json")
[ "${#codes[@]}" -gt 0 ] || { printf 'fetch-vlc: F-Droid lists no versions\n' >&2; exit 1; }

for code in "${codes[@]}"; do
  apk="$work/$code.apk"
  # Only skip a higher code when its complete APK proves it targets another ABI.
  fetch "https://f-droid.org/repo/${package}_$code.apk" "$apk"
  name="$(python3 -I - "$apk" "$work/package.json" "$code" <<'PYCODE'
import json, sys, zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    if "AndroidManifest.xml" not in apk.namelist() or apk.testzip() is not None:
        sys.exit("fetch-vlc: invalid APK contents")
    abis = {p.split("/")[1] for p in apk.namelist() if p.startswith("lib/") and p.endswith(".so")}
    if not abis:
        sys.exit("fetch-vlc: APK has no native libraries")
    if "x86_64" not in abis:
        print("incompatible")
        sys.exit(0)
packages = json.load(open(sys.argv[2]))["packages"]
print(next((p["versionName"] for p in packages if str(p["versionCode"]) == sys.argv[3]), "unknown"))
PYCODE
)"
  [ "$name" != incompatible ] || continue
  mv -- "$apk" "$out"
  printf 'fetch-vlc: VLC %s (version code %s) for x86_64 in %s\n' "${name:-unknown}" "$code" "$out"
  exit 0
done
printf 'fetch-vlc: no x86_64 APK among version codes %s\n' "${codes[*]}" >&2
exit 1
