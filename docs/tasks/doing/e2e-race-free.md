---
title: Make the end-to-end test race-free by construction
priority: P0
assignee: agent
depends_on: []
touches:
  - dev/e2e-emulator.sh
  - dev/e2e/
  - dev/device-wait.sh
  - dev/test-device-wait.py
  - dev/resilience/waits.py
  - dev/lint-e2e.sh
  - dev/lint-e2e-baseline.txt
  - dev/testdata/lint-e2e/
  - dev/emulator-attempts.sh
  - dev/check.sh
  - .github/workflows/ci.yml
  - .github/workflows/emulator.yml
  - .github/workflows/e2e-device.yml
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
- [x] Complete the remaining device reads through `device_sh`: staged parts, file inventories, and the phone REST command.
- [x] Gates: pause the phone on the peer around every step that must happen while a transfer is in flight. Each scenario has one outcome. The test passes with the peer throttle removed.
- [x] Port the device part of the script to Python (standard library only), with unit tests against a fake adb. Bash stays as the launcher.
- [x] Scope:
  - keep only physical contracts in the end-to-end test;
  - drop checks that other regularly run tests cover (size strings, Discovery and relays Off, rename details);
  - run VLC, the newest from F-Droid, as its own job.
- [x] Schedule: run the full end-to-end job twice a day when master has changed since the last scheduled run.
- [x] Stress lanes (slow emulator, random harness delay, scaled timeouts), and the flake policy in `docs/ci.md` and `docs/verification.md`.

## Design

1. **Completed reads.** Use the shared command trailer and remote status for
   staged parts, file inventories and the phone REST request. Distinguish an
   empty successful inventory from an unfinished read, and a refused local
   connection from a truncated response. Prove these cases with fake adb.
2. **Gates.** Control delivery at the host peer. For steps that require staged
   bytes, bound the data the peer can deliver to a window smaller than the
   fixture and large enough for a durable checkpoint. Once the part is
   observed, pause the phone on the peer and confirm disconnection. Hold the
   job while testing Home, Stop, Wi-Fi loss or the system timeout. Open the
   gate when the action is confirmed and the scenario needs bytes again.
   Check exact job results and file digests with the peer throttle removed.
3. **Python device runner.** Put bounded adb and completed reads in
   `dev/e2e/device.py`, UI and probe observations alongside them, and scenario
   order in `dev/e2e/run.py`. Use standard-library polling with monotonic
   deadlines and tri-state results. Exercise incomplete transports, probe
   replies and UI parsing with an executable fake adb. Bash keeps build,
   fixture generation, peer startup, lease and artifact setup. Keep lint
   coverage for waits and diagnostic log access and prove the same scenarios
   in Emulator CI.
4. **Scope.** Keep peer pairing and file names, byte transfers and lifecycle,
   and physical playback. Leave size formatting to `SizesTest`, Discovery
   and relays controls to `NetworkServersScreenTest` and settings behavior to
   the network settings tests. Leave rename and reuse details to
   `ReconcilerTest` and the Resilience rename invariant. Run the newest
   F-Droid VLC in its own Emulator job and verify its playback artifacts.
5. **Stress.** Exercise a slow emulator and seeded delays at harness action
   boundaries with scaled wait budgets. Preserve lane and seed in the results
   and diagnose failures from the first run's evidence. Prove the final head
   with ten end-to-end jobs, including the stress conditions.

## Done

- Master includes wall-clock waits, tri-state observers, device read-back,
  boot diagnostics, a repeat input, and twice-daily runs on changed master.
- Master includes the debug-only engine state probe and release exclusion
  check. End-to-end waits observe app counters and completed device reads.
- PR #69 moved log assertions to completed reads of marked crash-buffer
  intervals and emptied the end-to-end lint baseline. Live logcat is a
  diagnostic stream.
- Staged parts, file inventories, and the phone REST command use the shared
  completion trailer. Host tests exercise incomplete reads and HTTP framing.
- In-flight fixtures have a byte allowance on the peer relay. The peer pauses
  the phone before each action. The relay closes the phone-side stream on
  pause so the phone observes the disconnect while the allowance is held.
- Python runs the device scenario with completed reads, shared monotonic
  waits and guarded diagnostic logs. The launcher retains host preparation.
- Emulator CI has Syncthing and VLC playback jobs. Formatting, network
  settings and rename details have coverage in their dedicated checks.
- Manual ten-job runs exercise a one-core emulator, seeded action delays
  and a tighter wait budget. The lane, scale and seed are recorded.

## Next

Verify the gate, Python runner and scope commits in Emulator CI, then run
the ten-job acceptance check on the final head.
