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
- Cause hypothesis from run 50937884734 (head f6ffda2, job "4096 B pages, run 1"), not yet confirmed with trace logs: Wi-Fi went off at 01:03:19.6, the phone restarted Syncthing at 01:03:20.7, 01:03:21.9 and 01:03:25.9 and connected at 01:03:22.2 and 01:03:26.2, yet nothing downloaded until 01:05:25. The peer logged "Abandoning old index handler in favour of new connection" at 01:03:23.5 and 01:03:27.5, the second naming the connection of the 01:03:21.9 session as old.
- Mechanism in the pinned Syncthing (v1.30.0-rc.1.0.20261020195438-d6d0181f7d46): the session that ran over Wi-Fi cannot send its close once the interface is gone, so the computer keeps a half-open connection. It stays the computer's primary (`promotedConnID`, lib/model/model.go promoteConnections), so each new connection from the phone gets only `ClusterConfig{Secondary: true}`, which the phone ignores (model.go ClusterConfig). Without a real cluster config the phone exchanges no index. This lasts until the dead connection closes: a 90 s ping (lib/protocol/protocol.go PingSendInterval) or the 300 s ReceiveTimeout. Once the computer holds 3 connections (defaultNumConnections, lib/config/deviceconfiguration.go), connectionCheckEarly in lib/connections/service.go rejects every new dial with errDeviceAlreadyConnected before Hello. Each fast restart adds a connection.
- Not yet checked: what the 1.5 s settle changes, since a single restart would also leave the dead Wi-Fi connection behind.
- Restart reasons in RestSyncEngine: the session key is the JSON of the network options (`sessionNetworkOptions`), combined with visible, offline, holds, appliedNetwork, held, the decision's session mode and `restart` (retryEngineStart, reconnectAfterRemoval). Any change stops and starts Syncthing (runSession, bridge Start/Stop).

## Next
- Confirm with STTRACE=connections,model on the peer, plus a debug switch that turns the settle off. Compare with the clean run 50947406254 (head f380bd1, artifact e2e-api36-pages4096-run1-1).
- Build the restart-reason table and check which options Syncthing applies live (CommitConfiguration of the connections service and the model), then write the design.

Done when:
- the cause is named with evidence;
- restarts happen only where unavoidable;
- an e2e case with fast network and level changes shows no stall in repeated CI runs;
- network-level guarantees are kept, with tests.
