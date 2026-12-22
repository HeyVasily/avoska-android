---
title: Network levels for changes and large files, progressive background sync, manual sync
priority: P1
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/**, app/src/main/res/**, app/src/test/**, app/src/androidTest/**, engine/bridge/**, docs/decisions.md, docs/design/**, docs/screenshots/**]
---

## Goal
- Settings: "Background sync" switch; "Sync changes on" and "Download large files on",
  each Local only / Wi-Fi / Wi-Fi + mobile / Everywhere (hints: Same network or hotspot;
  Or another unlimited network; Not while roaming; Including roaming). Large files never
  wider than changes. Defaults: changes Wi-Fi + mobile, large files Wi-Fi.
  "Large file size": 1 / 5 / 20 / 100 MB, default 5 MB. The current "Off" value goes;
  Background sync off and Offline mode cover it.
- Changes: file list exchange, adds and deletes from the phone, files up to the size
  threshold, both directions. Large files: files over it, both directions.
- A computer on the same local network or hotspot (either side) is always allowed,
  in a local-only session without internet traffic.
- Background schedule:
  - plug-in: when Android reports charging for jobs (at once at 90 % battery and above, otherwise after its own delay; the app does not work around it), if over 1 h since the last probe, a local discovery probe
    (UDP 21027) without starting Syncthing; a found computer → changes and large files;
  - on charge: the same probe every 4 h; with no local computer and 4 h without a sync,
    internet on the allowed levels; up to ~25 min per run, 9 min after a timeout;
  - battery, 12 h since the last finished sync: a job due at lastSync + 12 h
    (fixes the current ~24 h gap); local first, then internet; changes,
    and large files as far as Android's time allows;
  - battery, 24 h: an expedited job, changes only;
  - 72 h: a notification with Sync now.
- Manual sync:
  - pull to refresh sends and refreshes changes now on any network, asking first when roaming;
  - the bottom bar shows only when there is work, with a small tonal button
    (36 dp, 48 dp touch target): Download now / Send now / Try again;
  - on a network the setting does not allow, a one-time confirmation: the transfer runs
    once on the current network and the setting is unchanged;
  - Download now in the folder menu.
- docs/decisions.md (Background sync, Sync networks, Network levels) and flows updated.

## Steps
- [x] Design pass with corner cases: session policy per level, classification of a
      partly downloaded file, job constraints and quotas, migration of the old setting.
- [x] Settings model, migration, Settings screens.
- [x] Changes and large files split in the transfer engine.
- [x] Local discovery probe.
- [x] Scheduler: plug-in, 4 h, 12 h one-time, 24 h expedited, 72 h notification.
- [x] Manual sync: pull to refresh, bar states, one-time confirmation, folder Download now.
- [ ] Docs, screenshots, focused tests; Emulator workflow on the PR head.

## Open questions
- None. Decided 2026-12-21: on charge the probe runs at most hourly and the internet fallback at most every 4 h; on a network the Changes level does not allow, the app shows the stored list in a local-only session and pull to refresh fetches it.

## Design

Checked in source: the worktree; pinned Syncthing `lib/discover/local.go` and `lib/beacon`; AOSP 14 `BatteryStatsImpl`, `BatteryController`. Not checked on a device: everything marked [unverified].

### Invariants

1. One pure function maps settings + network to what may transfer. UI, jobs and engine call it; nothing else reads the levels.
2. `large <= changes`, enforced in `AppSettings` on load and on every write (lowering Changes lowers Large).
3. An internet session runs only while the Changes level, or a live override, allows the default network. Otherwise the only session is local-only.
4. A local-only session makes no internet traffic (the guarantees and best-effort limits of "Sync networks" stay as written).
5. A file's class is its full indexed size against the threshold, never the bytes left.
6. An override changes no setting, is not persisted, and is void on another network.
7. No background run without selected content or queued phone changes; none in Offline mode; no jobs with Background sync off.
8. Upgrade never widens network use.

### Cases

- **Level drops mid-batch** (Wi-Fi to mobile): the decision is recomputed on every network change. Large no longer allowed: the batch is cancelled, the plan is rebuilt with Changes only, same session. Changes no longer allowed either: the pass ends with a network pause and the session falls back to local-only. Data already requested may still arrive for a few seconds (existing limit).
- **Partly downloaded large file**: its staged blocks stay and are reused when Large is allowed again, or removed on deselect, as today. It stays Large (invariant 5). A threshold change reclassifies at the next plan.
- **Phone-side large file**: the phone can hold it back. A new file is announced only while its change runs (the path is ignored otherwise), so a queued ADD with `size > threshold` simply is not started. Deletes, renames, moves and folder changes carry no content and are always Changes. A started upload that loses its level is cancelled and stays queued (existing behaviour); the computer keeps its temp file.
- **Probe miss** (local discovery off on the computer, client isolation): the internet pass runs per levels; a computer that Syncthing then reports as `isLocal` sets `local` for the next run.
- **Process death, budget end**: existing continuation and second-try chain.
- **Clock set back**: reuse `now - last !in 0 until X`.
- **Expedited quota used up**: runs as ordinary work (`RUN_AS_NON_EXPEDITED_WORK_REQUEST`).
- **Upgrade**: old `syncNetwork` maps without widening: WIFI to Wi-Fi/Wi-Fi, WIFI_AND_MOBILE to Wi-Fi + mobile for both, ANY to Everywhere for both, OFF to Local only for both with Background sync off. Backup document goes to version 2 and reads version 1 through the same mapping. The unique works `background-periodic`, `background-fallback` and the `updates-charging` chain are cancelled at every start.
- **Privacy**: the probe announces a random device ID and instance ID, not the phone's, so a background probe on a foreign Wi-Fi does not identify the phone (Syncthing answers any new ID; checked in `recvAnnouncements`/`registerDevice`). A forged answer only starts a local-only session on that subnet; Syncthing's TLS device check protects the data. Cost: one wasted start, at most once an hour.
- **Mobile data**: an internet session for Changes costs discovery and relay overhead (0.1 to 1 MB a session, estimate, [unverified]) plus every file under the threshold, with no total cap.

### Structure

### 1. Model and the decision
`NetworkLevel { LOCAL, WIFI, WIFI_MOBILE, EVERYWHERE }` (ordered), `TransferClass { CHANGES, LARGE }`, `SyncLevels(changes = WIFI_MOBILE, large = WIFI, largeBytes = 5 MB)`. `NetworkState.level()`: unmetered WIFI, metered not roaming WIFI_MOBILE, roaming EVERYWHERE, none null.

```kotlin
fun decide(levels: SyncLevels, network: NetworkState?, local: Boolean, override: Override?): Decision
// Decision.internet: Set<TransferClass>   classes the default network may carry (LARGE implies CHANGES)
// Decision.passes:   [LOCAL(all)] when local && internet != all, then [INTERNET(internet)] when CHANGES in internet
// Decision.session:  INTERNET when CHANGES in internet, else LOCAL   (visible app without a transfer)
// Decision.wait(c):  null | NO_NETWORK | the level class c waits for (bar text)
```
`local` = a paired computer is known on a local network: from the probe before Syncthing runs, from `PeerLinks.LOCAL` while it runs. `NetworkLevel.capability()` gives the one WorkManager/JobInfo constraint. `classOf(size)` and `classOf(PhoneChange)` (ADD by size, else CHANGES) sit beside it.

Replaces: `SyncNetwork`, `SyncNetworkBlock`, `block`, `localLinksOnly`, `syncPolicy`, `syncConstraint`, `updateSubnets`, `updatePolicy`, `updateConstraint`, `sharedSubnets`/`tethering()`, `UpdateTier.network/pause`, `SyncPolicy`. `EngineStatus.networkBlock` becomes the per-class `wait`.

### 2. Engine split
No Syncthing change: the folder stays ignore `*`, the app already downloads from its own plan. A run executes the decision's passes in order. Per pass: take the session hold with the pass's mode, `sendChanges` and `execute` filter by `classOf(...) in pass.classes`, `watch` replans when the allowed classes shrink. A pass ends when its filtered plan is empty or its connect window ends; the internet pass is skipped when every folder was confirmed in the local pass. `lastSync` is written when a pass finishes the Changes class for a connected folder, so large files waiting for Wi-Fi do not trigger the 12/24/72 h steps; a folder's "Synced" stays "nothing left".

### 3. Sessions
`SessionHolds` stays: the first hold picks the mode, now from the pass. Without a hold the visible app runs `Decision.session`; the session flow gets the decision as an input, so a change of mode restarts Syncthing (under a second, measured). Foreground local-only admits all local subnets, as Sync does today; a background local pass admits only the subnets the probe heard the computer on. `transferGate` compares held mode and network key against the current pass, as now.

### 4. Jobs
One pure `schedule(now, lastSync, lastProbe, prefs)` returns the due times; `scheduleBackground` applies it when `lastSync` or the settings change. Every tier keeps today's two steps: a cheap check worker, then `UpdateWorker` with the tier's constraints.

| Work | Due | Constraints | Does |
|---|---|---|---|
| CHARGE | `lastProbe + 1 h` | charging, storage not low, no network | probe; found: local pass, both classes. Not found and 4 h since `lastSync`: hands to a run with charging + the Changes level's network. Budget 25 min; a `STOP_REASON_TIMEOUT` sets a saved flag and the budget is 9 min from then on. Re-enqueues itself. |
| BATTERY | `lastSync + 12 h` (one-time, replaces the period; fixes the 24 h gap) | any network, battery and storage not low | probe, local pass; else internet per levels; on a network Changes does not allow, re-enqueues with the Changes level's constraint. Budget 9 min. |
| TICK | `lastSync + 24 h`, then every 24 h | none | enqueues URGENT; at 72 to 96 h posts the notification (Sync now opens the app). Needed because expedited work cannot be delayed. |
| URGENT | from TICK | expedited; Changes level's network, storage | Changes only, both passes; probe 10 s, connect window 60 s, budget 150 s. |

Plug-in: no broadcast reaches a stopped app, so the only trigger is the charging constraint. See Q-A and Q-B.

### 5. Probe
In the bridge, Go: `ProbeLocal(devicesJSON, timeoutMillis)` built on Syncthing's own `beacon.NewBroadcast(21027)` and `NewMulticast`, so no protocol code is rewritten. It sends one announcement, listens (5 s, up to 35 s), and returns the paired IDs heard with their interface subnets. The reply is a broadcast, so it binds 21027: it runs only while no Syncthing session runs in the process, under the multicast lock. Tests: Go host test with the beacon behind its two-method interface (loopback pair, a hand-built announcement, and a real Syncthing node on a free port as `local_peers_test.go` does); Kotlin `LocalProbe` interface with a fake for the scheduler tests. No device or nested e2e.

### 6. Override and manual sync
`Override(classes, networkKey, transferId)`, in memory. Created by the confirmation dialog or by pull to refresh; ends with its transfer (finish, failure, Stop; kept across Pause/Resume), with a change of the network key, or with a settings change. A job Android restarts after process death runs without it.

- Bar buttons start the existing user-initiated job (`SyncKind.SYNC`): Download now and Send now with an override after the dialog, Try again without one. Its job always takes any network; the gate decides. A run that loses its network ends and the work returns to the automatic path, so the waiting-Sync machinery (`refreshSyncConstraint`, `SyncJobRefresh`, `syncJobReplacement`, `waitingSync`, `parkSync`) goes.
- Pull to refresh: today's dial-and-read, plus a run limited to Changes. Where the Changes level does not allow the network it carries an override for Changes, without a question, except a dialog when roaming. The internet session lasts for that run, then the session returns to local-only.
- App open follows the Changes level (Q-C). The pairing and first-run wait screens hold the same Changes override while open and Avoska is visible, never when roaming. Overrides apply only to the visible session and the app's own runs, never to automatic runs (`OneTimeAllowance`, `OneTimeAllowanceTest`).
- Folder Download now: the existing `SINGLE_DOWNLOAD` with the folder ref, with the same confirmation when its content is not allowed on the network. File Download now is unchanged.

### Stages (one PR) and CI

1. Model, `decide`, settings, migration, backup v2, Settings screens. Unit tests; screenshot scenes.
2. Engine: passes, class filter, session mode, `lastSync`; deletions of section 1. Unit tests with the fake backend.
3. Bridge probe and host test; Kotlin wrapper.
4. Scheduler: `schedule`, tiers, budgets, TICK, notification. Unit tests; `BackgroundScheduleTest` (Emulator CI).
5. Manual sync: bar, dialogs, pull to refresh, folder menu. Unit tests; screenshot scenes.
6. Decisions, flows, screenshots.

Emulator CI on the head: instrumentation suite, and the e2e scenario "Wi-Fi off": large files wait, small ones arrive, Download now with the dialog fetches them. Hotspot, probe on a device and charging timing stay host-tested or unverified.

### Operator questions

- **Q-A. Plug-in within 1 to 5 min is not achievable.** Android satisfies a job's charging constraint at once only at 90 % battery or more; below it, 15 min (AOSP default, vendors can change it) after the level first rises. Proposed wording: "soon after Android reports stable charging". Accept?
- **Q-B. A job cannot tell a new plug-in from continued charging.** "Plug-in if over 1 h since the last probe" and "every 4 h on charge" cannot both hold. Proposed: while charging, a probe at most once an hour (up to 35 s of UDP, no Syncthing, no internet); the internet fallback stays at 4 h. Alternative: strictly every 4 h.
- **Q-C. App open no longer refreshes the list on any network.** List exchange is Changes, so on a network that level does not allow the app opens with a local-only session and the stored list; pull to refresh fetches it. Confirm that this replaces "the list refreshes on any network".
- **Q-D. No cap on Changes over mobile.** Many files under the threshold can add up to gigabytes; the 50 MB a day cap from the scheme page is not in the task. Confirm no cap.

### Risks

- Removing the waiting-Sync machinery touches many tests; fallback: keep it and feed it the Changes level's constraint.
- Two session restarts in a run with a local and an internet pass; a computer away from the local network is unreachable during the local pass.
- 25 min on charge and the expedited minimum are AOSP values [unverified on vendor builds].
- A check job without a network constraint may have no network on battery in the Rare bucket [unverified]; CHARGE is the only such job and runs on charge.
- Target API 37 makes local network access a runtime permission, for the probe too.

## Done
- Operator approved the scheme and this text on 2026-12-21.
- Model and decision: `engine/NetworkLevels.kt` (`NetworkLevel`, `TransferClass`, `SyncLevels`,
  `decide`, `classOf`, `Decision.waits`); tests in `NetworkLevelsTest`.
- Settings: `AppSettings` keeps `changesNetwork`, `largeNetwork`, `largeFileBytes`, clamps Large to
  Changes on load and on every write, and upgrades the old `syncNetwork` key without widening
  (`LegacySyncNetwork`); backup document version 2 reads version 1 the same way
  (`AppSettingsTest`, `BackupTest`).
- Settings screens: Background sync, Sync changes on, Download large files on, Large file size
  (`ui/settings/NetworkLevelScreens.kt`); scenes `sync-network`, `large-network`, `large-file-size`
  (no PNGs taken yet).
- Removed: `SyncNetwork`, `SyncNetworkBlock`, `block`, `localLinksOnly`, `updateSubnets`,
  `updatePolicy`, `sharedSubnets`/`tethering()`, `UpdateTier.network/pause`;
  `EngineStatus.networkBlock` is `networkWaits`. Jobs take the Changes level's constraint
  (`syncConstraint`, `updateConstraint` in `TransferNetwork.kt`); Local only schedules no
  automatic runs until the probe exists.
- Engine split: a run makes the decision's passes in order (`Transfers.runPasses`), each in its
  own session; a pass that is not the last ends at its connect window, and the internet pass is
  left out when the local pass read every folder's list. `execute`, the batch watch and
  `sendChanges` keep to the classes the pass may carry now; a file that loses its network mid-batch
  is cancelled and replanned, a Download now joined into a Sync is exempt. New phone files over the
  size wait. The time of the last sync moves when a folder has nothing of the Changes class left.
  `SessionHolds` keeps the pass's session mode and network; `SyncPolicy` is gone; without a hold the
  visible app runs `Decision.session` (Q98). Tests in `TransfersTest`, `NetworkSettingsTest`,
  `SessionHoldsTest`, `EngineRunTest`.
- Probe: `ProbeLocal` in `engine/bridge/probe.go` on Syncthing's `lib/beacon` (IPv4 broadcast and
  IPv6 multicast on 21027), one announcement under a random device and instance ID with no
  addresses; refuses while Syncthing or another probe runs, and `Start` ends a running probe.
  Host tests in `probe_test.go` over a loopback pair (paired, unpaired and old-magic answers, the
  random announcement, ending by `Start`). A real Syncthing node is not used: on one host it would
  need the same UDP port, and loopback carries no broadcast.
- Before a run picks its passes the engine probes while no session runs (`TransferBackend.probe`,
  10 s); what it heard (`LocalFound`) makes `local` true on that network until a session starts. A
  local pass after a probe admits only the subnets the computer was heard on, so the phone's own
  hotspot serves again while mobile data stays unused (`EngineRunTest`, `SessionHoldsTest`).
- Scheduler: `backgroundPlan` gives the due times of three one-time checks (`background-charge`
  an hour after the last probe, on charge with no network; `background-battery` 12 h and
  `background-tick` 24 h after the last sync or their own last run); each check queues the next
  after itself. On charge the run stays local (no network constraint) until 4 h after the last
  sync, then takes the Changes level's network; budget 25 min, 9 min after a `STOP_REASON_TIMEOUT`.
  A check's run that may use the internet first tries any network, then waits for the Changes
  level's; a check replaces a run of its chain that waits for a network and is not at work. A
  network pause before the run's first pass, on a network that meets its constraint, ends the run
  until the next check; one during a pass retries (`afterNetworkPause`, `noPass`). The tick starts
  an expedited changes-only run (`URGENT`, 150 s, 60 s connect window) from 24 h and posts "Not
  synced for 3 days" from 72 to 96 h. `background-periodic`, `background-fallback` and the
  `updates-charging` chain are cancelled at every start. Local only now schedules automatic runs
  on any network; the probe and the local pass decide (`BackgroundWorkTest`, `NetworkLevelsTest`,
  `BackgroundScheduleTest`).
- Manual sync: the Sync job always runs on any network and the transfer's gate decides; a Sync that
  loses its network ends (no retry), and the automatic runs take its work. The waiting-Sync job
  refresh is gone. A one-time permission (`SyncEngine.syncOnce`) lets the next Sync carry the
  waiting classes on the current network; it ends with that Sync, on another network and with a
  change of the levels, and the setting is untouched. The bar shows only with work (or the
  first-run selection hint), with a 36 dp tonal button: Download now, Send now, Try again; where
  the work waits for its network the button asks first ("Download 3.5 GB over mobile data?",
  Change setting / Cancel / Download). Pull to refresh sends changes once on any network and asks
  only while roaming. Download now from a file or folder menu asks when its class waits
  (`FilesModelTest`, `FilesViewModelTest`, `TransferNetworkTest`).

- Docs: `decisions.md` (Selected content syncs by itself, Background sync, Network levels, Sync
  networks, Transfer messages, Network for downloads), `design/flows.md`, `design/ui.md`, the
  privacy note on the probe and the `background_sync_hint` text follow the levels, the schedule and
  the bar. Scenes: `changes-network` replaces `sync-network` (also on the store list),
  `files-bar-*` and `files-once*` show the bar states and the one-time questions, through
  `DemoSyncEngine.showNetwork`. The settings mockup and the framed store shot follow the levels.
- Add a device and the wait for a computer's folder hold changes on the current network while on
  screen (`SyncEngine.holdChanges`).
- A Sync without any network waits for one (its job retries, as Android's own connectivity stop
  does); on a network the levels do not allow it ends. `dev/e2e/run.py` drives the new bar
  (Download now, Try again, `syncLevels` Wi-Fi for the transfer cases) and adds the mobile data
  case (scenario 17); `dev/resilience/run.py` uses debug commands and Everywhere levels and needed
  no change.
- Review 1: overrides only for the visible session and the app's runs, the hold only while Avoska
  is visible and not roaming; a check's run displaces one that waits for a network; a fruitless
  network pause ends the run; Send now asks for a large file from the phone (`waitingChanges`);
  the 72 h notice skips Offline mode; a probe a session start interrupted leaves no result; a
  check records its run before a cold start schedules the next.

## Next
- Emulator workflow and resilience on the PR head; review.
