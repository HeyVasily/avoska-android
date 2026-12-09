---
title: Show data used over the local network and over the internet
priority: P1
assignee: agent
---

## Goal
Settings shows how much data Avoska has received and sent each month, split into local network and internet, so a user on a limited plan sees roughly what syncing costs. Approximate numbers are enough.

## Steps
- [ ] Count: while a sync runs, every 10 minutes and when it finishes, the app reads Syncthing's per-connection byte counters and adds their growth since the last reading to the current month. A relayed connection counts as internet, a connection Syncthing marks as LAN counts as local network, any other as internet. A counter that restarted counts from zero. Totals per month are kept in the app settings. Check: a JVM test of the counting, including a restarted counter.
- [ ] Screen: a "Data used" row in Settings opens this month and earlier months, with local network and internet for each. Check: a view model test; a `data-used` scene.

## Next
Start with Count.
