---
title: Keep large folders fast and safe to open
priority: P1
assignee: agent
depends_on: [review-defects]
touches: [app/src/main/java/app/avoska/engine, engine/bridge]
---

## Goal

A folder with 200,000 files opens and syncs without a crash, and the work after each change follows the size of the change.

## Steps

- [ ] Measure in CI: memory and time of a folder read at 10,000, 50,000 and 200,000 files, and how often it repeats during a download. Set the targets from the result.
- [ ] Do not hold the whole index as one JSON tree, and do not repeat the read for every index message, toggle and batch.
- [ ] Do not write the whole catalogue about every second during a download.
- [ ] Load the library and the catalogue off the main thread.
- [ ] Run Syncthing's database maintenance.

## Next

Read the results of the Large folders workflow and set the targets.
