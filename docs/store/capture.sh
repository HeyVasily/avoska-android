#!/usr/bin/env bash
# Retakes the plain Google Play screenshots docs/store/screenshots/<scene>-<light|dark>.png at the
# emulator's full 1080 x 1920, as 24-bit PNGs without alpha, and the landing page's
# site/img/<scene>-<light|dark>.png at 720 x 1280 with an 8-bit palette, all in one run. Uses the
# capture step of dev/screenshots.sh (debug scenes, SystemUI demo mode) on an emulator from
# android-broker.
# Needs android-broker, ImageMagick, Go and NDK r30 for the app build (docs/ci.md).
# Usage: bash docs/store/capture.sh
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

# Keep in sync with SHOTS in docs/store/render.py.
scenes=(store-files store-files-on-device store-files-menu store-share changes-network store-files-syncing store-files-search add-device)
# The pictures of site/index.html.
site_scenes=(store-setup store-files store-files-syncing store-files-on-device store-status)

for tool in android-broker convert; do
  command -v "$tool" >/dev/null || { printf '%s is required\n' "$tool" >&2; exit 1; }
done
./gradlew --console=plain -q assembleDebug
apk="$PWD/app/build/outputs/apk/debug/app-debug.apk"
# Raw captures stay in .build/store/raw; each run overwrites them.
raw="$PWD/.build/store/raw"
mkdir -p "$raw"
mapfile -t all < <(printf '%s\n' "${scenes[@]}" "${site_scenes[@]}" | sort -u)
android-broker run --device phone --api "${SCREENSHOT_API:-36}" --wait 900 -- \
  bash "$PWD/dev/screenshots.sh" --capture "$apk" "$raw" "${all[@]}"

out=docs/store/screenshots
mkdir -p "$out" site/img
for scene in "${scenes[@]}"; do
  for theme in light dark; do
    convert "$raw/$scene-$theme.png" -strip -alpha off "PNG24:$out/$scene-$theme.png"
  done
done
for scene in "${site_scenes[@]}"; do
  for theme in light dark; do
    convert "$raw/$scene-$theme.png" -resize 720x1280 -strip -colors 256 "PNG8:site/img/$scene-$theme.png"
  done
done
printf 'saved %d screenshots in %s and %d in site/img\n' \
  "$((${#scenes[@]} * 2))" "$out" "$((${#site_scenes[@]} * 2))"
