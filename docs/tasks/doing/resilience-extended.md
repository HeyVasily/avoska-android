---
title: Extend the Resilience suite
priority: P2
assignee: agent
depends_on: []
touches:
  - dev/resilience/
  - dev/e2e/vlc.py
  - dev/resilience.sh
  - dev/resilience-standby.sh
  - dev/emulator-memory.py
  - dev/test-emulator-memory.py
  - .github/workflows/resilience.yml
  - app/src/debug/java/app/avoska/DebugHooks.kt
  - app/src/debug/java/app/avoska/probe/EngineCommands.kt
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
- [x] Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
- [x] An issue opened or commented per failure signature from a failed nightly run.
- [x] An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
- [x] Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.

## Done
Round one observes a download in flight before reboot. The dead-process snapshot checks the pre-published anchor and its catalogue row, whole published files, selection and existing catalogue rows. It permits staging only for selected paths and accounts for publication before the catalogue flush. The trace records both kernel boot IDs. Crash coverage starts again at zero on the new boot and CI's memory sampler reconnects across the reboot. Deep idle is enabled and read back after boot. The power faults read and restore JobScheduler idle, the low-power setting and the standby bucket. CI places a static framework power-modes overlay in the disposable guest before the reboot. The harness requires the resource and App Standby service to be enabled before setting the bucket.

After the first seeded checkpoint, fill the library's filesystem until fewer bytes than the new selection needs are free. Check `OUT_OF_SPACE` and the anchor, release the filler, then force Android's storage-low signal at normal free space. A fresh peer session on cellular with Wi-Fi off downloads the missing selection under that signal. Restore both network settings and confirm JobScheduler sees storage OK before running the full invariant check.

With Sync network Off, the real row menu's Download now must be enabled before the harness taps it. Text inside a disabled menu row is not sufficient. The action stages the requested file as a single-file transfer, selects it and publishes the peer's bytes while Sync remains blocked. With Sync network Any, tapping a separate file during its transfer must show the pending-open state before publication, including after any metered confirmation. The viewer uses Android and Java APIs in the standalone test APK. It receives one granted URI and reads exactly the peer's byte count and hash. A full checkpoint verifies recovery and both selections.

The `index` and `large` CI profiles isolate the scale workloads. The index case requires both peer and phone to report 100,000 files and downloads the final root file by name. CI verified that case in 9 minutes 23 seconds of runner time. The large case records fsynced staging bitmap bits, kills the owning process, requires the replacement process to resume the existing Sync and checks reuse and new fetches, and verifies one published file by length and full SHA-256. The CI guest acknowledges the system immersive-mode prompt before playback. VLC must open that file's Avoska URI and seek across the 4 GiB Matroska gap faster than normal playback. The `api37` dispatch profile targets Google's stable `system-images;android-37.0;default;x86_64` image. The yard SDK lacks the installed image, and GitHub CI installed and booted it. The lane runs on changed default-branch commits and on dispatch. CI changes and reads Android's local network AppOp, requires a fresh direct dial to fail while access is denied, then restores access, reconnects and verifies a 48 MiB sync under the existing target SDK. The lane took 8 minutes 26 seconds on the runner.

Failed rounds now record the attempted prefix with generated operation IDs and a normalized failure signature. The bounded reducer runs on a separate guest and replaces a candidate only after observing that signature. Nightly planning includes the replay corpus even for an unchanged commit. Completed deletion trials are kept for the same signature, plan and commit so another night can continue a search interrupted by its deadline. The scheduled reporter persists the newest twelve API/signature combinations across runs and prefers shorter confirmed traces.

On the 320 × 640 API 34 guest, the peer invitation can cover the file label during Sync. The pending-open test dismisses the invitation on the actual screen and verifies its absence before opening the test files.

The default-branch nightly reporter groups failing jobs by signature. It opens an issue once for each signature and leaves one comment for later workflow runs, including against a closed issue. Workflow reruns share a run marker. Dispatching `profile=report-dry-run` exercises the grouping path with fixture evidence and read-only job permissions.

Successful eight-round samples on both APIs took 16:33 to 22:54 in the emulator run step. Nightly now uses eight rounds per seed and keeps the 30-minute emulator step cap.

## Next
Verify the large-file VLC seek in CI. Put a cue at 15 seconds beyond the gap so VLC’s second ten-second skip lands after a high-offset cue. Require color zero before seeking and keep the wall-clock comparison and physical frame offsets. The recorded trace replay and the API 37 permission recovery passed. Exercise the private relay and discovery lane on the merged local-peers fixture from PR #109.

- Generate the large transfer on disk in bounded chunks. Interrupt after an incomplete range is durably staged. Reopen a new process and require observed reuse, less than a full file fetched after interruption, the final size and a full digest. Prove a VLC seek crosses a physical 4 GiB offset with identifiable video frames on opposite sides and a media session from the real content URI. Keep scale outside the nightly run step and measure each case's CI cost.

Start pinned Syncthing discovery and relay executables on the runner. Use the same relay on runner loopback and through the emulator alias. On the computer, disable direct BEP listeners and automatic discovery. Submit the alias-form relay URL to the private discovery server with the computer's own TLS certificate and read the record back. The phone must use a dynamic address and read exactly that discovered endpoint. Require that both sides report only relay links and the relay reports proxied bytes during staging. Stop the relay before publication, read both sides as disconnected and confirm the selected copy is still absent while the discovery record survives. Restart the relay with the same identity and require a new relay connection, the final exact bytes and a full checkpoint.
