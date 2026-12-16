---
title: Renames with the selection following the content
priority: P2
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/engine/
  - app/src/test/java/app/avoska/engine/
  - dev/resilience/
  - docs/verification.md
  - docs/decisions.md
---

## Goal
A file renamed on the computer keeps its selection and its copy under the new name in every race (a rename during its download, chains, a peer edit after a move, a user action on either name), a user's deselect wins over a pending move, and the Resilience suite checks both by content identity. Today's rule ([decisions.md](../../decisions.md), "Renames on the computer") moves the selection on a plain rename and lets a race drop it; this task makes the selection follow the content in every race.

## Steps
- [ ] Resilience run of 6 seeds of 3 rounds on API 34 and API 36 green, with deselects of renamed names in the traces.

## Done
- App: `Reconciler.plan` and the catalogue's journal replay (`SelectionStore.followMove`) decide each move by one rule (`SelectionStore.mayMove`) on the destination and the content; the journal row stores whether the move carries the old name's selection. A deselect records a `Cancellation` with its removal journal in one atomic write (`RestSyncEngine.setKeep`), resolved from the index, or at the next folder read (`reconcileFolder`) for a name not listed yet or in Offline mode; a failed index read answers the deselect as failed. An explicit select and the session's cleanup (`Catalogue.apply(cleanup = true)`) end cancellations. `RenamesTest` covers the histories with the file, its catalogue row and its rule read back from disk.
- Decided in [decisions.md](../../decisions.md) ("A deselect wins over a pending move"): a deselect of a name the phone does not list yet wins once the phone lists it.
- Suite: due renames when the phone held the current copy, with its row, of a selected or carried name, or the name was due; a due name stays due through a peer edit once the harness saw the moved copy; old names keep their rule (`old_rules`), checked on their own; deselects of renamed names gated on the phone's `remoteSequence`, with `unavailable` and `delayed` recorded apart; no cancelled move after a session. Host tests: the reference app passes every random scenario, and one broken app per rule fails ([verification.md](../../verification.md#resilience-suite)).

## Next
Dispatch the Resilience workflow (6 seeds, 3 rounds) on API 34 and API 36 for the pushed head, and check that the traces contain deselects of renamed names.
