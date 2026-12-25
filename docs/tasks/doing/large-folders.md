---
title: Keep large folders fast and safe to open
priority: P1
assignee: agent
depends_on: [review-defects]
touches: [app/src/main/java/app/avoska/engine, engine/bridge]
---

## Goal

A folder with 200,000 files opens and syncs without a crash, and the work after each change follows the size of the change.

Proposed targets, measured with the [Large folders workflow](../../ci.md#large-folders) on its debug build and emulator:

| Measurement | Now | Target |
|---|---|---|
| 200,000 files | crashed on 12 of 13 opens with the index | no crash, peak heap at most 120 of 192 MiB |
| One folder read, 100,000 files | 36 s | at most 3 s |
| Start until the list is shown, 100,000 files | 40 s | at most 6 s |
| Folder reads for a selection; for a download of 10,000 files | 3; 22 | 0; at most 2 |
| Share of the first exchange spent in folder reads, 100,000 files | 96% | at most 10% |
| Catalogue bytes written for a download of 10,000 files | 52 MiB | at most 5 MiB |
| First frame with 10,000 downloaded files, over the one without | 3.4 s | at most 0.3 s |

## Steps

- [x] Measure in CI: memory and time of a folder read at 10,000, 50,000 and 200,000 files, and how often it repeats during a download. Set the targets from the result.
- [ ] Check each directory of the library once in a folder read, not each part of each name.
- [ ] Do not repeat the read for every index message, toggle and batch.
- [ ] Do not hold the whole index as one JSON tree, nor the bridge's lock for the whole read.
- [ ] Load the library and the catalogue off the main thread.
- [ ] Do not write the whole catalogue about every second during a download.
- [ ] Update the status and the file list from the change, not from the whole folder.
- [ ] Decide on Syncthing's database maintenance: it stops the growth after changes and does not shrink the file.

## Done

- The measurement is `dev/large-folders.sh` and the Large folders workflow, started by hand.
- The app survives 175,000 files with a full heap and runs out of memory at 200,000, with 2048 and with 4096 MiB of device memory.
- About four fifths of a folder read (77 to 85% at 10,000 to 100,000 files) is `Catalogue.localPath`, which asks the file system about every part of every name.

## Next

Confirm the targets and the order of the steps, then start with the check of the names.
