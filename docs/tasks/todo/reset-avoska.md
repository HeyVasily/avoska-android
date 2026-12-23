---
title: Reset Avoska from Settings
priority: P2
assignee:
depends_on: [keep-device-id]
touches: [app, docs]
---

## Goal

A user can return Avoska to its first start: no computers, folders, settings or downloaded files, and a new device ID. Android's backup restores the computers and the ID after a reinstall, so reinstalling no longer does this. Does not block a release.

## Steps

1. Confirm on an emulator what Android restores after the app's data is cleared, and after a reinstall before and after the next backup run. Choose the way to clear from the result.
2. Add Reset Avoska… at the end of Settings. The first dialog lists what goes from the phone (the ID, computers, folders and their passwords, settings, downloaded files), says that files on the computers stay, warns about changes not sent yet and offers Save backup….
3. Ask for a second confirmation: this cannot be undone.
4. Stop a running sync, clear everything and open the first screen with a new ID.
5. Replace the copy in Android's backup at its next run. Say in the dialog that a reinstall before that run can bring the old ID back.
6. Say that the computers still list the old ID and that it can be removed there.
7. Update `docs/design/flows.md`, `docs/design/ui.md`, `docs/privacy.md` and the screenshots.

## Done

- After a reset the app starts as after a first install, under a new ID, and nothing is deleted on a computer.
- A kill at any point of the reset leaves either the old state or the first start, never a mix.
- A reinstall after the next backup run does not bring the old ID, computers or folders back.
- The reset works without Google services and with Android's backup off.

## Next

Step 1, after the release.
