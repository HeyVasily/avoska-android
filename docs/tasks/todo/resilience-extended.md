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
- [ ] Faults: `adb reboot` with a dead-process snapshot of the files, then Doze, Battery Saver and the restricted standby bucket, each read back before the next step.
- [ ] Faults: a full disk (`fallocate` in `/data/local/tmp`) and the storage-low signal; mobile data only.
- [ ] App actions: Download now and opening a file that is still downloading, with a test viewer that hashes what it reads.
- [ ] Own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, with the peer reachable only through the relay.
- [ ] Scale runs: 100k files at the peer, resume of a multi-gigabyte file, VLC seeking past 4 GB.
- [ ] Shrinking a failing seed to a minimal trace, kept in a corpus that is replayed every night.
- [ ] An issue opened or commented per failure signature from a failed nightly run.
- [ ] An API 37 lane once the SDK has the image: a long sync and the local network permission flow.
- [ ] Raise the nightly rounds from 6 once nightly job times are measured, keeping the run step within 30 minutes.

## Done

## Next
Start with the reboot and power-state faults.
