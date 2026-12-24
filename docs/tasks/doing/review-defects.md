---
title: Fix the defects found in the app review
priority: P1
assignee: agent
depends_on: []
touches: [app, engine/bridge, docs]
---

## Goal

The defects below are gone, each with a test that fails without its fix.

## Steps

- [ ] A corrupt `selection.json` stays recognised as corrupt: the next change of the selection does not write an empty selection as a valid one, and no partial download is discarded. The user learns that the selection was lost.
- [ ] Syncthing does not run for a whole film: with only the player on screen it follows the background rules.
- [ ] A background check also runs when nothing is selected but a change from the phone waits.
- [ ] Ignore of an offered folder can be undone in the app.
- [ ] A file that goes from the phone because it was deleted on a computer leaves a line in View log.
- [ ] Texts: no "prototype build" and "will be listed here" in About, no "press Sync" in the failure notification.
- [ ] The queue of phone changes does not accept a rename that it cannot load again.
- [ ] A folder ID never changes the path of a request to Syncthing.
- [ ] Only Avoska's own notification opens Your computers.
- [ ] A backup file without a password holds no token of a relay or discovery server.
- [ ] The header of Files leaves room for the list on a 320 dp screen with 2x text.

## Done

## Next

The first step.
