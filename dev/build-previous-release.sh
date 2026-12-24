#!/usr/bin/env bash
# Builds the debug app of the last release before this commit, for the upgrade scenario
# (docs/verification.md, "Upgrade"). Both builds get this machine's debug key, so Android takes
# one as an update of the other.
#
# Usage: bash dev/build-previous-release.sh
# Needs the release tags. Writes .build/previous-release/app-debug.apk and tag.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
OUT="$ROOT/.build/previous-release"
# The highest release in this commit's history, also through a merged branch, but not this commit.
tag="$(git tag --list 'v[0-9]*' --merged HEAD --no-contains HEAD --sort=-version:refname | sed -n 1p)"
[ -n "$tag" ] || { printf 'no release tag before this commit\n' >&2; exit 1; }
python3 -I - "$OUT" <<'PY'
from pathlib import Path
from shutil import rmtree
import sys

out = Path(sys.argv[1])
if out.is_symlink() or out.parent.is_symlink():
    sys.exit("Refusing to clean a symlinked output path")
if out.exists():
    rmtree(out)
PY
mkdir -p "$OUT/src"
git archive "$tag" | tar -x -C "$OUT/src"
cd "$OUT/src"
ndk="$ANDROID_HOME/ndk/$(sed -n 's/^NDK_VERSION=//p' dev/build-bridge.sh)"
[ -d "$ndk" ] || env -u GITHUB_ENV bash dev/install-ndk.sh
printf 'building the debug app of %s\n' "$tag"
ANDROID_NDK_HOME="$ndk" ./gradlew --console=plain -q --dependency-verification strict :app:assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk "$OUT/app-debug.apk"
printf '%s\n' "$tag" >"$OUT/tag"
