---
title: Make the end-to-end test race-free by construction
assignee: agent
depends_on: []
touches:
  - dev/e2e-emulator.sh
  - dev/lint-e2e.sh
  - dev/lint-e2e-baseline.txt
  - dev/testdata/lint-e2e/
  - dev/emulator-attempts.sh
  - dev/check.sh
  - .github/workflows/ci.yml
  - .github/workflows/emulator.yml
  - app/src/debug/
  - app/src/main/java/app/avoska/engine/RestSyncEngine.kt
  - app/src/main/java/app/avoska/transfer/SyncJobService.kt
  - docs/ci.md
  - docs/verification.md
  - docs/decisions.md
---

## Goal
The emulator end-to-end test is race-free by construction: it waits on exact app state, holds in-flight steps with a gate, confirms every command, and uses time only as an upper bound. A lint enforces these patterns, and repeated runs are all green.

## Steps
- [x] Guard rails in the test harness:
  - a `repeat` input on the Emulator workflow;
  - one streamed host logcat with a cursor;
  - wall-clock waits that record their headroom;
  - observers that report "unknown" separately from "false";
  - device setup with read-back;
  - `dev/lint-e2e.sh` with a shrinking baseline, run by `dev/check.sh`.
- [x] Emulator boot diagnostics:
  - a job whose emulator does not boot uploads its boot log, the emulator's own log and the runner's KVM and disk state;
  - it is retried once, visibly;
  - every such failure gets its cause found.
- [x] Debug-only state probe:
  - an `EngineTrace` interface and a read-only provider in the debug build, guarded by `android.permission.DUMP`, exposing transfer, job and download counters with a monotonic sequence number and a blocking `await`;
  - JVM and instrumented tests for it;
  - a check that the provider exists only in the debug manifest.
- [ ] Gates: pause the phone on the peer around every step that must happen while a transfer is in flight. Each scenario has one outcome. The test passes with the peer throttle removed.
- [ ] Port the device part of the script to Python (standard library only), with unit tests against a fake adb. Bash stays as the launcher.
- [ ] Scope:
  - keep only physical contracts in the end-to-end test;
  - drop checks that other regularly run tests cover (size strings, Discovery and relays Off, rename details);
  - run VLC, the newest from F-Droid, as its own job.
- [x] Schedule: run the full end-to-end job twice a day when master has changed since the last scheduled run.
- [ ] Stress lanes (slow emulator, random harness delay, scaled timeouts), and the flake policy in `docs/ci.md` and `docs/verification.md`.

## Done
- The design is the race classes found in `dev/e2e-emulator.sh` and the mechanisms that rule each one out.
- Three races seen on master runs are fixed by synchronising on conditions: the block reuse log line, VLC's first start, and the job timeout command.
- Branch `e2e-guard-rails` holds the guard rails, boot diagnostics and schedule: wall-clock waits with `waits.jsonl`, tri-state observers, every adb call bounded by a timeout, the logcat stream with marks, device setup with read-back, `dev/lint-e2e.sh` (48 violations on the master script, 9 accepted on the branch, all one-shot negatives), `dev/emulator-attempts.sh`, the `repeat` input and the twice-daily schedule. `docs/ci.md` and `docs/verification.md` describe them.
- `repeat=10` Emulator runs on the branch are all green, with 10 of 10 end-to-end jobs and no boot retry. Across 2010 waits none timed out; two waits use about half of their timeout: the resumed and the background 64 MiB downloads over the 1 MiB/s peer throttle.
- Branch `e2e-state-probe` holds the state probe: `EngineTrace`, the debug provider `content://app.avoska.e2e` (`state` and a blocking `await`), JVM and instrumented tests, and `dev/check-debug-probe.sh` in `dev/check-android.sh`. The script waits on the probe for job ends and results, publications, reused blocks, the network pause, the rename's folder read and the offline cold start. The lint baseline is down from 9 to 2 entries: the two crash checks on the logcat stream.
- `hide_error_dialogs` reads back 1 on the API 36 image, yet a System UI "isn't responding" dialog still takes focus after boot; `focused_window` and `ui_dump` answer it with Wait.

## Next
Review and a green `repeat=10` run of `e2e-state-probe`, then gates on the peer. The two remaining baseline entries are the crash checks, one-shot reads of the logcat stream after a mark. The download waits that use half of their timeout depend on the peer throttle; gates remove that dependence.
