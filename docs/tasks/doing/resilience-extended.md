---
title: Extend the Resilience suite
priority: P2
assignee: agent
depends_on: []
touches:
  - dev/resilience/
  - dev/resilience.sh
  - dev/resilience-standby.sh
  - dev/emulator-memory.py
  - dev/test-emulator-memory.py
  - .github/workflows/resilience.yml
  - app/src/debug/java/app/avoska/DebugHooks.kt
  - app/src/androidTest/AndroidManifest.xml
  - app/src/androidTest/java/app/avoska/open/ResilienceViewerActivity.java
  - docs/ci.md
  - docs/verification.md
---

## Goal
The Resilience suite ([verification.md](../../verification.md#resilience-suite), [ci.md](../../ci.md#resilience)) covers more faults, app actions and scale. One branch and one pull request for the whole task; steps are commits, proven by a Resilience run on the final head.

## Steps
- [x] Faults: `adb reboot` with a dead-process snapshot of the files, then Doze, Battery Saver and the restricted standby bucket, each read back before the next step.
- [x] Faults: a full disk (`fallocate` in `/data/local/tmp`) and the storage-low signal; mobile data only.
- [x] App actions: Download now and opening a file that is still downloading, with a test viewer that hashes what it reads.
- [ ] Own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, with the peer reachable only through the relay.
- [ ] Scale runs: 100k files at the peer, resume of a multi-gigabyte file, VLC seeking past 4 GB.
- [ ] Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
- [ ] An issue opened or commented per failure signature from a failed nightly run.
- [ ] An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
- [ ] Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.

## Done
Round one observes a download in flight before reboot. The dead-process snapshot checks the pre-published anchor and its catalogue row, whole published files, selection and existing catalogue rows. It permits staging only for selected paths and accounts for publication before the catalogue flush. The trace records both kernel boot IDs. Crash coverage starts again at zero on the new boot and CI's memory sampler reconnects across the reboot. Deep idle is enabled and read back after boot. The power faults read and restore JobScheduler idle, the low-power setting and the standby bucket. CI places a static framework power-modes overlay in the disposable guest before the reboot. The harness requires the resource and App Standby service to be enabled before setting the bucket.

After the first seeded checkpoint, fill the library's filesystem until fewer bytes than the new selection needs are free. Check `OUT_OF_SPACE` and the anchor, release the filler, then force Android's storage-low signal at normal free space. A fresh peer session on cellular with Wi-Fi off downloads the missing selection under that signal. Restore both network settings and confirm JobScheduler sees storage OK before running the full invariant check.

With Sync network Off, the real row menu's Download now must be enabled before the harness taps it. Text inside a disabled menu row is not sufficient. The action stages the requested file as a single-file transfer, selects it and publishes the peer's bytes while Sync remains blocked. With Sync network Any, tapping a separate file during its transfer must show the pending-open state before publication, including after any metered confirmation. The viewer uses Android and Java APIs in the standalone test APK. It receives one granted URI and reads exactly the peer's byte count and hash. A full checkpoint verifies recovery and both selections.

## Next
The first-stage acceptance check is a two-round Resilience run on API 34 and 36 at the pushed head. Continue with the discovery and relay servers after the local-peers fixture changes are available.
