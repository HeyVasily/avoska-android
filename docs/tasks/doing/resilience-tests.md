---
title: Resilience test suite on emulators
priority: P0
assignee: agent
depends_on: []
touches:
  - dev/resilience/
  - dev/resilience.sh
  - dev/check.sh
  - dev/check-debug-probe.sh
  - .github/workflows/resilience.yml
  - .github/workflows/ci.yml
  - app/src/debug/
  - app/src/testDebug/
  - app/src/androidTest/java/app/avoska/probe/
  - docs/ci.md
  - docs/verification.md
  - docs/decisions.md
---

## Goal
A heavy emulator suite runs randomized user actions, file changes and faults during sync. After every round it checks that nothing is broken:
- each selected file on the phone is byte-for-byte the peer's indexed version;
- no transfer or job is stuck;
- no staged part is left over;
- the catalogue matches the files.

A failing run prints its seed and replays from it.

## Steps
First version, the merge gate:
- [x] Suite, oracle and host tests; `bash dev/check.sh` passes.
- [x] Workflow `Resilience` with the nightly and on-demand runs.
- [x] Review fixes: the expected selection kept apart from the app's, a published copy carried by a rename, refused selections fail, the peer index bound to content mtimes, reads that fail count as unknown, the checkpoint fails at once on a quiet snapshot, loadable catalogue rows in this run's folder only, kills of an observed process, waits within their deadline, the replay command with its API, the nightly job within 60 minutes.
- [x] Second review fixes: optional outcomes either absent or kept and whole, values read as the app loads them, complete inventories only, no call after a deadline, a failed checkpoint wait fails, the replay in `verdict.json`.
- [x] Third to fifth review fixes: renames checked by the rule in [decisions.md](../../decisions.md) ("Renames on the computer"): a single, untouched rename of a settled file reuses its local copy (no download of the new name, no copy left at the old one) and carries its selection; a chain of renames or any concurrent change is a race, optional for its round and settled at the next passed checkpoint; a settled copy missing at a rename fails, also after a repeated select; no select or deselect of a name renamed in the round; from round 2 on, every round renames the anchor file, which no other step touches, so each such round checks a plain rename; everything else exact, checked against a reference app; `selection.json` structure loaded as the app loads it; one wall-clock deadline per peer REST call; a folder accept checked on the phone before it is sent again; a system-image step and a boot bound that keep the nightly retry within budget.
- [ ] Resilience run of 6 seeds of 3 rounds on API 34 and API 36, all green on the final head.

## Done
- `dev/resilience.sh` and `dev/resilience/` (Python 3, standard library): a seeded generator, rounds of kick-off, burst, heal, converge and checkpoint, the invariant oracle, and replay by `--seed`. Described in [verification.md](../../verification.md#resilience-suite).
- Steps: peer modify, rename or move, delete and create, aimed at the file being downloaded half of the time; app select, deselect, reselect, Sync, Stop and Resume; faults: process kill and a Wi-Fi off/on flap.
- Invariants after each round, during the browsing session and again after it ends: peer index, copies, complete, reuse, selection, catalogue, staging, idle, crash. The expected selection is the harness's own; the app's `selection.json` is checked against it.
- Debug engine commands (`EngineCommandProvider`, DUMP-checked) for select, deselect, sync, stop, resume, the sync network setting, add device and accept folder; a JVM test, an instrumented test, and `dev/check-debug-probe.sh` keeps them out of release.
- Host tests in `dev/check.sh` and CI: determinism by seed, a golden step list, scenarios on the model, the model against a reference app with correct and broken rules, the suite's synchronisation rules, the peer's REST deadline, and a failing fixture per invariant.
- Workflow `Resilience`: nightly when `master` has changed (3 seeds of 6 rounds on API 34 and on API 36, a 6-minute system-image step, a 5-minute boot bound, the emulator images, RAM and readiness gate of the instrumented jobs, and 30 minutes per run step), on demand with seeds, rounds, API and a replay seed; artifacts with the seed, trace, waits, logcat and peer log. Described in [ci.md](../../ci.md#resilience).
- Renames on the computer follow the rule in [decisions.md](../../decisions.md): a single, untouched rename of a settled file reuses its local copy and carries its selection, a chain of renames or any concurrent change is a race that may drop the new name's selection, and the phone stays clean. No select or deselect aims at a name renamed in the same round.

## Next
Follow-ups after the merge, not merge gates; each its own small change, green on a Resilience dispatch:
1. Faults: `adb reboot` with a dead-process snapshot of the files, then Doze, Battery Saver and the restricted standby bucket, each read back before the next step.
2. Faults: a full disk (`fallocate` in `/data/local/tmp`) and the storage-low signal; mobile data only.
3. App actions: Download now and opening a file that is still downloading, with a test viewer that hashes what it reads.
4. Own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, with the peer reachable only through the relay.
5. Scale runs: 100k files at the peer, resume of a multi-gigabyte file, VLC seeking past 4 GB.
6. Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
7. An issue opened or commented per failure signature from a failed nightly run.
8. An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
9. Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.
10. Renames with the selection following the content: [resilience-renames](../todo/resilience-renames.md).
