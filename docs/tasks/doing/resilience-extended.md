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
- [ ] Faults: a full disk (`fallocate` in `/data/local/tmp`) and the storage-low signal; mobile data only.
- [ ] App actions: Download now and opening a file that is still downloading, with a test viewer that hashes what it reads.
- [ ] Own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, with the peer reachable only through the relay.
- [ ] Scale runs: 100k files at the peer, resume of a multi-gigabyte file, VLC seeking past 4 GB.
- [ ] Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
- [ ] An issue opened or commented per failure signature from a failed nightly run.
- [ ] An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
- [ ] Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.

## Done
Round one observes a download in flight before reboot. The dead-process snapshot checks the pre-published anchor, whole published files, selection and catalogue, and permits staging only for selected paths. The trace records both kernel boot IDs. Crash coverage starts again at zero on the new boot. The power faults read and restore JobScheduler idle, the low-power setting and the standby bucket.

## Next
In round one, use a selected file with outstanding bytes for the disk fault. Allocate a single scratch file in `/data/local/tmp` on the same filesystem as the library, then read available bytes as the app and require too little space for that download. Observe the app's out-of-space result and verify that the published anchor and selection still hold. Observe Android's forced storage-low and normal states independently. Release the scratch file and clear the forced signal even on failure, read back free space, and check that Sync resumes and converges.

Turn Wi-Fi off and mobile data on. Read Android's active network transport and require cellular, then require a fresh connection to the peer and a download over that connection. Restore the original mobile-data setting and Wi-Fi with readback so the remaining seeded steps start from the normal network.
