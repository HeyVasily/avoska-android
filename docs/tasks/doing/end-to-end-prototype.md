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
- [ ] The bridge keeps the `syncthing.App` and exposes strings-only calls: one level of the global tree (`GlobalTree` with `levels=0`), file info (size, modification time, `BlocksHash`, block count), the peer's index sequence against the device's completion sequence, start and cancel of a download of a list of files into a target directory, and a progress snapshot (bytes done and total per file and per job).
- [ ] Downloader: per block `BlockAvailability`, peer choice with retry on another peer, `DownloadBlock`, SHA-256 check against the index, write at the block offset into `<dst>.part`; several blocks in flight per large file and several small files in parallel. At the end: fsync, modification time, rename.
- [ ] A verified-block bitmap saved next to `.part` after each fsync, so a resume does not re-hash the whole file; blocks that fail verification are fetched again.
- [ ] Right after a start, an empty `BlockAvailability` is waited on and retried, not treated as an error.
- [ ] The download gate and the ignore whitelist are removed: no `minDiskFree` handling in the bridge or the app, the folder ignore stays `*`.
- [ ] Every start forces the network settings from the app (Stage 5): listen addresses, global discovery servers, relays and STUN servers. With custom or no servers, nothing reaches `syncthing.net`.
- Verification, host tests: the spike cases become regular tests in the default suite: browse under `*`; download of a large file and of many small files with byte comparison; cancel mid-file leaves a valid `.part` and bitmap; resume after a kill fetches only missing or corrupt blocks; download from a server peer while the computer is off, trusted and untrusted with the folder password; with custom servers no connection attempt to `syncthing.net`. The scale case stays opt-in.

### Stage 2. Catalogue and reconciliation
- [ ] The app's catalogue of files on the device: folder, global name, local path, size, version and `BlocksHash` of the copy held. File states (`docs/design/flows.md`, flow 3) come from the catalogue and the global index.
- [ ] Reconciliation runs only once the phone holds each connected peer's index up to that peer's current sequence (`/rest/db/completion?device=…`, field `sequence`); sequences are compared, not counted.
- [ ] Renames and moves: a catalogue entry whose name is gone is matched to a new global file with the same `BlocksHash` and size and moved locally, with no download. A file renamed and changed at once is downloaded again in full.
- [ ] Updates: a selected file with a newer global version is marked outdated and queued for an automatic update (flow 5a). New files under a selected folder are queued the same way.
- [ ] Deletes on other devices: a file deleted on another device is removed from the catalogue and its local copy is deleted automatically, as in other sync apps.
- Verification: host tests for the rename, delete and partial-index cases (index arriving in several batches); JVM unit tests of the catalogue and state rules with a fake engine.

### Stage 3. Jobs, network and notification
- [ ] Sync (flow 5) and Download now (flow 6) run as user-initiated data transfer jobs; automatic updates (flow 5a) run as WorkManager work with a network constraint (`docs/decisions.md`, Job types). Syncthing runs inside the job and stops when it ends.
- [ ] Sync and automatic updates start only on networks the sync network setting allows. When the current network stops being allowed, the job pauses and the notification says why. Download now ignores the setting.
- [ ] Free space is checked before a sync starts (flow 5, step 2).
- [ ] Notification states and actions from flow 7: running, paused with Resume, finished for about 3 seconds, failed with the reason. Pause and Stop end the job and stop Syncthing and keep partial downloads; Resume opens the app and continues from them.
- [ ] If every device disconnects, the job waits until the system ends it, then shows the failure.
- Verification: JVM unit tests for the network rule and the job state machine; emulator end-to-end: select one file, press Sync, the file on the device equals the peer's and an unselected file is absent; the job keeps running with the app in the background; Stop mid-download, then Sync resumes from the partial file; switching the emulator to a disallowed network pauses the sync.

### Stage 4. Deselect and opening files
- [ ] Deselect (flow 4): a file not on the device is deselected at once; a file or folder on the device asks to confirm, then deletes the local copy, its `.part` and bitmap, and the catalogue entry.
- [ ] Opening (flow 8): files open in an external app through `FileProvider` with `content://` URIs; with no app that can open it, the app says so and suggests VLC for video. Tapping a file not on the device downloads and then opens it (flow 6).
- [ ] VLC opens and seeks a video from the app; external subtitle behaviour in VLC is recorded in `Done`. The test installs the latest VLC release from F-Droid; it runs only in the optional periodic end-to-end job, so F-Droid is not hit on every run.
- Verification: emulator end-to-end for deselect (file gone, catalogue empty, space freed) and for open and seek in VLC.

### Stage 5. Settings: relays and discovery, untrusted devices
- [ ] Settings, Network: global discovery and relays on with Syncthing's public servers (default), off, or custom discovery and relay addresses. `docs/design/flows.md` (section "When Syncthing runs" and flow 9) and `docs/design/ui.md` are updated to match the decision.
- [ ] Folder password screen: a device can be marked untrusted when added, and a folder shared with it takes the folder password, as in stock Syncthing. A wrong password is reported in the app.
- Verification: host tests (custom and disabled servers, untrusted server with right and wrong password); emulator screenshots of both screens attached to the pull request.

### Stage 6. Acceptance
- [ ] The acceptance tests from section 5 of `docs/research/16kb-page-size.md` that apply to the prototype pass inside the installed app on a 16 KB image with compatibility mode off (CI emulator job, API 36).
- [ ] Every other assumption the prototype relies on is tested the same way; the table "A prototype must settle these" in `docs/research/build-strategy.md` is closed.
- [ ] The end-to-end CI job covers download, resume, deselect and open; `docs/verification.md` and `docs/ci.md` describe it.
- [ ] `bash dev/check.sh` passes.

## Pull requests
The task ships as four pull requests: Stage 1 (engine); Stages 2 and 3 (catalogue, jobs and notification); Stages 4 and 5 (deselect, opening, settings, password screen); Stage 6 (acceptance and end-to-end coverage).

## Done
- Host side: `engine/` embeds pinned Syncthing v2.1.7 (Go 1.26.2); `bash dev/test-engine.sh` runs the host tests. Findings are in `docs/research/engine-host-findings.md`: a paused folder gets no index; armed content downloads by itself about 1.3 s after an index change; ignore, scan, delete is clean, while delete, scan, ignore leaves the peer at 0%; nested selections need ancestor lines; the finished rule is reliable after the scan; 50 start/stop cycles show no goroutine, descriptor or Go heap growth; partial files survive stop and kill; 100k files with 5k ignore lines scan in about 9 s; 47 special-name targets pass.
- The contradiction is resolved by the network-levels model and the stock download gate (folder `minDiskFree` out of reach), recorded in `docs/decisions.md` and `docs/design/flows.md` (flow 5a). The gate is tested in `engine/gate_test.go`.
- Milestone 1, #11: the gomobile bridge `engine/bridge` (`Start(home, downloadJob)` writes the gate closed on every start outside a download job; REST is reachable only with the API key), `RestSyncEngine` in `app/`, and `dev/e2e-emulator.sh` (API 36 x86_64, peer on the host). On the emulator the app pairs, accepts a folder, lists the peer's files, downloads nothing, and stops Syncthing in the background and in offline mode. Details are in `docs/verification.md` and `engine/README.md`.
- The verification this task needs is built here and documented in `docs/verification.md`.
- 16 KB runtime is untested: the emulator broker has no 16 KB image.

## Next
Start Stage 1 in `engine/bridge`, porting the downloader and the tests from the spike branch `spike-syncthing-block-download` (`engine/spike_test.go`, `puller`). Network binding (`netbind_android.go`) stays on that branch as the fallback.
