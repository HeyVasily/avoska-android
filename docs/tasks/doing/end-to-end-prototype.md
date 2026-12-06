---
title: Build and verify an end-to-end prototype
assignee: together
depends_on: []
touches:
  - app/**
  - engine/**
  - dev/**
  - gradle/**
  - .github/workflows/**
  - docs/decisions.md
  - docs/ci.md
  - docs/verification.md
  - docs/research/engine-host-findings.md
  - docs/research/build-strategy.md
  - docs/research/16kb-page-size.md
  - docs/design/screenshots/**
---

## Goal
The riskiest assumptions are proven by a working prototype: embedding Syncthing, selective sync into internal storage, and opening a file in VLC.

## Context
- Design: `docs/design/flows.md` and `docs/design/ui.md`. Decisions: `docs/decisions.md`.
- Research: `docs/research/build-strategy.md`. Nothing in it was built or run. Its `[I]` and `[U]` claims are assumptions, and its `[V]` claims were read on Syncthing `main`, not on the pinned version.
- The report is not a decision. Where it disagrees with `docs/decisions.md` or the flows, the docs win until the user changes them.

## Working rule
Any behaviour the prototype relies on is checked locally and covered by a local test as part of this task. Do not split verification into separate tasks. Checks that need no Android (Syncthing behaviour) run as host-side tests against a second Syncthing instance, before the emulator.

## Steps

Milestone 2 builds downloads on option A (`docs/decisions.md`, Sync protocol). Each stage lists its verification. Host-side Go tests (`bash dev/test-engine.sh`) come first; the emulator end-to-end test (`dev/e2e-emulator.sh`, also on CI) proves the installed app.

### Stage 1. Engine: downloader in the bridge
- [x] The bridge keeps the `syncthing.App` and exposes strings-only calls: one level of the global tree (`GlobalTree` with `levels=0`), file info (size, modification time, `BlocksHash`, block count), start and cancel of a download of a list of files into a target directory, and a progress snapshot (bytes done and total per file and per job).
- [x] Downloader: per block `BlockAvailability`, peer choice with retry on another peer, `DownloadBlock`, SHA-256 check against the index, write at the block offset into a bounded staged `.part` name; several blocks in flight per large file and several small files in parallel. At the end: fsync, modification time, rename.
- [x] A verified-block bitmap saved next to `.part` after each fsync tracks in-flight writes separately, so a resume can reuse durable blocks. Blocks that fail verification are fetched again.
- [x] Right after a start, an empty `BlockAvailability` is waited on and retried, not treated as an error.
- [x] The download gate and the ignore whitelist are removed: no `minDiskFree` handling in the bridge or the app, the folder ignore stays `*`.
- [x] Every start forces the app's listen addresses, global discovery servers, relays and STUN servers (Stage 5). Disabled services make no requests. Custom services replace the public defaults, and their redirects follow the user's choice of server.
- Verification, host tests: the spike cases become regular tests in the default suite: browse under `*`; download of a large file and of many small files with byte comparison; cancel mid-file leaves a valid `.part` and bitmap; resume after a kill fetches only missing or corrupt blocks; download from a server peer while the computer is off, trusted and untrusted with the folder password; disabled mode makes no global discovery, relay or STUN requests and plain custom endpoints replace the public defaults. The scale case stays opt-in.

### Stage 2. Catalogue and reconciliation
- [x] The app's catalogue of files on the device: folder, global name, local path, size, version and `BlocksHash` of the copy held. File states (`docs/design/flows.md`, flow 3) come from the catalogue and the global index.
- [x] Reconciliation uses the index the phone currently holds. Remote deletion requires an explicit tombstone.
- [x] Renames and moves: a tombstoned local copy that matches a new global file by `BlocksHash` and size is moved locally without a download. A file renamed and changed at once is downloaded again in full.
- [x] Updates: a selected file with a newer global version is marked outdated and queued for an automatic update (flow 5a). New files under a selected folder are queued the same way.
- [x] Deletes on other devices: keep a tombstoned local copy until the current sync ends so a matching file can reuse it. When Syncthing stops after a job or an app visit, reconcile once more and remove unmatched copies and their catalogue entries.
- Verification: host tests for the rename, delete and partial-index cases (index arriving in several batches); JVM unit tests of the catalogue and state rules with a fake engine.

### Stage 3. Jobs, network and notification
- [x] Sync (flow 5) and Download now (flow 6) run as user-initiated data transfer jobs; automatic updates (flow 5a) run as WorkManager work with a network constraint (`docs/decisions.md`, Job types). A job holds Syncthing open while it runs. The engine can also run while the app is visible. WorkManager requires the allowed network, battery not low and storage not low.
- [x] Sync and automatic updates start only on networks the sync network setting allows. When the current network stops being allowed, the job pauses and the notification says why. Download now ignores the setting.
- [x] Free space is checked before a sync starts (flow 5, step 2).
- [x] Notification states and actions from flow 7: running, paused with Resume, finished for about 3 seconds, failed with the reason. Pause and Stop end the job and keep partial downloads; Resume opens the app and continues from them.
- [x] After five minutes with no connected device, the transfer reports connection lost. WorkManager retries automatic updates.
- Verification: JVM unit tests for the network rule and the job state machine; emulator end-to-end: select one file, press Sync, the file on the device equals the peer's and an unselected file is absent; the job keeps running with the app in the background; Stop mid-download, then Sync resumes from the partial file; switching the emulator to a disallowed network pauses the sync.

### Stage 4. Deselect and opening files
- [x] Deselect (flow 4): a file not on the device is deselected at once; a file or folder on the device asks to confirm, then deletes the local copy, its `.part` and bitmap, and the catalogue entry.
- [x] Opening (flow 8): files open in an external app through `FileProvider` with `content://` URIs; with no app that can open it, the app says so and suggests VLC for video. Tapping a file not on the device downloads and then opens it (flow 6).
- [x] VLC opens and seeks a video from the app; external subtitle behaviour in VLC is recorded in `Done`. The test installs the latest VLC release from F-Droid; it runs only in the optional periodic end-to-end job, so F-Droid is not hit on every run.
- Verification: emulator end-to-end for deselect (file gone, catalogue empty, space freed) and for open and seek in VLC.

### Stage 5. Settings: relays and discovery, untrusted devices
- [x] Settings, Network: select Syncthing's public defaults, disable global discovery, relays and STUN, or supply custom endpoints in place of the public defaults. Redirects from custom endpoints are followed, as in stock Syncthing, and the screen says so. `docs/design/flows.md` (flow 9) and `docs/design/ui.md` describe it.
- [x] Folder password screen: a device can be marked untrusted when added, and a folder shared with it takes the folder password, as in stock Syncthing. A wrong password is reported in the app.
- Verification: host tests (custom and disabled servers, untrusted server with right and wrong password); emulator screenshots of both screens attached to the pull request.

### Stage 6. Acceptance
- [ ] The acceptance tests from section 5 of `docs/research/16kb-page-size.md` that apply to the prototype pass inside the installed app on a 16 KB image with compatibility mode off (CI emulator job, API 36).
- [ ] Every other assumption the prototype relies on is tested the same way; the table "A prototype must settle these" in `docs/research/build-strategy.md` is closed.
- [ ] The end-to-end CI job covers download, resume, deselect and open; `docs/verification.md` and `docs/ci.md` describe it.
- [ ] `bash dev/check.sh` passes.
- The long, heavy emulator checks belong to the Resilience suite (`docs/tasks/todo/resilience-tests.md`).

## Pull requests
The task ships as four pull requests: Stage 1 (engine); Stages 2 and 3 (catalogue, jobs and notification); Stages 4 and 5 (deselect, opening, settings, password screen); Stage 6 (acceptance and end-to-end coverage).

## Done

- The bridge embeds Syncthing v2.1.7 with Go 1.26.11. It exposes one-level browsing, file metadata, and downloadable file lists with per-file and job progress.
- Downloads use an eight-read, 32 MiB window per peer across jobs in one engine session. The scheduler waits through temporary index gaps, retries transport errors after a cooldown, and adds a provider after a read has waited 30 seconds. It keeps existing reads alive and accepts the first response that matches the indexed length and SHA-256. Parts and bitmaps persist in the separate staging directory, and progress counts checkpointed bytes.
- The app pairs, accepts receive-only folders, lists files and records selections. Syncthing's folder ignore stays `*` during browsing and downloads. Settings, Discovery and relays chooses Syncthing's public servers, none, or the user's own; the bridge forces them on every start and checks them before Save.
- Virtual-clock scheduler tests cover offline and silent providers, delays up to 12 minutes, reconnects, content failures, peer windows, parking, checkpointing, and disk-full recovery. Host integration tests cover cancellation, resume after SIGKILL, indexed filenames, trusted and encrypted server peers, and custom network requests. The synthetic 20 GB index case is opt-in. The API and verification commands are in [engine/README.md](../../../engine/README.md) and [docs/verification.md](../../verification.md).
- `bash dev/test-engine.sh` passed in the loopback-only network namespace. The opt-in index scale test also passed for 10,110 entries in a 19.5 GiB library. `bash dev/check.sh` passed, including lint, JVM tests, Android builds and 16 KB alignment.
- The Milestone 1 emulator check passed on API 36 with 4 KB pages. The installed app paired with a real peer, accepted its folder, listed the files and recorded a selection with zero local bytes. Background and offline transitions stopped Syncthing. Runtime verification on a 16 KB Android image remains in Stage 6.

- Stage 2 stores published copies in `files/library` and their pinned index identity in a journaled catalogue. Selection records newly chosen roots separately from automatic updates. Reconciliation requires an explicit tombstone for cleanup and can move a matching local copy.
- Stage 3 runs Sync and Download now as UIDT jobs and automatic updates through WorkManager. The transfer bar and notifications show progress, pause reasons and failures. Staged bytes are used in free-space checks and partial downloads survive a stopped transfer.
- The Stage 2–3 candidate passed the host suite, JVM tests, Android lint and builds, and static 16 KB alignment. The host rename test polled 1,200 file pairs across partial arrival, with explicit tombstones for old names and matching hashes and sizes for unchanged content.
- The UIDT instrumented test passed on API 34 and API 36. A resumed activity scheduled the job, and the running notification's Pause action ended it and left a paused notification with Resume.
- The Stage 2–3 peer test passed on API 36 with 4 KB pages. It verified selective downloads by SHA-256, UIDT completion after Home, Stop and staged-block reuse, Wi-Fi pause and notification Resume, and the failure bar and notification after a system stop. An automatic update replaced a selected file, its rename followed the selection without a download, and the final reconciliation removed its tombstoned copy.

- Stage 4 deletes local copies and partial downloads on deselect through a removal journal in `selection.json` that a start finishes. The bridge lists and discards staged parts by folder and name, also with Syncthing stopped. An explicit deselect ends a Download now of that file and is not undone by a restarted or resumed job. Files open in another app through `FileProvider` with a read grant, subtitles with the same base name in `ClipData`; a video with no player offers VLC. The end-to-end test covers deselect and, with the newest F-Droid VLC, opening and seeking a generated colour clip.
- VLC 3.7.2 on the API 36 emulator opens the clip from the app, plays it and seeks forward. It shows the external subtitles neither from `ClipData` nor from its `subtitles_location` extra: the end-to-end test measures no subtitle text in either case.
- Stage 5 adds Discovery and relays to Settings (Public servers, Off, Your servers), applied by restarting Syncthing once no transfer holds it. Add a device can mark a device untrusted; accepting its folder asks for the folder password, written with the folder in one configuration change. Wrong, missing and unneeded passwords are read from Syncthing's events and shown in Settings, on Files and on the Folder password screen. Host tests pin Syncthing's password texts and the fix through the app's requests.

## Next

- Review and merge the Stages 4–5 branch.
