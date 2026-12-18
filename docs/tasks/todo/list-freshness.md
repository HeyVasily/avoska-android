---
title: Fresh file list on opening the app
priority: P1
assignee: agent
depends_on: []
touches: [engine/bridge/, engine/, app/src/main/java/app/avoska/engine/, app/src/main/java/app/avoska/ui/files/, app/src/main/java/app/avoska/AppContainer.kt, app/src/debug/, dev/screenshots.sh, docs/]
---

## Goal

Opening the app shows how fresh the stored file list is, reaches the computer sooner, and lets the
user ask for a fresh list. Syncthing still stops when the app leaves the screen.

- A. Pull to refresh in Files and the folder list: Syncthing dials the computers now, without a
  restart and without touching a running transfer, and the list is read again. The indicator shows
  until a computer of the folder sent its index on a new connection, or 30 seconds pass.
- B. Each folder keeps the wall-clock time a computer last confirmed its index (the cluster
  configuration or an index from a computer of the folder on its current connection), in the status
  cache. While no computer of the folder has confirmed it on the current connection, the subtitle
  says "List from 2 h ago" instead of "Synced … ago". A separate flag carries this; `ListSource.LIVE`
  keeps its meaning.
- C1. The app holds a Wi-Fi multicast lock while it is visible, so the phone hears the computers'
  local announcements.
- C2. The app remembers the direct addresses a computer last connected on and gives them to
  Syncthing at the next start as a local discovery entry, without changing the device's
  configured addresses. A stale address fails and discovery goes on as before.

## Steps

- [ ] Bridge: `AnnounceKnown(knownJSON)` (loopback local announcement of remembered addresses) and
  `DialNow()` (pause and resume of configured devices that are not connected, so Syncthing dials
  them at once); engine host tests (`bash dev/test-engine.sh`).
- [ ] Engine: list confirmation times and remembered addresses in `Live` and the status cache;
  `refreshList`; announce at session start.
- [ ] UI: pull to refresh in Files and the folder list; "List from … ago"; multicast lock while visible.
- [ ] Kotlin unit tests for the confirmation times, the cache and the subtitle text.
- [ ] Screenshot scenes `files-stale-list` and `files-refreshing`, light and dark (`bash dev/screenshots.sh`).
- [ ] Docs: decisions.md, flows.md, ui.md, verification.md, engine/README.md.
- [ ] `bash dev/check.sh` on the final tree; Emulator and Resilience in CI on the pushed head.

## Acceptance

- With no computer of the folder connected, Files shows the list's age next to the connection state.
- Pull to refresh starts no Syncthing restart and leaves a running download running.
- The device's configured addresses stay as they were after a start with remembered addresses.
- Engine host tests show a phone that dials a remembered address and a phone that reconnects on
  `DialNow` before Syncthing's own redial.

## Done

## Next

Implement the bridge calls first.
