---
title: Resilience test suite on emulators
assignee: agent
depends_on: [end-to-end-prototype, e2e-race-free]
touches:
  - dev/resilience/
  - .github/workflows/resilience.yml
  - app/src/debug/
  - docs/ci.md
  - docs/verification.md
  - docs/research/build-strategy.md
  - docs/research/16kb-page-size.md
---

## Goal
A heavy emulator suite runs randomized user actions, file changes and faults during sync. After every run it checks that nothing is broken:
- each selected file on the phone is byte-for-byte the peer's indexed version, or is absent;
- no transfer or job is stuck;
- no staged part is left over;
- the catalogue matches the files.

A failing run prints its seed and replays from it.

## Steps
- [ ] Runner: a seeded scenario generator, the invariant check and replay by seed, on the host peer and the app's debug state probe.
- [ ] Changes on the computer during sync: modify, rename, move and delete selected and unselected files, including the file being downloaded.
- [ ] Actions in the app during sync: deselect, reselect, Stop, Resume, Download now, and opening a file that is still downloading.
- [ ] Faults: process kill, `adb reboot`, Wi-Fi flaps, mobile data only, Doze, Battery Saver, the restricted standby bucket and a full disk.
- [ ] Networks: Private DNS; own discovery and relay servers (`stdiscosrv`, `strelaysrv`) on the runner, through which the phone reaches the peer.
- [ ] Scale: 100k files at the peer (time to a full list, database size), resume of a multi-gigabyte file, and VLC seeking in a video over 4 GB.
- [ ] Android 17 (API 37) image once the SDK has it: a long sync and the local network permission flow.
- [ ] Workflow `Resilience`: on demand, and nightly when `master` has changed; artifacts with the seed, logs and the waits log. Document it in `docs/ci.md` and `docs/verification.md`.

## Done
- The emulator end-to-end test covers pairing, selective download, background completion, Stop, network resume, deselect and opening in VLC on API 36 with 16 KB pages.

## Next
Start once Stage 6 of `end-to-end-prototype` and the state probe of `e2e-race-free` are merged.
