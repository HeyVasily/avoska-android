---
title: Show and change the sort direction
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/AppSettings.kt
  - app/src/main/java/app/avoska/backup/
  - app/src/main/java/app/avoska/ui/files/
  - docs/
---

## Goal

The sort menu in Files shows with an arrow whether the list is ascending or descending, and the user can turn the direction around.

## Steps

- [ ] The chosen item of the sort menu (Name, Size, Date) has an arrow up (ascending) or down (descending). TalkBack says the direction too.
- [ ] A tap on the chosen item turns the direction around. Choosing another item starts with its usual direction: Name from A to Z, Size from the largest, Date from the newest.
- [ ] The direction applies wherever the order does: All files, On device and the search results. Folders stay above files as now. It is remembered with the order and goes into the settings backup.
- [ ] Tests for both directions of each order and for the remembered direction; screenshots of the menu, light and dark.
- [ ] Record the behaviour in `docs/decisions.md` (Sorting).

## Done

- `SortOrder` has only NAME, SIZE and DATE. The direction is fixed in `sortRows` and `groupOnDevice` (`ui/files/FilesModel.kt`): names ascending, sizes and dates descending. Nothing on the screen shows it.

## Next

Start with `SortMenu` in `ui/files/FileSearchBar.kt`.
