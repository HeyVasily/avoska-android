---
title: Make the end-to-end test race-free by construction
assignee: agent
depends_on: []
touches:
  - dev/e2e-emulator.sh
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
- [ ] Guard rails in the test harness:
  - a `repeat` input on the Emulator workflow;
  - one streamed host logcat with a cursor;
  - wall-clock waits that record their headroom;
  - observers that report "unknown" separately from "false";
  - device setup with read-back;
  - `dev/lint-e2e.sh` with a shrinking baseline, run by `dev/check.sh`.
- [ ] Emulator boot diagnostics:
  - a job whose emulator does not boot uploads its boot log, the emulator's own log and the runner's KVM and disk state;
  - it is retried once, visibly;
  - every such failure gets its cause found.
- [ ] Debug-only state probe:
  - an `EngineTrace` interface and a read-only provider in the debug build, guarded by `android.permission.DUMP`, exposing transfer, job and download counters with a monotonic sequence number and a blocking `await`;
  - JVM and instrumented tests for it;
  - a check that the provider exists only in the debug manifest.
- [ ] Gates: pause the phone on the peer around every step that must happen while a transfer is in flight. Each scenario has one outcome. The test passes with the peer throttle removed.
- [ ] Port the device part of the script to Python (standard library only), with unit tests against a fake adb. Bash stays as the launcher.
- [ ] Scope:
  - keep only physical contracts in the end-to-end test;
  - drop checks that other regularly run tests cover (size strings, Discovery and relays Off, rename details);
  - run VLC, the newest from F-Droid, as its own job.
- [ ] Schedule: run the full end-to-end job twice a day when master has changed since the last scheduled run.
- [ ] Stress lanes (slow emulator, random harness delay, scaled timeouts), and the flake policy in `docs/ci.md` and `docs/verification.md`.

## Done
- The design is the race classes found in `dev/e2e-emulator.sh` and the mechanisms that rule each one out.
- Three races seen on master runs are fixed by synchronising on conditions: the block reuse log line, VLC's first start, and the job timeout command.

## Next
Start with the guard rails and boot diagnostics, then the state probe.
