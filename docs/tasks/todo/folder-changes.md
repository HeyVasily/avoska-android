---
title: Delete, rename and move folders from the phone
priority: P1
assignee: agent
depends_on: []
touches:
  - engine/bridge/change.go
  - engine/phone_change_test.go
  - app/src/main/java/app/avoska/engine/
  - app/src/main/java/app/avoska/ui/files/
  - app/src/main/res/values/strings.xml
  - dev/resilience/
  - dev/screenshots.sh
  - docs/decisions.md
  - docs/design/
  - docs/verification.md
---

## Goal
A folder that is on the phone has Rename…, Move… and Delete… in its menu, in Files and in search results, with the meaning a file has: the change applies on the phone and on the computers; Delete asks first and deletes the folder with its contents everywhere. Nothing that exists only on a computer is lost.

## Design

Which folders: a directory of a shared folder that takes changes, whose row is On device: it has at least one file, every file under it is selected and on the phone in its current version. None of its paths may have a queued change, and every path under it, old and new, must be one an ignore line can hold. So the phone has every file of the subtree and nothing exists only on a computer; a folder with a file that is not on the phone, is outdated or is downloading offers none of the three. Empty subdirectories are part of the folder and go with it.

One change for the whole folder, through the existing switch (not one change per file): one adopt, switch, scan, confirm and restore, one cancel, one journal.
- Queue entry: kind `delete` or `rename` with `directory`, `from` and `to` the directory paths, and the folder's content when queued: `files` (paths relative to `from`) and `dirs` (subdirectories relative to `from`). Its guarded paths are the directory at each end and every file and subdirectory under it, so the guards of a file (no deselect or Remove, no folder read deleting, moving or downloading it) cover each one. A new entry is refused when any of its paths is at or under a directory of a queued folder change, or a directory of its own holds a queued path.
- Rename… names the folder in the same directory; Move… picks an existing directory that is not the folder or under it. The new name is checked like a file's: a name a computer can create, not taken ignoring case.
- The bridge request lists the files with their library copies as sources, and the subdirectories. Before it starts, and again once send-only, the bridge checks the index: every live entry under `from` and under `to` must be one of the change's own (a listed file, its new path holding the phone's result, or a listed directory). Anything else, such as a file a computer added meanwhile, refuses the change (`folder-changed`), and the phone drops it: a newer change on a computer wins, as for a file.
- Adopt: copies of every listed file that still has its global content, the existing parent directories and listed subdirectories made, each directory unignored exactly (`/<dir>/*`, `!/<dir>`). Disk: each file renamed to its new path or deleted, new directories made, old ones removed deepest first. Scan: the changed paths and directories.
- Confirm: one trusted computer has every file's result and every new directory. Deleting an old directory is sent, but a computer keeps one that holds files it ignores (Syncthing refuses to delete them), so the confirm waits for the old directories only 10 seconds more on the same computer. A folder with only empty directories is not offered (its row is not On device), so a change always has a file to confirm.
- Space: like a file's change, each file is copied into the Syncthing folder for the switch, so the phone needs free space for the folder's size; otherwise the change fails with no space and stays queued.
- Applied: the library follows. Delete forgets each file and every selection rule at or under the folder. Rename moves each copy to its new path with the computer's index entry, and moves every rule at or under the folder to the new path; the new path gets a rule that keeps it when the folder was kept by a parent only.
- Superseded or refused: dropped, and the event log says why. One exception, as for a renamed file: a file whose old name is deleted everywhere but whose new name a computer's newer file took is queued again as a rename of its library copy to the conflict name of its new name, in the same write that drops the folder change. Everything else is left to the computers' state: deleted names leave the phone, renamed ones move with their copies, edits download again.
- Kill: the journal names every path and directory; the next start restores receive-only and `*` and removes the copies; the next run repeats the change, which finds what an earlier attempt left.
- Cancel: as for a file; once it ran, only while the index shows none of its result (every old file still a file, no new path present).
- Banner: "Deleting Photos", "Renaming Photos to Pictures", "Moving Photos to Archive/Photos", like a file. Delete… asks "Delete “Photos”?" with "The folder and its N files are deleted from this phone and from your computers with the next Sync."

## Steps
- [ ] Bridge: folder changes in `engine/bridge/change.go`; host tests in `engine/phone_change_test.go` (`bash dev/test-engine.sh -test.run '^TestPhoneChange'`): delete and rename with a nested and an empty subdirectory reach every computer and leave nothing else changed; a file a computer adds to the folder refuses the change; a kill during the switch is completed by the next attempt.
- [ ] App: queue entry, guards, queueing checks, library and selection on confirm, superseded handling; JVM tests.
- [ ] UI: folder menu in Files and search, folder Delete dialog, Move… without the folder's own subtree, banner text.
- [ ] Docs: `docs/decisions.md`, `docs/design/flows.md`, `docs/design/ui.md`, `docs/verification.md`.
- [ ] Screenshots of the folder menu and the folder Delete dialog, light and dark.
- [ ] Resilience: folder changes in the scenario, if cheap.
- [ ] Final commit deletes this file.

## Done

## Next
Implement the bridge stage.
