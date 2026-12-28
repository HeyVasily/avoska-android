#!/usr/bin/env bash
# Retakes docs/design/screenshots/<scene>-<light|dark>.png on an emulator from android-broker.
# Builds the debug app, opens each debug scene (app/src/debug/.../DebugHooks.kt) in both
# themes, and saves the PNGs at 540 x 960 with an 8-bit palette (needs ImageMagick).
# Usage: bash dev/screenshots.sh [scene...]
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

# Keep in sync with DebugHooks.scenes, except the store-* scenes that docs/store/capture.sh takes.
all_scenes=(files-tap-download files-metered-download files-partly-selected folders files files-first files-getting-list files-empty files-on-device files-syncing files-syncing-small files-menu files-menu-small files-search folders-search files-sort-menu files-remove files-offline files-no-player files-allow-installs
  files-delete files-rename files-changes files-changes-menu pending-changes files-request pending-request setup-request computer-rename computer-ignored files-folder-menu files-folder-download files-folder-delete share
  files-bar-mobile files-bar-mobile-small files-bar-large-wait files-bar-send files-bar-failed files-once files-once-both files-once-send files-once-roaming
  status-wifi status-not-found status-not-found-small status-folder-paused files-failed pending-changes-failed setup-not-found setup-not-found-small
  settings settings-backup backup-save backup-save-id backup-password backup-restore backup-restore-refused backup-restore-first settings-reset reset reset-confirm reset-small reset-confirm-small restore-notice changes-network large-network large-file-size data-used view-log network-servers network-servers-addresses network-servers-custom device-id add-device setup-waiting setup-folders setup-offers setup-scanner files-finish-setup files-selection-lost
  folder-password folder-password-wrong files-stale-list files-refreshing player player-bar)

# Runs on the leased emulator: android-broker sets ANDROID_SERIAL and ADB_SERVER_SOCKET.
capture() {
  local apk=$1 out=$2 theme scene
  shift 2
  local system_ui=(python3 -B -m dev.e2e.device)
  # A freshly booted emulator on a busy host can stay loaded for minutes, and System UI then
  # stops responding; wait for the load to settle before checking the screen.
  "${system_ui[@]}" settle "$out"
  "${system_ui[@]}" wait "$out"
  adb shell getprop ro.build.fingerprint
  adb install -r -t "$apk" >/dev/null
  adb shell pm grant app.avoska android.permission.CAMERA
  # SystemUI demo mode: fixed clock, full battery and Wi-Fi, no notification icons.
  adb shell settings put global sysui_demo_allowed 1
  local demo=(am broadcast -a com.android.systemui.demo -e command)
  clean_status_bar() {
    adb shell "${demo[@]}" enter >/dev/null
    adb shell "${demo[@]}" clock -e hhmm 1200 >/dev/null
    adb shell "${demo[@]}" battery -e level 100 -e plugged false >/dev/null
    adb shell "${demo[@]}" network -e wifi show -e level 4 -e fully true >/dev/null
    adb shell "${demo[@]}" notifications -e visible false >/dev/null
  }
  clean_status_bar
  local screen=normal wanted
  for theme in light dark; do
    "${system_ui[@]}" check "$out"
    if [ "$theme" = dark ]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
    sleep 2
    for scene in "$@"; do
      "${system_ui[@]}" check "$out"
      adb shell am force-stop app.avoska
      # The -small scenes: a screen 320 dp wide with text at twice its size.
      case $scene in *-small) wanted=small ;; *) wanted=normal ;; esac
      if [ "$wanted" != "$screen" ]; then
        if [ "$wanted" = small ]; then
          adb shell 'wm size 640x1136; wm density 320; settings put system font_scale 2.0'
        else
          adb shell 'wm size reset; wm density reset; settings put system font_scale 1.0'
        fi
        screen=$wanted
        # System UI draws its bars again for the new screen and leaves demo mode.
        sleep 5
        clean_status_bar
      fi
      adb shell am start -W -n app.avoska/.MainActivity --es scene "$scene" >/dev/null
      sleep 3
      "${system_ui[@]}" capture "$out/$scene-$theme.png"
      printf 'captured %s-%s\n' "$scene" "$theme"
    done
  done
  adb shell 'cmd uimode night no; wm size reset; wm density reset; settings put system font_scale 1.0'
  adb shell "${demo[@]}" exit >/dev/null
  if adb logcat -d -b crash | grep 'app.avoska' >/dev/null; then
    adb logcat -d -b crash
    return 1
  fi
}

if [ "${1:-}" = --capture ]; then
  shift
  capture "$@"
  exit
fi

for tool in android-broker convert python3; do
  command -v "$tool" >/dev/null || { printf '%s is required\n' "$tool" >&2; exit 1; }
done
scenes=("$@")
[ "${#scenes[@]}" -gt 0 ] || scenes=("${all_scenes[@]}")
for scene in "${scenes[@]}"; do
  case " ${all_scenes[*]} " in
    *" $scene "*) ;;
    *) printf 'unknown scene: %s\n' "$scene" >&2; exit 1 ;;
  esac
done

./gradlew --console=plain -q assembleDebug
apk="$PWD/app/build/outputs/apk/debug/app-debug.apk"
raw="$(mktemp -d)"
trap 'rm -rf "$raw"' EXIT
android-broker run --device phone --api "${SCREENSHOT_API:-36}" --wait 900 -- \
  bash "$PWD/dev/screenshots.sh" --capture "$apk" "$raw" "${scenes[@]}"

out=docs/design/screenshots
for png in "$raw"/*.png; do
  convert "$png" -resize 540x960 -strip -colors 256 "PNG8:$out/$(basename "$png")"
done
printf 'saved %d screenshots in %s\n' "$(find "$raw" -name '*.png' | wc -l)" "$out"
