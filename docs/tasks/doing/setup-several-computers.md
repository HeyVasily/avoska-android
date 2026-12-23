---
title: Set up several computers on one live screen
priority: P0
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/ui/pairing, app/src/main/java/app/avoska/ui/files, app/src/main/java/app/avoska/engine, app/src/main/res/values/strings.xml, docs/design, docs/decisions.md, dev/e2e/run.py]
---

Blocks the next release. The release starts as soon as this task merges; the operator asked for it on 2026-12-22.

## Goal
A user with several computers sets up the phone in one pass. With three saved IDs it takes 2 taps on the phone, 4 with a password folder, instead of 15 taps and three trips to the notes. Setup with one computer gets no longer. Your computers is the only setup screen, also for Add a device in Settings; the two screens it replaces go. The other side is stock Syncthing.

## Behaviour
- **Paste** takes every valid ID in the clipboard and adds them at once, with Undo. It says what it skipped: duplicates, this phone's own ID, computers already added, an ID with a typo by its first seven characters.
- **Nearby devices** have an Add button in the row that adds at once, with Undo.
- **The scanner** stays open after a code, counts the added computers and skips a code it already read. Done closes it.
- **Each computer** has a row with its state: Looking for it, Found. Waiting for approval, Connected, Ready. A failed save shows Try again and does not stop the others. A slow computer does not block opening the files.
- **One instruction** tells what to do on every computer: find the phone's name and ID, Add Device, Sharing, tick the folders, Save.
- **Folders** without a password from computers added in this setup are accepted by themselves. A folder offered by several computers is one row. A later computer joins it without a question while nothing in the folder is in use; otherwise the phone asks once, and the question says that the folder is already on the phone and that the files of both computers become one list. A cross removes a folder. Nothing downloads until the user turns on files.
- **Asked as today:** folders with a password, offers that treat the phone as untrusted, folders the user removed before, and offers from computers added earlier.
- **Files** opens by itself with one computer, by Open files with several. While a computer is not ready, Files has a Finish setup banner.
- **Restore from backup** on the first screen leads to the same waiting screen. A restore from Settings and Android's own restore keep their dialog.

## Steps
- [x] Paste, Nearby and the scanner add several computers.
- [x] The live screen, grouped folder offers and the Finish setup banner.
- [ ] Unit and instrumented tests; end-to-end with two computers, one slow; the scanner test reads a code and stays open.
- [x] Update flows.md, ui.md and decisions.md; light and dark screenshots.
- [ ] `bash dev/check.sh` and the Emulator workflow green; independent review.

## Later
- Names from a pasted list.
- A hint about Syncthing's Introducer on the computers: one approval instead of one per computer, for folders shared with the main computer.
- Receiving IDs through Share.

## Done
- `SetupModel.kt` holds the rules, `SetupViewModel.kt` adds computers and accepts their folders, `ComputersScreen.kt` is the screen. Add a device, Confirm on your computer and their view models are gone.
- `SetupModelTest`, `SetupViewModelTest`, `StartStackTest` and `ApprovalWatchTest` cover the rules; `ComputersScreenTest` and `AppNavigationTest` the screen; `QrScannerCameraTest` reads a code in the Emulator workflow and stays open.
- `dev/e2e/run.py` has the case "two computers, one slow"; the backup scenarios check the first screen after a restore.

## Next
Run the Emulator workflow on the pushed head, then the independent review.
