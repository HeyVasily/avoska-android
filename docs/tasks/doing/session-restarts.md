---
title: Reconfigure the sync session without needless restarts
priority: P1
assignee: agent
depends_on: []
touches: [engine/, app/src/main/java/app/avoska/engine/, dev/e2e/, dev/e2e-emulator.sh, docs/decisions.md, docs/verification.md]
---

## Goal
Network, level and local-only changes never leave the phone unable to connect. The design avoids engine restarts instead of masking their effects.

## Background
In e2e run 50937884734 the phone restarted Syncthing three times in about 5 s: a network change, a level change and a local-only pass. The computer still held the old connections and then closed every new dial for 2 minutes. A 1.5 s settle that merges restarts hides the stall, but the cause is unknown.

## Steps
- [ ] Reproduce: peer trace logging (`STTRACE=connections,model`), a debug switch that turns the settle off, three restarts within 6 s through the on-link gate. Match the gate, peer and phone logs and name the cause.
- [ ] List every reason the app restarts the engine. For each, find whether Syncthing can apply the change live (listen addresses, relays, global discovery or allowed networks through the config API, a folder or device pause). List what truly needs a restart.
- [ ] Design one way to change session options: live reconfiguration first, restart only where unavoidable. Keep the guarantee that nothing passes on a disallowed network during the change.
- [ ] Implement it. Remove the settle if it is no longer needed.
- [ ] If the cause is in Syncthing, report it upstream with a minimal reproduction.

## Done
- Nothing yet.

## Next
Reproduce the stall and list the restart reasons.

Done when:
- the cause is named with evidence;
- restarts happen only where unavoidable;
- an e2e case with fast network and level changes shows no stall in repeated CI runs;
- network-level guarantees are kept, with tests.
