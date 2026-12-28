#!/usr/bin/env bash
# All local CI checks. Runs every check and reports each failure.
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 1
failed=()
for check in check-secrets check-repo lint-workflows lint-e2e check-android; do
  printf '== %s\n' "$check"
  bash "dev/$check.sh" || failed+=("$check")
done
printf '== lint-workflows --self-test\n'
bash dev/lint-workflows.sh --self-test || failed+=("lint-workflows --self-test")
printf '== lint-e2e --self-test\n'
bash dev/lint-e2e.sh --self-test || failed+=("lint-e2e --self-test")
printf '== device waits\n'
python3 dev/test-device-wait.py || failed+=("device waits")
printf '== crash coverage\n'
python3 dev/test-crash-coverage.py || failed+=("crash coverage")
printf '== emulator readiness\n'
python3 dev/test-emulator-attempts.py || failed+=("emulator readiness")
printf '== emulator memory diagnostics\n'
python3 -B dev/test-emulator-memory.py || failed+=("emulator memory diagnostics")
printf '== end-to-end host tests\n'
python3 -B -m unittest discover -s dev/e2e || failed+=("end-to-end host tests")
printf '== resilience host tests\n'
python3 -B -m unittest discover -s dev/resilience/tests -t dev/resilience/tests || failed+=("resilience host tests")
printf '== exploratory host tests\n'
python3 -B -m unittest dev.explore.test_explore || failed+=("exploratory host tests")
[ "${#failed[@]}" -eq 0 ] || { printf 'failed: %s\n' "${failed[*]}" >&2; exit 1; }
printf 'all checks passed\n'
