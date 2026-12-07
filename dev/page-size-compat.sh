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
# shellcheck source=dev/device-wait.sh
source "$(dirname "${BASH_SOURCE[0]}")/device-wait.sh"

value() {
  local dump mode
  dump="$(device_dump "dumpsys package $(device_quote "$pkg")")" || return 2
  mode="$(sed -n 's/^ *pageSizeCompat=//p' <<<"$dump")"
  [[ "$mode" =~ ^[0-9]+$ ]] || { printf 'invalid pageSizeCompat for %s: %s\n' "$pkg" "$mode" >&2; return 2; }
  printf '%s\n' "$mode"
}

case "$mode" in
  value) value ;;
  check)
    page="$(device_read 'getconf PAGE_SIZE')"
    [[ "$page" =~ ^[1-9][0-9]*$ ]] || { printf 'invalid page size: %s\n' "$page" >&2; exit 2; }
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
