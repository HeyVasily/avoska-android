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

- [x] Measure Syncthing's maintenance on the CI emulator with 50,000 and 200,000 files after several rounds of changes (`.github/workflows/large-folders.yml`): how long it takes, how long it locks the database, and the size of the database with and without it.
- [x] Find out what happens when the app stops Syncthing, or is killed, in the middle of it: the database stays intact, `Stop` stays within its time, and the next session goes on as usual.
- [ ] Run it at most about once a week, when nothing is downloading and no change is being sent, in a session that is open anyway. Choose between `DBMaintenanceInterval` and a call of the maintenance at the right moment by the measurements.
- [ ] Tests: it runs when it is due and not before, a transfer goes first, and a stop during it is safe.
- [ ] Record the rule and its reason in `docs/decisions.md`.

## Done

- Maintenance never runs in the app: `syncthing.Options` in `engine/bridge/bridge.go` leaves `DBMaintenanceInterval` at 0. Syncthing on a computer runs it every 8 hours.
- Measured by `TestDatabaseMaintenance` and `TestMaintenanceInterrupted` through the Large folders workflow with `database` on: [run 1](https://github.com/HeyVasily/avoska-android/actions/runs/51809997589), [run 2](https://github.com/HeyVasily/avoska-android/actions/runs/51811336428). Files have 24 blocks; each round changes 10 % and renames 10 % of them.

| | 50,000 files | 200,000 files |
|---|---|---|
| Database after the first index | 256 MiB | 1,024 MiB |
| After 5 rounds without maintenance | 383 MiB | 1,532 MiB |
| After 5 rounds with maintenance after each, constant from round 3 | 298 MiB | 1,192 MiB |
| Write-ahead log while an index comes in, with or without maintenance | up to 298 MiB | up to 1,055 MiB |
| Maintenance after 5 rounds, emulator, nothing in the page cache | 5.2 to 7.9 s | 21 to 34 s |
| The same with the database in the page cache | about 0.5 s | about 2.8 s |
| Its write-ahead log | 38 MiB | 152 MiB |

- Maintenance blocks every write to the folder's index for its whole length and no read: on the emulator, reading one file took at most 9 ms during it, and the whole list as long as before. It added at most 3 MiB to the memory of the process.
- It does not shrink the database file; new entries fill the freed space. What it frees is mostly the block lists of changed and deleted files. Names of deleted files stay for 15 months.
- **Stop during it:** Syncthing cancels it and rolls it back. Stop took at most 0.83 s on the emulator and 1.25 s on the host, against up to 1.0 s without maintenance.
- **Kill during it:** at five moments for each size, the integrity check passed and the next session listed the same files; on the host the next session also got a new change from the computer. The next maintenance does the work again.
- **Interval:** with an interval set, Syncthing starts overdue maintenance one minute after its start, whatever runs then, and remembers the last one across sessions. A session shorter than that runs none.
- **Call:** `App.StartMaintenance` and `App.LastMaintenanceTime` are public, so no patch is needed. Only stopping Syncthing cancels a call.
- Not measured: a physical phone, the app itself with maintenance on, and maintenance on full storage.

## Next

Decide on the recommendation: set `DBMaintenanceInterval` to seven days in the bridge and add no scheduling of our own. Downloads write nothing to this database. A change from the phone, or an index from a computer, that meets the weekly maintenance waits for its end. If accepted, drop "a transfer goes first" from the steps, set the option and record the rule in `docs/decisions.md`.
