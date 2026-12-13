---
title: Download everything selected by itself, also in the background
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/engine/
  - app/src/main/java/app/avoska/transfer/
  - app/src/main/java/app/avoska/ui/
  - app/src/main/AndroidManifest.xml
  - app/src/main/res/
  - app/src/test/
  - app/src/androidTest/
  - dev/e2e/
  - docs/
---

## Goal
Everything selected for the device downloads by itself whenever the sync network setting allows it, with the app open or closed, without the app running in the background permanently. Decisions: "Selected content syncs by itself" and "Background sync" in `docs/decisions.md`.

## Steps
- [ ] One sync of selected content: newly selected files, files that failed earlier, new files in selected folders and new versions of files on the device. It starts by itself when the app refreshes the list and the network is allowed, and from the Sync button at once.
- [ ] Progress in each downloading file's row, in the sync bar and in the notification.
- [ ] Background runs: periodic work every 6 hours while charging on an unmetered network; after 12 hours without such a run, on the sync network setting without charging. A run connects to any paired computer within 2 minutes or ends; otherwise it downloads everything selected and continues in a new run at once while work remains and its constraints hold.
- [ ] Notification while a background run works: files and megabytes done of the total, updated periodically, with Stop.
- [ ] Settings switch "Background sync", on by default; with Sync network Off nothing downloads by itself.
- [ ] "Synced … ago" per folder in the folder list and the folder header, updated when any run finishes.
- [ ] When the user restricted the app's background use, one notification says an update is waiting and offers Sync now.
- [ ] Checks: JVM tests with virtual time (connect window, continuation, constraint tiers, Stop, a run meeting a manual Sync or Download now); WorkManager tests on the emulator; an end-to-end run in CI where an edited file on the peer arrives with the app process killed, a run interrupted mid-file resumes from its parts, and unplugging or leaving the allowed network stops the run.

## Done

## Next
Start with the single sync of selected content and per-row progress, then the background runs.
