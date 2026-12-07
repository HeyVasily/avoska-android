---
title: Remove the filesystem watcher test startup race
priority: P0
assignee: agent
depends_on: []
touches: [app/src/androidTest/java/app/avoska/engine/WatcherTest.kt]
---

## Goal

Exercise create, modify, rename and delete through the Android filesystem watcher after it is armed and the initial scan has indexed the fixture.

## Steps

- [x] Diagnose the failed API 34 job using its logs, artifact and pinned upstream source.
- [ ] Gate mutations on initial indexing and kernel watch registration.
- [ ] Run focused host tests, local checks and the Emulator workflow on the pushed head.

## Done

- [Failed API 34 job](https://github.com/HeyVasily/avoska-android/actions/runs/47724642648/job/146319950887) timed out on the first create with no events, zero local files, idle state and an empty watch error. The artifact records no crash in the test phase.
- Syncthing's folder service starts monitoring in a goroutine and sets idle independently of inotify registration. The initially nil watch error remains nil on first success. The test could write after the initial scan but before inotify registration. The artifact did not record registration time.

- A controlled host run with watch startup gated until after the initial scan reproduced the missed create. Waiting for the indexed fixture and the inotify watch exercised all four events.
- The root inotify mark appears just before notify adds its routing entry. Watching the pre-existing child proves notify finished registering the root, since the traversal visits the root before descending.

## Next

Wait for the child watch and verify the resulting head in CI.
