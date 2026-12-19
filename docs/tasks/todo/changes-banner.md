---
title: Compact banner of changes from the phone
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/ui/files/
  - app/src/main/java/app/avoska/engine/
  - app/src/main/java/app/avoska/transfer/
  - app/src/main/res/values/strings.xml
  - app/src/debug/java/app/avoska/DebugHooks.kt
  - dev/screenshots.sh
  - docs/design/
---

## Goal
On Files, the banner of changes from the phone stays compact: collapsed to one summary line by
default, expandable to the full list with a bounded height and its own scroll, collapsible again,
with Cancel on every row when expanded and long names cut to one line. Nothing from the list
shows between the banners and the tabs, in light and dark. While a Sync sends changes from the
phone, the Sync bar and the notification say so instead of "Syncing · 0% · 0 of 0 B · file 0 of 0".

## Steps
- [ ] Collapsible banner: one change shows its row; several show "N changes wait for the next
  Sync" with Show; expanded rows ellipsize, the list has a max height and scrolls; Hide
  collapses. The expanded state lives for the screen session.
- [ ] Opaque header: the top bar column of Files has the screen background, so rows scrolled
  under it stay hidden.
- [ ] Sending changes: the run's status counts the changes left to send; the Sync bar and the
  notification show "Sending changes from the phone" and the count.
- [ ] Unit tests for the summary text and the bar state.
- [ ] Debug scenes `files-changes` (collapsed) and `files-changes-expanded`, light and dark,
  retaken with `bash dev/screenshots.sh`.
- [ ] docs/design/ui.md and flows.md describe the banner and the sending state.
- [ ] `bash dev/check.sh` passes.

## Done

## Next
Implement the banner.
