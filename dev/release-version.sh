#!/usr/bin/env bash
# Print the source release tag, validating a supplied Git ref name when present.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
version="$(sed -nE 's/^[[:space:]]*versionName = "([0-9]+\.[0-9]+\.[0-9]+)"$/\1/p' app/build.gradle.kts)"
code="$(sed -nE 's/^[[:space:]]*versionCode = ([1-9][0-9]*)$/\1/p' app/build.gradle.kts)"
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ || ! "$code" =~ ^[1-9][0-9]*$ ]]; then
  printf 'Expected literal versionName N.N.N and positive versionCode in app/build.gradle.kts\n' >&2
  exit 1
fi
if [[ $# -gt 0 && "$1" != "v$version" ]]; then
  printf 'Release tag %s must match v%s from app/build.gradle.kts\n' "$1" "$version" >&2
  exit 1
fi
test -s "docs/releases/v$version.md"
printf 'v%s\n' "$version"
