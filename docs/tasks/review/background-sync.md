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
- Meeting runs: Sync or Download now while an automatic run works stops that run (partials stay) and takes over. When a Sync or Download now ends and selected work remains, the automatic run is offered again. An automatic run that finds Sync or Download now running ends `Busy` and WorkManager retries it.
- Stop on an automatic run: nothing starts by itself until the app opens again or the user starts a transfer. Pause keeps Resume. Sync network Off: no automatic runs, Sync disabled, Download now still works. Offline mode: nothing runs.
- Rows: each downloading file shows its progress; waiting files show "Waiting". The bar and notification show an automatic run like a Sync ("Syncing · N%", "Sync finished").
- Last synced: when any run finishes, each folder with a connected peer and nothing selected left to fetch records the wall-clock time in the status cache. The folder list row and the Files top bar show "Synced … ago", refreshed every 30 seconds.

Stage 2: background runs.
- Two chains of runs, each a unique work with constant constraints, so a request that finds a run there has nothing to add (`KEEP`) and no tier takes another's place: `updates-charging` for the 6-hour tier (charging, unmetered network) and `updates` for the 12-hour tier and the app's offers (sync network setting). All need battery and storage not low. `Transfers` admits one run at a time; the other chain's run ends `Busy` and retries after 30 seconds, then a little later each time.
- Two periodic works start them (`BackgroundWorker`, with a `tier:` tag): `background-periodic` every 6 hours and `background-fallback` every 12 hours, with the constraints of their chain. The worker decides whether a run is due: background sync is allowed, something is selected, and for the fallback no sync finished for 12 hours by the time saved in the status cache (`lastSync`). Only a run that ends `Finished` with nothing selected left sets that time; the "Synced" time of each folder is separate. A due period lifts an earlier Stop, but not a pause by the user.
- Scheduling the periods again changes nothing (`ExistingPeriodicWorkPolicy.UPDATE` keeps the first enqueue time). A finished sync moves the fallback's next run to 12 hours after it; once that time has passed, the fallback keeps its own 12 hours, so a process start does not repeat a run that found nothing.
- No run depends on work that an earlier process installed. At a process start WorkManager 2.12.0 can install all work again, because it misses the job of an ended run or finds a run that was at work when the process died; the run that started the process then loses its own job: unplugging no longer stops it and Android freezes the process. So each run carries a tag of the process that installed it, and one that starts in another process first installs itself again. WorkManager does its own part before anything this process asks for, so what this process installs keeps its job. A continuation leaves no ended run behind.
- A process that dies in the middle of a run: Android puts the job back, but looks at it only with its next event, which an idle phone may not have for hours. Each run therefore sets its second try when it starts and drops it when it ends; after a death it starts the process within 15 minutes, and WorkManager then the run.
- One admission rule (`updateAllowed`), read from the saved settings in any process: not offline, the setting is not Off, the switch is on unless the app offered the run, and no Stop or Pause of the user holds. That hold is one saved value: the kind of transfer, stopped or paused, and the files of a paused Download now. It is written in one step before the run is cancelled or told to end, so work that was already queued is refused in any process, a Sync or Download now job of the same kind too. When it cannot be saved, the transfer goes on and Files says so; when a Resume cannot lift it, the transfer stays paused.
- Network: the setting alone decides. Automatic runs are never local-only; with Wi-Fi selected they pause on a metered network, also with a local computer. Runs in `updates` carry the setting as a tag, and a changed setting installs them again. A run of the 6-hour tier also pauses while the default network is metered, whatever the setting allows: Android can give its job another network, but Syncthing uses the default one.
- Connect window: every `UPDATE` run waits up to 2 minutes from its start, Syncthing's start included, until a connected computer's cluster configuration arrived on its present connection and no index arrived from it for 5 seconds (`indexesQuiet`). Syncthing sends a computer's changes right after its cluster configuration and nothing when there are none, and exposes no "index current" signal, so quiet is the signal. The first quiet computer ends the wait. With none connected the run ends `Unreachable` (success, no retry, no "Synced"); a connected computer still sending is used as it is.
- Reachable folders: every run downloads from folders shared with a connected computer first. An automatic run ends when only other folders are left after its window, and leaves a folder whose computers sent nothing for 5 minutes. The app offers only reachable folders. A run that leaves files in a folder whose computer is connected gets a second try after 15 minutes, in its own tier; that one sets no other. The open app offers these folders again after the same time, or at once after a new selection, with another folder or at the next opening.
- Synced: a folder counts only when its list was read for the run; an empty plan from a failed read is read again, and after the third time the run fails and WorkManager retries it.
- Continuation: after 9 minutes (`UPDATE_BUDGET_MILLIS`) a run ends `Continued`, cancelling its batch and keeping the parts; the worker puts a run of the same tier in its own place (`REPLACE`), unless Stop, the switch, the setting or Resume did so first. The folders already left for lack of a source go along as tags, which have no size limit, so each one costs its 5 minutes once and the chain ends when nothing else is left. A stop for constraints keeps WorkManager's retry.
- Stop cancels the run and its continuation, also between the two; the next period runs again. A pause by the user ends only with Resume, Stop or another transfer the user starts.
- Notification: shown once the run has files to download, refreshed every 2 seconds: "Syncing · N%" over "3 of 12 files · 120 of 800 MB", with Stop only. "Sync finished" stays 30 seconds with Avoska closed. The permission is asked for with the first automatic run the app offers. Of the failures only out of space is notified; the others retry quietly.
- Settings switch "Background sync", on by default, in the Sync section; off cancels everything tagged with the two background tiers: periods, waiting and working runs, continuations. Automatic runs while the app refreshes the list stay.
- Restricted background (`ActivityManager.isBackgroundRestricted`): when the app leaves the screen with selected files pending, no transfer shown, background sync on and a network on which Sync could start, one notification "Update waiting" offers Sync now, which opens the app and starts a Sync; opening the app removes it.

## Steps
- [x] One sync of selected content: newly selected files, files that failed earlier, new files in selected folders and new versions of files on the device. It starts by itself when the app refreshes the list and the network is allowed, and from the Sync button at once.
- [x] Progress in each downloading file's row, in the sync bar and in the notification.
- [x] Background runs: periodic work every 6 hours while charging on an unmetered network; after 12 hours without a finished sync, on the sync network setting without charging. A run connects to any paired computer within 2 minutes or ends; otherwise it downloads everything selected and continues in a new run at once while work remains and its constraints hold.
- [x] Notification while a background run works: files and megabytes done of the total, updated periodically, with Stop.
- [x] Settings switch "Background sync", on by default; with Sync network Off nothing downloads by itself.
- [x] "Synced … ago" per folder in the folder list and the folder header, updated when any run finishes.
- [x] When the user restricted the app's background use, one notification says an update is waiting and offers Sync now.
- [x] Checks: JVM tests with virtual time (connect window, continuation, constraint tiers, Stop, a run meeting a manual Sync or Download now); WorkManager tests on the emulator; an end-to-end run in CI where an edited file on the peer arrives with the app process killed, a run interrupted mid-file resumes from its parts, and unplugging or leaving the allowed network stops the run.

## Done
- Stage 1 (one plan for Sync and automatic runs, re-offer after Sync and Download now, automatic runs shown as Sync, "Synced … ago" per folder): JVM tests in `TransfersTest`, `ReconcilerTest`, `SelectionStoreTest`, `StatusCacheTest`, `SyncedAgoTest`; flows 3, 5, 5a, 7, 9 and `ui.md` updated. The end-to-end runner holds automatic runs with the debug `automaticSync` command for the Sync button cases and checks that a selected file downloads by itself and the header says "Synced just now".
- Per-row progress and the sync bar already covered every run kind; the background notification with files and megabytes is stage 2.
- Automatic runs are offered only while a computer is connected. A Sync refused for space while an automatic run ends shows "out of space" once it ends (`TransfersTest`).
- Stage 2 (periods, connect window, continuation, notification, switch, restricted background): JVM tests in `TransfersTest` (connect window, budget hand-over, a Sync during the window, folders without a source across continuations, the second try, the metered default network, Stop and Pause of every kind in a later process and when they cannot be saved), `FolderConnectionsTest`, `BackgroundWorkTest`, `AppSettingsTest`, `EngineRunTest` (the real engine on a fake Syncthing); `BackgroundScheduleTest` on WorkManager's test implementation; end-to-end items 13 and 14 in `verification.md`; flows 5a, 7 and 9, `ui.md` and the Settings screenshots updated.
- The end-to-end case kills the app process with a signal: `am kill` counts as the user's request, which WorkManager takes for a force stop, and its rescheduling cancels the job of a worker that has just started. A plugged emulator battery counts as charging only from 90 %, so the case plugs it in at 95 %.
- WorkManager's boot receiver now starts the app after every reboot, because the periods are always scheduled. The debug build records the boot count before it opens its storage, and the Resilience reboot snapshot is valid only while no process of that boot did.

## Next
Review of the pull request.
