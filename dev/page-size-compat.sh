#!/usr/bin/env bash
# Page size compatibility mode of the installed app on the connected device (ANDROID_SERIAL).
# On 16 KB pages Android runs an app whose libraries are not 16 KB-aligned in compatibility mode.
# `dumpsys package` shows why as pageSizeCompat (the PAGE_SIZE_APP_COMPAT_FLAG_* bits of
# ApplicationInfo): 0 for no reason and no manifest override.
#
# Usage: bash dev/page-size-compat.sh value [package]   prints the value
#        bash dev/page-size-compat.sh check [package]   on 16 KB pages, fails unless it is 0;
#                                                       on other page sizes, says so and passes
set -euo pipefail
mode="${1:?usage: page-size-compat.sh value|check [package]}"
pkg="${2:-app.avoska}"

value() {
  local dump
  dump="$(adb shell dumpsys package "$pkg")" || { printf 'could not read dumpsys package %s\n' "$pkg" >&2; return 1; }
  tr -d '\r' <<<"$dump" | sed -n 's/^ *pageSizeCompat=//p' | sed -n 1p
}

case "$mode" in
  value) value ;;
  check)
    page="$(adb shell getconf PAGE_SIZE | tr -d '\r')"
    if [ "$page" != 16384 ]; then
      printf 'page size %s: no page size compatibility mode to check\n' "$page"
      exit 0
    fi
    v="$(value)"
    printf 'pageSizeCompat of %s: %s\n' "$pkg" "${v:-missing}"
    [ "$v" = 0 ] || { printf '::error::pageSizeCompat of %s is %s, expected 0: page size compatibility mode\n' "$pkg" "${v:-missing}"; exit 1; }
    ;;
  *) printf 'usage: page-size-compat.sh value|check [package]\n' >&2; exit 2 ;;
esac
