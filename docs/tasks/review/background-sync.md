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
- Two periodic unique works start the same `UPDATE` run in the unique work `updates` (`BackgroundWorker`, tier in the input data and a `tier:` tag): `background-periodic` every 6 hours while charging on an unmetered network, and `background-fallback` every 12 hours on the sync network setting without charging; both need battery and storage not low and first run one period after they are scheduled. A finished sync (a later "Synced" time on any folder) re-enqueues the fallback (`CANCEL_AND_REENQUEUE`), so it fires only after 12 hours without one. A process start keeps both periods (`KEEP`), so the start a period's own worker causes never touches it; a setting change updates the fallback's constraint and keeps its time (`UPDATE`). A period does nothing while nothing is selected, background sync is off, the setting is Off or Offline mode is on; it lifts an earlier Stop of an automatic run.
- Connect window: every `UPDATE` run holds Syncthing in a normal session and waits up to 2 minutes until a connected computer's cluster configuration arrived in this session and no cluster configuration or remote index arrived for 5 seconds (`indexesQuiet`). Syncthing sends a computer's changes right after its cluster configuration and nothing when there are none, and exposes no "index current" signal, so quiet is the signal. With several computers the first one ends the wait. With none connected the run ends `Unreachable` (success, no retry, no "Synced"); a connected computer still sending is used as it is.
- Continuation: after 9 minutes (`UPDATE_BUDGET_MILLIS`) a run ends `Continued`, cancelling its batch and keeping the parts; the worker appends the same tier to `updates` (`APPEND_OR_REPLACE`), which starts once this work succeeds. A stop for constraints keeps WorkManager's retry. A new sync network setting replaces a waiting run with one of the same tier.
- Notification: shown once the run has files to download, refreshed every 2 seconds: "Syncing · N%" over "3 of 12 files · 120 of 800 MB", with Stop only. Stop cancels the run and its continuation (`updates` is cancelled); the next period runs again.
- Settings switch "Background sync", on by default, in the Sync section; off or Sync network Off cancels both periods. Automatic runs while the app refreshes the list stay.
- Restricted background (`ActivityManager.isBackgroundRestricted`): when the app leaves the screen with selected files pending, no transfer shown, background sync on and downloads allowed, one notification "Update waiting" offers Sync now, which opens the app and starts a Sync; opening the app removes it.
- Local-only sessions stay a Sync job feature.

## Steps
- [x] One sync of selected content: newly selected files, files that failed earlier, new files in selected folders and new versions of files on the device. It starts by itself when the app refreshes the list and the network is allowed, and from the Sync button at once.
- [x] Progress in each downloading file's row, in the sync bar and in the notification.
- [x] Background runs: periodic work every 6 hours while charging on an unmetered network; after 12 hours without such a run, on the sync network setting without charging. A run connects to any paired computer within 2 minutes or ends; otherwise it downloads everything selected and continues in a new run at once while work remains and its constraints hold.
- [x] Notification while a background run works: files and megabytes done of the total, updated periodically, with Stop.
- [x] Settings switch "Background sync", on by default; with Sync network Off nothing downloads by itself.
- [x] "Synced … ago" per folder in the folder list and the folder header, updated when any run finishes.
- [x] When the user restricted the app's background use, one notification says an update is waiting and offers Sync now.
- [x] Checks: JVM tests with virtual time (connect window, continuation, constraint tiers, Stop, a run meeting a manual Sync or Download now); WorkManager tests on the emulator; an end-to-end run in CI where an edited file on the peer arrives with the app process killed, a run interrupted mid-file resumes from its parts, and unplugging or leaving the allowed network stops the run.

## Done
- Stage 1 (one plan for Sync and automatic runs, re-offer after Sync and Download now, automatic runs shown as Sync, "Synced … ago" per folder): JVM tests in `TransfersTest`, `ReconcilerTest`, `SelectionStoreTest`, `StatusCacheTest`, `SyncedAgoTest`; flows 3, 5, 5a, 7, 9 and `ui.md` updated. The end-to-end runner holds automatic runs with the debug `automaticSync` command for the Sync button cases and checks that a selected file downloads by itself and the header says "Synced just now".
- Per-row progress and the sync bar already covered every run kind; the background notification with files and megabytes is stage 2.
- Automatic runs are offered only while a computer is connected. A Sync refused for space while an automatic run ends shows "out of space" once it ends (`TransfersTest`).
- Stage 1 at `cd3b24b`: Emulator workflow green (https://github.com/HeyVasily/avoska-android/actions/runs/49164391172), Resilience rounds green on API 34 and 36 (https://github.com/HeyVasily/avoska-android/actions/runs/49164394975).
- Stage 2 (periods, connect window, continuation, notification, switch, restricted background): JVM tests in `TransfersTest` (connect window, budget hand-over, a Sync during the window, the next period after a Stop), `FolderConnectionsTest`, `BackgroundWorkTest`, `AppSettingsTest`; `BackgroundScheduleTest` on WorkManager's test implementation; end-to-end items 13 and 14 in `verification.md`; flows 5a, 7 and 9, `ui.md` and the Settings screenshots updated.
- The end-to-end case kills the app process with a signal: `am kill` counts as the user's request, which WorkManager takes for a force stop, and its rescheduling cancels the job of a worker that has just started. A plugged emulator battery counts as charging only from 90 %, so the case plugs it in at 95 %.
- WorkManager's boot receiver now starts the app after every reboot, because the periods are always scheduled. The Resilience reboot snapshot accepts that process while it has not built the object graph (the probe's `container`).
- Stage 2 at `d2bd4cc`: Emulator workflow green (https://github.com/HeyVasily/avoska-android/actions/runs/49190610713), Resilience rounds green on API 34 and 36 (https://github.com/HeyVasily/avoska-android/actions/runs/49190614348).

## Next
Review of the pull request.
