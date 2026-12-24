---
title: Reset Avoska from Settings
priority: P2
assignee:
depends_on: []
touches: [app, docs]
---

## Goal

A user can return Avoska to its first start: no computers, folders, settings or downloaded files, and a new device ID. Android's backup restores the computers and the ID after a reinstall, so reinstalling no longer does this. Does not block a release.

## Steps

1. The clear: `dataChanged()`, a marker in device-protected storage, `clearApplicationUserData()`; the marker repeats an interrupted clear at the next process start, before any store is read.
2. The backup agent deletes the stored identity after a reset.
3. Reset Avoska… as the last row in Settings, with two dialogs.
4. Tests: rules on the JVM, the dialogs on the device, a killed change in Go, a reset end to end.
5. Update `docs/design/flows.md`, `docs/design/ui.md`, `docs/privacy.md`, `docs/decisions.md`, `docs/verification.md` and the screenshots.

## Done

- Measured on API 34 and 36: after the clear Android restores nothing and Avoska closes. A reinstall before the next backup run brings the old ID, computers and folders back. A run after the clear replaces the settings but keeps the old ID, so the agent has to delete it.
- Decided: Android clears the data and Avoska closes; the user opens it again.

## Next

Step 1.
