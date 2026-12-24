---
title: Say why nothing syncs
priority: P1
assignee: agent
depends_on: [review-defects]
touches: [app, docs/design]
---

## Goal

When files do not arrive or changes do not leave, the user sees the real reason and what to do.

## Steps

- [ ] The status line names what holds the sync back: a network level on this network, Offline mode, no computer reachable, a paused computer, no space. It opens a sheet with the reason, the setting to change and when each computer was last seen.
- [ ] "Sync failed" gives its reason.
- [ ] A change from the phone that keeps failing says so and why, instead of looking as if it waits. Deleting a large file does not fail for lack of space.
- [ ] "Looking for it…" during pairing ends with help for the usual causes.
- [ ] View log gives plain reasons with the names of computers and folders.

## Next

Show the user the texts and scenes before the code.
