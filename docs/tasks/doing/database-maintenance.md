---
title: Keep Syncthing's database from growing without end
priority: P2
assignee: agent
depends_on: []
touches:
  - engine/bridge/
  - app/src/main/java/app/avoska/engine/
  - docs/
---

## Goal

Syncthing's database on the phone stops growing with old records of changed, renamed and deleted files. The user notices nothing of the cleanup: no failed or delayed sync, and no session kept open for long.

## Steps

- [ ] Measure Syncthing's maintenance on the CI emulator with 50,000 and 200,000 files after several rounds of changes (`.github/workflows/large-folders.yml`): how long it takes, how long it locks the database, and the size of the database with and without it.
- [ ] Find out what happens when the app stops Syncthing, or is killed, in the middle of it: the database stays intact, `Stop` stays within its time, and the next session goes on as usual.
- [ ] Run it at most about once a week, when nothing is downloading and no change is being sent, in a session that is open anyway. Choose between `DBMaintenanceInterval` and a call of the maintenance at the right moment by the measurements.
- [ ] Tests: it runs when it is due and not before, a transfer goes first, and a stop during it is safe.
- [ ] Record the rule and its reason in `docs/decisions.md`.

## Done

- Maintenance never runs in the app: `syncthing.Options` in `engine/bridge/bridge.go` leaves `DBMaintenanceInterval` at 0. Syncthing on a computer runs it every 8 hours.
- Host test, 50,000 files of 24 blocks: about 250 MiB after the first index, and 361 MiB after four rounds that each change 10 % and rename 10 % of the files. Maintenance takes 0.6 to 1.2 s there. It does not shrink the file, but the next round then fits into the freed space.
- With an interval set, Syncthing starts overdue maintenance one minute after its start, whatever runs then.

## Next

Start after the release that contains the work on large folders. Begin with the measurements.
