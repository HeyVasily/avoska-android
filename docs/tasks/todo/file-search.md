---
title: Search files and move sorting into a menu
priority: P2
assignee: together
depends_on: []
touches:
  - app/src/main/java/app/avoska/ui/files/
  - app/src/main/java/app/avoska/engine/
  - app/src/main/res/values/strings.xml
  - docs/design/
  - docs/decisions.md
---

## Goal
In a large library the user finds a file by typing part of its name, in All files and in On device, and sorting sits in the top bar menu.

## Steps
- [ ] Design with the user: search scope (current folder and below, or every folder), matching rules (case, accents, Unicode normalisation), and where results show their path. Record the decision in `docs/decisions.md`.
- [ ] Check how a search over the remote index performs on the opt-in large index fixture (`TestBridgeIndexScale`), and pick an engine call or a local index that answers within a typing delay.
- [ ] Add the search field to the top bar of Files, with results that keep the row actions (switch, open, menu).
- [ ] Move the sort row into a top bar menu.
- [ ] Unit tests for matching and the view model; screenshots of the search and the menu, light and dark; update `docs/design/flows.md` and `docs/design/ui.md`.

## Done
- Files has a sort row under the tabs and no search. Searching was left out of the first design.

## Next
Start with the design step.
