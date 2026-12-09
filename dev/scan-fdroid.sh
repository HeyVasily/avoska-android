#!/usr/bin/env bash
# Scan a disposable copy of tracked source with pinned fdroidserver.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

python3 -m venv "$RUNNER_TEMP/fdroid-venv"
python="$RUNNER_TEMP/fdroid-venv/bin/python"
"$python" -m pip install --require-hashes --only-binary=:all: --no-deps \
  -r dev/fdroid-build-requirements.txt
# Build the source-only releases with the pinned backend, without reusing cached builds.
"$python" -m pip install --require-hashes --no-build-isolation --no-deps --no-cache-dir \
  --only-binary=:all: --no-binary=args,clint,fdroidserver,sdkmanager \
  -r dev/fdroid-requirements.txt
"$python" -m pip check

scan_dir="$(mktemp -d "$RUNNER_TEMP/fdroid-scan.XXXXXX")"
mkdir -p "$scan_dir/metadata" "$scan_dir/build/app.avoska"
# The scanner removes Gradle wrapper files. Give it a disposable copy.
git archive HEAD | tar -x -C "$scan_dir/build/app.avoska"
printf '{}\n' > "$scan_dir/metadata/app.avoska.yml"
cd "$scan_dir"
export XDG_CACHE_HOME="$scan_dir/cache"
scanner="$RUNNER_TEMP/fdroid-venv/bin/fdroid"
# Refresh separately so a failed signature download fails the step.
"$scanner" scanner --refresh
scan_status=0
"$scanner" scanner --exit-code app.avoska 2>&1 | tee scan.log || scan_status=$?
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    printf '### F-Droid source scan\n\n'
    sed 's/^/    /' scan.log
  } >> "$GITHUB_STEP_SUMMARY"
fi
# fdroidserver 2.4.6 can log source scan exceptions and still exit zero.
if grep -Eq 'WARNING: (Could not scan app |VCS error while scanning app )' scan.log; then
  exit 1
fi
exit "$scan_status"
