---
title: Wait out Syncthing's timeout after a network change
priority: P1
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/engine/Transfers.kt, app/src/main/java/app/avoska/engine/RestSyncEngine.kt, app/src/main/java/app/avoska/transfer/, app/src/test/, docs/decisions.md, docs/design/flows.md]
---

## Goal
After the phone loses a network abruptly, stock Syncthing on the computer keeps the dead connections for up to 7.5 minutes. Until then it refuses the phone's new connections, or accepts them without sending its file list. Avoska waits this out: it changes nothing in Syncthing's transports or priorities, never counts a run without a fresh list as a sync, and tries again later.

## Steps
- [x] A run in which no computer confirmed its list does not count as synced: it does not move the last sync time, and no folder shows as synced by it.
- [x] A battery or daily run that ends without a computer's list runs once more 15 minutes later, through the existing second try (`runAgain`). The second try is the last. The app's own run, which shares the battery run's second try, does the same only with Background sync on. Runs on charge keep their hourly check. A stop, a pause and offline mode still win.
- [x] A Sync or Download now waits 10 minutes, not 5, for a connection before it reports connection lost. Automatic runs keep their limits within their time budget.
- [x] Remove the 1.5 s settle before a session restart: it has no effect on this stall.
- [x] Remove the host diagnostics of the investigation; record the cause in decisions.md.
- [x] Update decisions.md and design/flows.md.
- [ ] Unit tests, `bash dev/check.sh`, Emulator and Resilience workflows green.

## Done
- Cause, proven on the host and on the emulator (CI run 50994871970): the dead connections end only with Syncthing's `ReceiveTimeout` (300 s, checked every 150 s). Restarts of the phone's session do not cause or prolong the stall; losing Wi-Fi alone gives the same one.
- The steps above, with unit tests. Before, a run whose computer sent no list moved the last sync time and the folder's; now it moves neither.

## Next
Run the Emulator and Resilience workflows on the pushed head.
