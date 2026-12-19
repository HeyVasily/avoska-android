#!/usr/bin/env bash
# The APKs that devices get from two App Bundles are the same: bundletool build-apks (the default
# split APK set that Play generates from) runs on each bundle with one throwaway key, and every
# generated APK, and the table of contents, must be byte-identical. The bundles themselves may
# differ (docs/verification.md#release-apk-and-app-bundle).
# Usage: compare-bundle-apks.sh <aab> <aab>
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ $# -eq 2 ] || { printf 'usage: %s <aab> <aab>\n' "$0" >&2; exit 2; }
bundletool="$(bash "$ROOT/dev/pinned-tool.sh" bundletool)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
umask 077
openssl rand -hex 24 > "$work/password"
KEY_PASSWORD="$(cat "$work/password")"
export KEY_PASSWORD
keytool -genkeypair -storetype PKCS12 -keystore "$work/key.p12" -alias compare \
  -storepass:env KEY_PASSWORD -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=Avoska APK set compare' \
  2> /dev/null
for i in 1 2; do
  java -jar "$bundletool" build-apks --bundle="${!i}" --output="$work/$i.apks" \
    --ks="$work/key.p12" --ks-key-alias=compare --ks-pass="file:$work/password" > /dev/null
done
python3 -I - "$work/1.apks" "$work/2.apks" "$1" "$2" <<'PY'
import sys, zipfile
first, second = (zipfile.ZipFile(p) for p in sys.argv[1:3])
names = sorted(set(first.namelist()) | set(second.namelist()))
differ = [n for n in names if n not in first.namelist() or n not in second.namelist()
          or first.read(n) != second.read(n)]
for n in differ:
    print(f"::error::{n} generated from {sys.argv[3]} and {sys.argv[4]} differs")
print(f"{len(names) - len(differ)} of {len(names)} APK set entries identical")
sys.exit(1 if differ else 0)
PY
