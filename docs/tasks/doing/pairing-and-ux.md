---
title: Shorter pairing and clearer everyday screens
priority: P0
assignee: agent
depends_on: []
touches:
  - app/**
  - engine/**
  - gradle/libs.versions.toml
  - gradle/verification-metadata.xml
  - dev/e2e-emulator.sh
  - dev/screenshots.sh
  - docs/design/**
  - docs/decisions.md
  - docs/verification.md
---

## Goal
A user pairs the phone with a computer in two taps on the phone and one pass on the computer, and Files appears by itself. Everyday screens show what to do next, and every pairing mistake can be undone in the app.

## Steps
Every new engine call goes through `SyncEngine` and has a `DemoSyncEngine` version for tests and screenshot scenes. Syncthing behaviour that a step relies on gets a host test (`bash dev/test-engine.sh`).

### Batch 1, first-run pairing
- [x] **Wait screen.** Title "Confirm on your computer", then numbered steps in Syncthing's own labels, with this phone's name and full device ID as the computer shows them. In the New Device notice, match the name and compare the ID, starting with its first seven characters, then click Add Device; open the Sharing tab and tick the folder; click Save. A line says to keep the screen open and that connecting can take half a minute. The screen stays on while it waits, for up to 10 minutes. A start with a configured device and an empty folder list opens this screen. "No offer yet?" shows only while the offer list is empty. Translator comments point to Syncthing's translations of the labels. Check: tests of the start stack and the view model; the `pairing-waiting` scene.
- [x] **Device name.** When Syncthing starts with its own device name empty or equal to the hostname default, the app sets it to Android's device name (`Settings.Global.DEVICE_NAME`), or to the model. Check: a unit test of the choice; a host test that a peer's pending device shows the name.
- [x] **First Files states.** With nothing selected and nothing on the device, the bar reads "Turn on what you want on this phone, then press Sync". Files distinguishes a first index wait from being offline, having no connected folder peer, an unavailable list, and a removed folder. A successful empty browse shows "This folder is empty" once an index is confirmed, or after about 30 seconds with a connected folder peer. The app remembers the first `RemoteIndexUpdated` per configured folder. Check: view model and decision table tests.
- [x] **Folder list.** With several folders the app opens on the list from flow 3, and the back arrow at a folder root leads to it. With one folder the app opens straight into it and the root shows the title alone. A folder accepted from a banner opens. Check: tests of the start stack and the back stack; a `folders` scene.
- [x] **Remove.** Device and folder rows in Settings open a sheet with name, ID, state and Remove; a folder's sheet also has Open. Removing a folder asks first and shows the size it frees, ends a transfer in that folder, then removes its library files, staged parts, catalogue entries, selection rules, Syncthing folder and folder directory, through the removal journal, so a start finishes an interrupted removal. Removing the last folder leads to the wait screen. Removing a device keeps its folders. Adding and removing a device are single calls to the running Syncthing, as in Syncthing's own interface: the app keeps no record of them, shows an error when Syncthing does not answer 200 so the user can repeat the action, and after a restart shows the devices Syncthing loaded. On first run the wait screen's second action reads "Use another ID": it is enabled while Syncthing runs, removes the screen's device and returns to the form once Syncthing has saved the removal. Check: JVM tests of the order and of recovery; a host test that Syncthing drops the folder's index and offers the folder again; a host test that a configuration write Syncthing cannot save stays in the running configuration and is gone after a restart.
- [x] **Scanner.** Scan asks for the camera permission at that moment and opens a preview; a valid device ID adds the device and opens the wait screen at once. After a refusal, pasting works as before. ZXing core (pure Java, QR reader only) decodes; the preview uses the platform camera API or a library whose native code passes `dev/check-16kb.sh`. The manifest declares the camera permission and the camera as an optional feature. New dependencies use licences F-Droid accepts, are recorded in `gradle/verification-metadata.xml` and appear in About. The scanner replaces the demo fill-in and its message. Check: a JVM test decodes a code made by the app's QR generator; an instrumented test covers the refusal; the F-Droid scanner workflow passes on the branch.
- [x] **Add a device screen.** Untrusted device moves under a collapsed Advanced. A line reads "Needs Syncthing on your computer", with a Share action that sends `https://syncthing.net/downloads/` through the share sheet. Check: a Compose test of Advanced; the `add-device` scene.
- [x] **Automatic accept**, after Remove is merged. On the first-run wait screen, once the awaited computer's offers have been unchanged for one second: exactly one offer, free of a folder password on both sides and from a trusted device, is accepted through the app's own sequence (`acceptFolder`: receive-only, paused, ignores `*`, then resumed), and Files opens. Syncthing's Auto Accept flag stays off. Cards remain for several offers, for an offer that needs a password, and for a folder the user removed earlier. `dev/e2e-emulator.sh` expects Files straight after the device connects. Check: view model tests of each case; `bash dev/e2e-emulator.sh`.
- [x] **Batch 1 close.** `docs/decisions.md` records automatic accept, the device name, the scanner library and folder removal. `docs/design/flows.md` (flows 1, 3 and 9), `docs/design/ui.md`, `docs/verification.md`, the screenshots and their README match the app (`bash dev/screenshots.sh`, `bash dev/e2e-emulator.sh --screenshots`). `bash dev/check.sh` passes.

### Batch 2, everyday use and further computers
- [x] **Tap to open.** Tapping a file that is not on the device: on an unmetered network the download starts at once, with the message "Downloading… opens when ready" and Cancel, which stops that download and clears the file's selection; on a metered network a dialog asks first and shows the size. Download now in the row menu works as before. Check: `FilesViewModelTest`.
- [x] **Folder size.** An unselected folder row shows its full size ("8.4 GB"), a partly selected one "2.9 of 8.4 GB selected". Check: `FolderViewTest`, `FilesModelTest`.
- [x] **Sync finished.** "Sync finished" for Sync and Download now shows for about 3 seconds while the app is on screen and for 30 seconds in the background, then disappears by itself. Check: an instrumented test next to `SyncJobTest`.
- [ ] **Network resume**, in its own pull request. A Sync paused by the network resumes by itself when an allowed network returns, also with the app in the background: the job carries the setting's network constraint and asks to be rescheduled. Its notification reads "Waiting for an allowed network", with Stop. A Download now started during the wait leaves the Sync able to resume (both use job ID 71 today). A pause from the Pause button waits for Resume as before. While the network blocks Sync, the bar has a Change action that opens Sync network. Check: `TransfersTest`; `bash dev/e2e-emulator.sh`, with its Wi-Fi step expecting the job to run again by itself, on `E2E_API=34` and `E2E_API=36`.
- [x] **Offers from Settings.** Add device from Settings shows the device's folder offers as cards on the same screen, above Done. Check: a view model test; a scene.
- [x] **Requests to connect.** The app reads `/rest/cluster/pending/devices` (event `PendingDevicesChanged`) and shows "<name> (<short ID>) wants to connect" with Add and Ignore, on Add a device, My device ID and Devices in Settings. Add opens the wait screen. My device ID opened on first run says to add this phone on the computer and to keep the screen open. Check: `RestJsonTest`; a host test that a dialling peer appears; view model tests.
- [x] **Nearby devices.** Add a device lists up to five device IDs that local discovery has heard (`/rest/system/discovery`), leaving out devices already added, each with its identicon, as Syncthing's own Add Device dialog does. A tap fills the ID field. The app holds a multicast lock while the screen is open. Check: `RestJsonTest`; a view model test; the `add-device` scene.
- [x] **Introducer.** After the first trusted computer is paired, a banner on Files offers once to bring in the other computers through it. Its text says: the phone gets every device that shares the folder with that computer; they leave when that computer drops them; each approves the phone once; a device that needs a folder password is added by hand. Accepting sets Syncthing's `introducer` on that device. Its sheet shows the setting as a switch, and the sheet of a device that came this way names that computer. Check: a host test that an introduced device appears on the phone; view model tests.
- [ ] **Batch 2 close.** `docs/decisions.md`: Network levels (tap to open), Pause and stop behaviour and Transfer messages (network resume) and Folder size are updated; Sync finished, requests to connect and Introducer are added. Flows 1, 2, 3, 5, 6, 7 and 9, `docs/design/ui.md`, `docs/verification.md` and the screenshots match the app. `bash dev/check.sh` passes.

### Batch 3, polish
- [x] **Settings order.** Sync (Sync network, Offline mode), Devices, Folders, Storage, Advanced (Discovery and relays, My device ID), About. Storage opens On device sorted by size; with several folders it opens the folder list. Check: the `settings` scene.
- [x] **Status.** The status without a connected device reads "No computer connected", and the status line opens a sheet that lists the devices with advice. "Syncthing could not start" has Retry, and a link to Discovery and relays when its saved choice is unreadable. Check: view model tests.
- [x] **Folder password.** After Save or Accept, show "Saving…" while Syncthing saves the change. A successful Save shows "Saved". A successfully configured offer follows the normal offer navigation. If saving fails, keep the form open for Retry. If Syncthing later reports a password problem, show the device warning and let the user reopen Folder password from Files or Settings. Opened from a folder's banner, the form preselects that folder and keeps the other choices visible. The hint reads "Use the folder password set on your computer." Check: `FolderPasswordViewModelTest` and the password persistence and offer recovery tests.
- [x] **Sort and tab.** The sort order is saved in the app settings and applies in every folder. The app opens on On device when offline mode is on or the phone is without a network. Check: `AppSettingsTest`; a view model test.
- [x] **Time remaining.** The bar and the notification show "about 12 min left", from a smoothed rate. Check: a unit test with a virtual clock.
- [x] **On device groups.** On device is grouped by parent folder (for example a season), headed by the path inside the shared folder, each group with "Remove (14.2 GB)" and one confirmation. Check: `FilesModelTest`; the `files-on-device` scene.
- [ ] **Long texts.** At 360 dp width: the sync bar puts its buttons under the text when they are too wide for one row; a Files banner puts its buttons under the text, as the offer card does; a Settings row puts the value under the title; the On device tab label fits its half. Check: Compose tests with English sample labels as long as the German and Russian ones: 25, 10 and 5 characters in the paused bar, 10 and 8 on a banner, a 27-character Settings title, a 23-character tab label.
- [ ] **Wording.** Pasted text that contains a device ID is accepted. Share on My device ID sends the ID with one line: "In Syncthing choose Add Remote Device and paste this ID". The row state "On device, outdated" reads "Update available". Check: `DeviceIdsTest`.
- [ ] **Batch 3 close.** Flows 2, 3 and 9, `docs/design/ui.md` and the screenshots match the app. `bash dev/check.sh` passes.

## Pull requests
- Batch 1: wait screen, device name and first Files states; folder list and Remove; scanner and Add a device screen; automatic accept, last.
- Batch 2: tap to open, folder size and Sync finished; network resume alone; offers from Settings, requests to connect and Introducer.
- Batch 3: Settings order, status and folder password; sort and tab, time remaining and On device groups; long texts and wording.

## Design
- Syncthing's running configuration is the only record of devices. A suspending Add checks the
  new ID and trust against a fresh read through `DeviceConfig`, then makes one write: a PUT
  for a new device, an empty PATCH for one already there, so `Added` means Syncthing answered
  200 after saving. Offline, own-ID, trust and save refusals leave the form open with an
  explanation. Removing a device is one DELETE that runs only in a session. The app keeps no
  journal of either and replays nothing at startup. Tests cover each refusal, a write that
  Syncthing applies but cannot save, and a restart after it.
- `SyncEngine` publishes whether the session has completed its first refresh. Its file-list flow
  publishes one browse result with the entries and local copies. Only a successful remote browse
  can confirm an empty list. A saved index receipt is pruned when its configured folder disappears.
- `filesList` selects the Files state from those inputs. An empty unconfirmed browse turns empty
  after 30 seconds with a connected folder peer. Offline, no peer, unavailable and removed have
  separate messages. Navigation waits for an accepted folder to appear in the configuration.
- JVM tests cover the decision table, the demo index and timeout, peer handoffs and a restored
  route. Engine and host tests cover a real browse, receipt reuse and the receive-only folder
  with ignore `*`. The pairing-waiting scene and Compose tests check the device ID and deadline.

## Done
- The wait screen restores the configured computer, shows the phone's name and full device ID
  as in Syncthing's New Device notice, and stays on for at most 10 minutes. Add keeps the
  navigation result through rotation and can retry a failed session start. Start-stack,
  view-model, engine and Compose tests cover these paths.
- Syncthing uses the Android device name, with the model as fallback, before sending Hello.
  A JVM test covers name selection and a host test verifies the peer sees the advertised name.
- Files opens after the offering computer is configured for the folder. It shows selection
  guidance, first-list progress, empty folders and connection-specific messages. It waits for
  catalogue recovery, retries incomplete first browses and preserves the index receipt per
  configured folder. View-model, REST parser and host tests cover these states.
- Accepting an encrypted share updates the offering computer's trust for new and existing
  folders. Ignoring an offer invalidates Retry for the matching folder and peer on the wait
  and Files screens, including a queued Files snackbar. The Files Retry snackbar is dismissible.
- The first three steps passed the local checks and the Emulator workflow, including both
  end-to-end runs. Light and dark screenshots cover the wait screen and first Files states.
- The folder list is the start screen with several folders. With one folder the root Files
  screen has no back arrow. Accepting an offer banner opens the configured folder.
- Settings sheets open folders or confirm removal. Folder removals clear selection in the
  journal write and retry the Syncthing DELETE until HTTP 200. Device removal keeps local
  files and selection. Use another ID is disabled until Syncthing runs, removes the screen's
  device and returns to the form once Syncthing confirms.
- A newly configured folder replaces the first-run wait screen. The Add a device form and
  My device ID stay open, with home inserted beneath them. A device Add or Remove that
  Syncthing does not answer with 200 shows an error and can be repeated. The app keeps no
  record of it and after a restart shows the devices Syncthing loaded. JVM, host and emulator
  tests cover both transitions and a write that Syncthing cannot save.
- The host test confirms the removed index is gone, the offer returns after reconnect, and
  accepting it again receives a full index. The local checks passed. Light and dark
  screenshots cover the folder list, single-folder roots, Settings and the wait screen.
- The scanner uses CameraX 1.5.3 for its PreviewView and camera lifecycle. ZXing Core 3.5.4
  decodes device IDs. The F-Droid scan and 16 KB checks pass.
- Add a device keeps Untrusted device under a collapsed Advanced row. Share opens the
  system share sheet with `https://syncthing.net/downloads/`.
- The first-run wait screen accepts the awaited trusted computer's sole password-free offer
  after one stable second. Other offers remain available for manual handling, including offers
  for previously removed folders after a restart. The view-model tests and `bash dev/check.sh`
  passed. The local emulator opened Files automatically and verified receive-only mode,
  ignores `*` and Syncthing's Auto Accept flag off.
- The Settings wait screen shows offers from the newly added computer above Done.
  Incoming requests appear on Add a device, My device ID and in Settings. Add opens
  the wait screen and Ignore saves the request in Syncthing's ignored devices.
- Add a device fills the field from a nearby ID and holds a multicast lock while open.
  Files offers introductions through the first trusted paired computer. Device sheets show
  the Introducer switch and name the introducing computer where applicable.
- The focused view-model and REST parser tests, host tests for pending requests, local
  discovery and introductions, and `bash dev/check.sh` passed.

- The decisions, flows, UI and verification docs describe the shipped pairing and removal
  behavior. The demo scenes and real-engine Files screenshots show the current app in both
  themes. `bash dev/screenshots.sh`, `bash dev/e2e-emulator.sh --screenshots` and
  `bash dev/check.sh` pass.
- Tapping a remote file starts a download on an unmetered network and asks for confirmation
  with the size on a metered or unknown network. Cancel stops the download and clears the
  selection. `FilesViewModelTest` covers the behavior (#87).
- A folder row shows its full size or the selected size out of the total. `FolderViewTest`
  and `FilesModelTest` cover the sizes (#87).
- Sync and Download now completion notices expire after about 3 seconds in the foreground
  and 30 seconds in the background. Opening the app clears the background notice.
  `TransferCompletionTest` covers both paths (#87).

- Settings shows Sync, Devices, Folders, Storage, Advanced and About in order. Storage opens
  On device sorted by size, with a folder list for several folders. `StartStackTest` verifies
  the routes, and the `settings` scene shows the updated layout in both themes.
- The Files status opens a sheet with computers, connection advice, Retry for startup failure
  and Discovery and relays for an unreadable saved choice. `FilesViewModelTest` covers the
  status and recovery actions.
- The folder password form shows Saving… until Syncthing saves the change. Save shows Saved,
  and a configured offer follows the normal navigation. A later password problem appears in
  Files and Settings. The form preselects the banner's folder and keeps other choices visible.
  View-model, password persistence and offer recovery tests cover the flow. The light and dark
  scenes show the offer form and the Files warning.
- The sort order is saved in the app settings and applies in every folder; Storage still opens
  sorted by size. A folder root opens on On device in offline mode or without a network.
  `AppSettingsTest` and `FilesViewModelTest` cover both.
- A running sync or download shows "about 12 min left" in the bar and the notification, from a
  rate smoothed over about 20 seconds, after 5 seconds of measuring; from an hour on it rounds
  to 5 minutes. After 15 seconds without progress it disappears until new bytes are measured
  afresh. `RemainingTimeTest` drives the estimate, a stall and the recovery with a virtual clock.
- On device groups its files by parent folder, headed by the path inside the shared folder or
  the folder's name for its root files, in the chosen sort order. Each group's "Remove (14.2 GB)"
  removes exactly the listed files after one confirmation: one journal write deselects them all,
  a restart finishes the removal, and the confirmation closes for good once those files are gone.
  `FilesModelTest`, `FilesViewModelTest`, `SelectionStoreTest` and `RemovalsTest` cover the
  groups; the `files-on-device`, `files-offline`, `files-syncing` and `files-tap-download` scenes
  show groups, the offline start on On device and the time left in both themes.

## Next
- Network resume in its own pull request.
- Batch 2 close.
