---
title: Add, delete and move files from the phone
priority: P1
assignee: together
depends_on: []
touches:
  - engine/bridge/
  - engine/
  - app/src/main/java/app/avoska/engine/
  - app/src/main/java/app/avoska/transfer/
  - app/src/main/java/app/avoska/ui/
  - app/src/main/AndroidManifest.xml
  - app/src/main/res/values/strings.xml
  - dev/resilience/
  - docs/decisions.md
  - docs/design/
  - docs/verification.md
---

## Goal
The user shares a file from any app to Avoska, picks a folder of the library and a name, and the file reaches the computers. The user can also delete, rename or move a file that is on the phone. A file added from the phone stays on the phone as a selected file; until a computer has confirmed it, it cannot be switched off or removed from the phone.

The library folder stays receive-only with the ignore set `*` at all other times. For one change at a time, the app holds every transfer, switches the folder to send-only, lets Syncthing scan exactly the changed paths, waits until one computer that shares the folder has the result, and then restores receive-only and `*`. A change works on files that are on the phone; the app offers it only for them.

## Steps
- [x] Prove the mechanism with host tests in `engine/` against real peers (the same harness as the existing host tests):
  - a new file at a path the computers do not have: send-only with `!/path` unignored, a scan of that path, the peers receive exactly that file, and nothing else in their folders changes;
  - the restore to receive-only and `*` leaves the phone's index and the peers' folders unchanged, and the next download still works;
  - a file the phone holds with the global content: the scanned entry keeps the global version, so unignoring it announces no change;
  - delete and rename of such a file: the peers apply the delete, or detect the rename from the blocks;
  - a concurrent change on a computer gives Syncthing's conflict copy, and no data is lost;
  - a kill at every step: the next start restores receive-only and `*` from a journal and removes the copies; the change then runs again and completes.
- [x] Record the design in `docs/decisions.md`: the switch, the journal, confirmation by the first computer that has the result, and the switch guard for unconfirmed files.
- [x] Move the switch, the journal and the recovery from the host tests into the bridge, with an API covered by the host tests; the folder settings (no watcher, no rescans, permissions ignored, no conflict copies) also for existing folders at start.
- [x] The engine's queue of changes, the outbox, the finish of a confirmed change and the guards, with unit tests.
- [x] Share target (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`): pick a folder and a name, copy the file into the app, a queue with progress and the same job, network and notification rules as downloads.
- [x] The file menu for files on the phone: Remove from device leaves the menu (the switch removes the copy; the on-device group keeps its Remove). Delete… opens a dialog saying the file is deleted from the phone and from the computers; Yes queues the delete for every device. Rename… and Move… as designed. None is offered for a name with control characters or spaces at its ends. An unreadable queue shows an error with Reset changes. Record the menu in `docs/decisions.md` and `docs/design/flows.md`.
- [x] Switch guard: until a computer has confirmed a change of a file, its switch cannot be turned off and the on-device group's Remove is refused.
- [ ] Resilience: phone changes in the scenario, with kills and network loss during the switch; the computers' folders never lose a file the user did not delete.
- [ ] Screenshots, `docs/design/flows.md`, `docs/verification.md`.

## Done
- The mechanism holds against the pinned Syncthing with two computers and the app's folder settings: `engine/phone_change_test.go`, run with `bash dev/test-engine.sh -test.run '^TestPhoneChange'`. The switch runs in the bridge (`StartChange`, `ChangeProgress`, `CancelChange`, recovery in `Start`); the app does not call it yet. A change is confirmed by the first computer that has it.
  - `TestPhoneChangeNewFile`: new files in a new and in an existing directory reach both computers; nothing else changes.
  - `TestPhoneChangeRestoreKeepsIndex`: the restore keeps the phone's list and the computers' indexes; the bridge then downloads an updated file and the phone's own file.
  - `TestPhoneChangeHeldFileAnnouncesNothing`: a held copy takes the global version and nothing is announced; a copy with another modification time is refused, and so is every copy without `ignorePerms`.
  - `TestPhoneChangeDeleteAndRename`: delete, rename in place and move to a new directory; the computers keep the inode of a renamed file.
  - `TestPhoneChangeConcurrent`: delete or new file against a newer or older edit on a computer; no content is lost.
  - `TestPhoneChangeKill`: a kill after every stage for a new file, a delete and a rename, after both computers have the change, and after one has it while the other is off; the change runs again after each.
  - `TestPhoneChangeAdoptWindow`: a computer's file pulled before the switch to send-only refuses the change, and the computers keep it.
  - `TestPhoneChangeSpecialNames`: names with glob characters; their siblings stay ignored.
  - `TestPhoneChangeRenameLosesItsName`: a computer's newer file takes the new name while the old name's deletion reaches the computers; sent again under a conflict name, nothing is lost.
  - `TestPhoneChangeOnADeletedName`: a new file and a rename onto a name with a newer deletion, recorded on the phone or not, take the name.
  - `TestPhoneChangeCancel`: a cancel before the phone announced the change cancels it; once a computer has it, the change is applied.
  - `TestPhoneChangeUnreadableJournal`, `TestPhoneChangeRejectsInvalid`, `TestPhoneChangeFolderSettings`: a start refused with an unreadable or unsafe journal, invalid requests including names an ignore line cannot hold, and the folder settings forced at start.
- The engine queues changes (`PhoneChanges`), sends them first in a Sync or an automatic update (`Transfers`), finishes a confirmed change in the library, also at the next start, and guards the paths of unfinished ones; the UI does not offer changes yet. Unit tests: `PhoneChangesTest`; `PhoneChangeFinishTest` (a start finishes confirmed changes stopped between any two steps, a delete keeps its directory's rule, an added file keeps its entry until its selection is saved, a lost new name of a rename is sent again under a conflict name, a change that ran is cancelled only while the index shows none of its result, an unreadable queue guards everything until reset, guarded files cannot be deselected or removed); `TransfersTest` (changes before downloads, none in Download now or a Sync waiting for its network, a failing folder held back for the run, the confirmation timeout from the confirmation wait on, Pause, a change confirmed as it is cancelled, the automatic update's failure limit); `RemovalsTest` (a guarded file survives its directory's cleanup, an unreadable queue deletes nothing).
- Share target: `ShareActivity` (Add to Avoska, flow 6a in `docs/design/flows.md`) takes `ACTION_SEND` and `ACTION_SEND_MULTIPLE` of any type, only content URIs of other apps. The engine queues the files (`addFiles`, refused as a whole by name, taken name or space), copies them into the outbox one at a time in its own scope with progress (`copies`), then queues them and asks for a Sync; a copy a stop interrupted is dropped at the next start. Files shows unconfirmed changes with Cancel, and Sync is enabled while changes wait. The status cache keeps each folder's devices, so a folder takes files before Syncthing has started. Unit tests: `PhoneChangeAddTest`; instrumented: `ShareTargetTest` (a MediaStore content URI queued with its bytes).
- File menu: Rename…, Move… and Delete… replace Remove from device, with their dialogs; refusals show in the dialog or as a message; an unreadable queue shows Reset changes. Switch guard: a file with an unconfirmed change has its switch off-limits, and the group's Remove says it waits for a computer. Save to Downloads (from its own change) is in the menu too. Unit tests: `FilesModelTest`.
- A rename retried after an unrecorded result whose old name is deleted everywhere is sent under a conflict name: the bridge reports `mine` for a refused change too (`TestPhoneChangeRenameRetryAfterItsNameWasTaken`).
- The design is the accepted entry "Changes from the phone" in `docs/decisions.md`. Accepted folders have no watcher or periodic rescans, ignore permissions and make no conflict copies.
- A hard link in the app's data directory is refused on the API 34 and 36 emulators; the switch copies files.

## Next
Resilience with phone changes. Open point: a device with only encrypted data was not tested; until it is, such a device never confirms and a folder shared only with such devices has no changes.
