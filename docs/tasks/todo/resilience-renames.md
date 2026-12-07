---
title: Renames with the selection following the content
priority: P2
assignee: agent
depends_on: [resilience-tests]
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
App (`Reconciler`, `SelectionStore`, `Catalogue`, `RestSyncEngine.setKeep`), each with JVM outcome tests that assert the file, the catalogue row and the rule together:
- [ ] A published copy follows a rename and keeps its selection, also through a chain (A → B → C) when the app sees only the last name, and keeps it when the peer then edits the moved file (the new content downloads).
- [ ] A deselect wins over the move to that name, planned before or after it, and over a later rename of the same content (A → B, deselect B, B → C: C stays unselected), also when the copy of A is published after the deselect.
- [ ] The cancellation covers only that pending move: a later explicit select of any name makes it a move source again (A → B, deselect B, B → C, select C, C → D: D stays selected), and a file with identical bytes under another name moves by its own selection.
- [ ] A reused name is judged by its own content: planning and journal replay (`followMove`) make the same destination-and-content decision, so no catalogued copy is left without its rule.
- [ ] A deselect is acknowledged only once its cancellation is durable, in the same atomic write as the removal journal; an unavailable index answers the deselect as failed, distinct from a name the index does not list.
- [ ] The cancellation ends at an explicit select and after the session's cleanup; the session end leaves no cancellation and no removal. Tested through `Catalogue.apply(cleanup = true)` and a reload of the store.
- [ ] Decide in [decisions.md](../../decisions.md) whether a deselect of a name the phone does not list yet wins (only the debug command can issue one).

Suite (`dev/resilience/`):
- [ ] The model extends today's `settled` and `carry`: a rename is due whenever the phone held the current content of a selected name just before it, or the name was due and renamed again; `settle` after each passed checkpoint fixes the rest.
- [ ] An open source whose current copy the harness sees just before the next rename becomes due.
- [ ] A due name whose move the harness sees completed keeps its obligation through a peer edit.
- [ ] A copy confirmed by a passed checkpoint keeps its obligation through chains and races until a deselect, a delete or an edit ends it.
- [ ] The old name's rule after a rename before the first copy is checked on its own.
- [ ] The generator deselects renamed names, gated on the phone listing the rename (`remoteSequence` read with a bounded retry; an unavailable read is recorded apart from a listing delay).
- [ ] Host tests: the reference app with late index, folder read and publication, passing every random scenario, and one broken app per rule above failing; `bash dev/check.sh` passes.
- [ ] Resilience run of 6 seeds of 3 rounds on API 34 and API 36 green, with deselects of renamed names in the traces.

## Done
- Nothing yet. The first version of the suite ([resilience-tests](../doing/resilience-tests.md)) requires a plain rename of a settled copy to follow, treats a rename in a race as optional for its round, and never deselects a renamed name in that round.

## Next
Start with the JVM outcome tests for the histories in Steps, then the app change, then the suite model.
