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

The `index` and `large` CI profiles isolate the scale workloads. The index case requires both peer and phone to report 100,000 files and downloads the final root file by name. The large case records fsynced staging bitmap bits, kills the owning process, checks reuse and new fetches on the replacement process, and verifies one published file by length and full SHA-256. VLC must open that file's Avoska URI and seek across the 4 GiB Matroska gap faster than normal playback. The `api37` dispatch profile targets Google's stable `system-images;android-37.0;default;x86_64` image. The yard SDK lacks the installed image. CI checks Android's enforced local network AppOp with a denied dial, then a fresh allowed dial and a 48 MiB sync under the existing target SDK.

Failed rounds now record the attempted prefix with generated operation IDs and a normalized failure signature. The bounded reducer runs on a separate guest and replaces a candidate only after observing that signature. Nightly planning includes the replay corpus even for an unchanged commit. Corpus persistence and reporting are the next workflow step.

The API 34 timing sample exposed a harness failure in the pending-open case. The peer invitation banner covered the file label on the 320 × 640 guest during Sync. The harness dismisses the banner on the actual screen and verifies dismissal before opening the test files.

## Next
Stage two covers scale, failure reduction and nightly reporting. Relay and discovery wait for the local-peers fixture from PR #109.

- Count 100,000 distinct indexed files. Require the phone to see the peer sequence and index count, keep a file near the end of the fixture and verify its exact bytes while untouched files remain unselected. Create and scan the fixture in bulk.
- Generate the large transfer on disk in bounded chunks. Interrupt after an incomplete range is durably staged. Reopen a new process and require observed reuse, less than a full file fetched after interruption, the final size and a full digest. Prove a VLC seek crosses a physical 4 GiB offset with identifiable video frames on opposite sides and a media session from the real content URI. Keep scale outside the nightly run step and measure each case's CI cost.
- Shrink the prefix of a failed seed by deleting burst operations. Preserve mandatory setup, round boundaries, original file identifiers and Wi-Fi fault dependencies. A trial must produce the same signature before replacing its candidate. Record whether the search proved single-deletion minimality within its time budget. Replay validated corpus entries every night even when the branch tip is unchanged.
- Route issue writes through one scheduled default-branch job. Group stable signatures, serialize writers, search open and closed issues by exact marker, and make delivery idempotent on a workflow rerun. Test with a host fake and verify branch dispatch through dry-run output.
- Confirm stable API 37 x86_64 image installation and test the permission gate without changing the shipping API 36 permission policy. Measure nightly-sized rounds on the pushed branch before raising the scheduled count within 30 minutes.
