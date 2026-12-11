---
title: Download from a computer on the local network directly
priority: P1
assignee: agent
---

## Goal
When the computer that holds the files is on the same local network as the phone, the phone finds it there and downloads from it directly, not through the internet or a relay, and keeps preferring that path while it is available.

## Steps
- [ ] Find what Syncthing already does: whether a peer reachable both on the local network and through a relay connects directly, and whether an existing relay or internet connection moves to the local address once it appears. Record the result in `docs/decisions.md`. Check: a host test with two Syncthing instances on one network and a relay available.
- [ ] Where Syncthing does not do it by itself on Android, make the app do it, for example local discovery broadcasts while syncing and Syncthing's connection priorities. Check: an emulator end-to-end run where the computer is on the local network shows a direct connection, never a relay.
