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

## Design
Stage 1: one sync of selected content.
- One plan: every selected file that is not current on the device (new selection, earlier failures, new files in selected folders, new versions). The selection store drops its "manual roots"; Sync, automatic runs and the bar all read the same list.
- Who runs it: automatic runs are the WorkManager unique work `updates` (`UpdateWorker`, request `UPDATE`) with the sync network constraint, battery and storage not low. The app enqueues it after each list refresh while a computer is connected and selected work is pending, so a new selection starts by itself on an allowed network, and no run holds Syncthing waiting for a computer. The Sync button keeps its UIDT job (`SyncJobService.JOB_ID`) and starts at once; Download now keeps its own UIDT job (`DOWNLOAD_JOB_ID`) on any network.
- Meeting runs: Sync or Download now while an automatic run works stops that run (partials stay) and takes over. When a Sync or Download now ends and selected work remains, the automatic run is offered again. An automatic run that finds Sync or Download now running ends `Busy` and WorkManager retries it; the visible app replaces a retrying run as now.
- Stop on an automatic run: nothing starts by itself until the app opens again or the user starts a transfer. Pause keeps Resume. Sync network Off: no automatic runs, Sync disabled, Download now still works. Offline mode: nothing runs.
- Rows: each downloading file shows its progress; waiting files show "Waiting". The bar and notification show an automatic run like a Sync ("Syncing · N%", "Sync finished").
- Last synced: when any run finishes, each folder with a connected peer and nothing selected left to fetch records the wall-clock time in the status cache. The folder list row and the Files top bar show "Synced … ago", refreshed every 30 seconds.

Stage 2: background runs.
- Periodic unique work every 6 hours: charging, unmetered, battery and storage not low; it runs the same `UPDATE` request. A fallback one-time unique work waits 12 hours, on the sync network setting without charging; each finished background run re-enqueues it with a fresh 12 hours from the last run time kept in settings, so it fires only after 12 hours without a run.
- Connect window: the run holds Syncthing (a normal, never local-only, session), waits up to 2 minutes until a paired computer connects and each folder shared with a connected computer has its index (`indexedFolders`) or, with several computers, until the window ends after the first one; with none it ends successfully. Then it plans from the fresh index, so files changed while the app was closed download.
- Continuation: before Android's 10-minute limit the run stops its batch, keeps the parts and appends the same request to its unique work (`APPEND_OR_REPLACE`) with the same constraints, until the plan is empty or the constraints fail; a stop for constraints leaves WorkManager's own retry.
- Notification while it works: files and megabytes done of the total, updated every few seconds, with Stop. Stop cancels the run and its continuation; the next period runs again.
- Settings switch "Background sync", on by default: off cancels the periodic and fallback work; Sync network Off cancels them too.
- Restricted background (`ActivityManager.isBackgroundRestricted`): no periodic work runs; when the app leaves the screen with selected work pending, one notification says an update is waiting and offers Sync now, which opens the app and starts a Sync.
- Local-only sessions stay a Sync job feature; background runs use the unmetered tier or the setting's network request and a normal session.

## Steps
- [x] One sync of selected content: newly selected files, files that failed earlier, new files in selected folders and new versions of files on the device. It starts by itself when the app refreshes the list and the network is allowed, and from the Sync button at once.
- [ ] Progress in each downloading file's row, in the sync bar and in the notification.
- [ ] Background runs: periodic work every 6 hours while charging on an unmetered network; after 12 hours without such a run, on the sync network setting without charging. A run connects to any paired computer within 2 minutes or ends; otherwise it downloads everything selected and continues in a new run at once while work remains and its constraints hold.
- [ ] Notification while a background run works: files and megabytes done of the total, updated periodically, with Stop.
- [ ] Settings switch "Background sync", on by default; with Sync network Off nothing downloads by itself.
- [x] "Synced … ago" per folder in the folder list and the folder header, updated when any run finishes.
- [ ] When the user restricted the app's background use, one notification says an update is waiting and offers Sync now.
- [ ] Checks: JVM tests with virtual time (connect window, continuation, constraint tiers, Stop, a run meeting a manual Sync or Download now); WorkManager tests on the emulator; an end-to-end run in CI where an edited file on the peer arrives with the app process killed, a run interrupted mid-file resumes from its parts, and unplugging or leaving the allowed network stops the run.

## Done
- Stage 1 (one plan for Sync and automatic runs, re-offer after Sync and Download now, automatic runs shown as Sync, "Synced … ago" per folder): JVM tests in `TransfersTest`, `ReconcilerTest`, `SelectionStoreTest`, `StatusCacheTest`, `SyncedAgoTest`; flows 3, 5, 5a, 7, 9 and `ui.md` updated. The end-to-end runner holds automatic runs with the debug `automaticSync` command for the Sync button cases and checks that a selected file downloads by itself and the header says "Synced just now".
- Per-row progress and the sync bar already covered every run kind; the background notification with files and megabytes is stage 2.
- Automatic runs are offered only while a computer is connected. A Sync refused for space while an automatic run ends shows "out of space" once it ends (`TransfersTest`).
- Stage 1 at `cd3b24b`: Emulator workflow green (https://github.com/HeyVasily/avoska-android/actions/runs/49164391172), Resilience rounds green on API 34 and 36 (https://github.com/HeyVasily/avoska-android/actions/runs/49164394975).

## Next
Stage 2: periodic and fallback work, connect window, continuation, background notification, Settings switch, restricted background.
