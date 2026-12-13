---
title: Extend the Resilience suite
priority: P2
assignee: agent
depends_on: []
touches:
  - dev/resilience/
  - dev/resilience.sh
  - .github/workflows/resilience.yml
  - docs/ci.md
  - docs/verification.md
---

## Goal
The Resilience suite ([verification.md](../../verification.md#resilience-suite), [ci.md](../../ci.md#resilience)) covers more faults, app actions and scale. One branch and one pull request for the whole task; steps are commits, proven by a Resilience run on the final head.

## Steps
- [x] Faults: `adb reboot` with a dead-process snapshot of the files, then Doze, Battery Saver and the restricted standby bucket, each read back before the next step.
- [x] Faults: a full disk (`fallocate` in `/data/local/tmp`) and the storage-low signal; mobile data only.
- [ ] App actions: Download now and opening a file that is still downloading, with a test viewer that hashes what it reads.
- [ ] Own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, with the peer reachable only through the relay.
- [ ] Scale runs: 100k files at the peer, resume of a multi-gigabyte file, VLC seeking past 4 GB.
- [ ] Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
- [ ] An issue opened or commented per failure signature from a failed nightly run.
- [ ] An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
- [ ] Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.

## Done
Round one observes a download in flight before reboot. The dead-process snapshot checks the pre-published anchor, whole published files, selection and catalogue, and permits staging only for selected paths. The trace records both kernel boot IDs. Crash coverage starts again at zero on the new boot. The power faults read and restore JobScheduler idle, the low-power setting and the standby bucket.

After the first seeded checkpoint, fill the library's filesystem until fewer bytes than the new selection needs are free. Check `OUT_OF_SPACE` and the anchor, release the filler, then force Android's storage-low signal at normal free space. A fresh peer session on cellular with Wi-Fi off downloads the missing selection under that signal. Restore both network settings and confirm JobScheduler sees storage OK before running the full invariant check.

## Next
Exercise Download now through the row menu with Sync network Off. Use a fresh file with no local copy, observe a single-file transfer for it, and verify that it becomes selected and published with the peer's hash while ordinary Sync remains off. Use a different fresh large file for the open action. Start Sync for it on Any network, observe its exact staging part and the absence of a published copy, then tap it and confirm the mobile-data dialog if shown. Require evidence that the open request was accepted while the copy was still incomplete. The test APK's viewer runs under a separate UID, records when it gets the granted content URI, and reports a byte count and hash after reading it to EOF. Reject an early, missing, duplicate or wrong-file handoff. Restore the normal Sync setting and check the regular invariants.
