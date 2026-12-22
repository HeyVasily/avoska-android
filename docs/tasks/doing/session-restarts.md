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
After an abrupt network loss the phone got no file list for minutes. The first explanation was a burst of engine restarts, so a 1.5 s settle merged them. Host tests show another cause: the computer's Syncthing keeps the dead connections of the lost network.

## Steps
- [x] Reproduce the stall and name the cause.
- [x] List every reason the app restarts the engine and what Syncthing applies live.
- [x] Design: shorten dead links, and one way to change session options.
- [ ] Decide on the design (see Next).
- [ ] Implement it. Remove the settle, which has no effect on the stall.
- [ ] Report the cause upstream with a minimal reproduction, once approved.

## Done
- Cause (`engine/dead_link_test.go`, `engine/dead_network_test.go`): nothing tells the computer that the phone's network went away. It holds the dead TCP connections for `ReceiveTimeout`, 300 to 450 s. With 3 dead ones it refuses every new connection; with fewer, a new one is only secondary and brings no cluster configuration. From Wi-Fi to mobile data the cluster configuration came after 7 min 22 s, with one restart and with none. Restarts on a live network recover in 8 s. Mobile data to Wi-Fi recovers in 2 s, as a better connection replaces the dead ones.
- The emulator shows the same with the settle in place and one restart (run 50994871970, both e2e jobs): for four minutes the computer held two dead connections and one new secondary one, and refused every other dial. The list came 7 to 8 s after the test gate closed the dead ones.
- The settle was never shown to help: the clean run 50947406254 also had a changed scenario whose gate closes the computer's dead connections.
- Syncthing applies all session options live (`engine/live_options_test.go`), but `AllowedNetworks` and a removed TCP listener leave open connections alone, and a connection waiting for its Hello passes a device pause. So a wider reach can be live and a narrower one needs a restart.
- A phone that ranks QUIC above TCP recovers in 43 to 49 s with a stock computer, since a dead QUIC link ends after 30 s.
- A computer answers a block request on a secondary connection, although Syncthing names it for no block.

## Next
- Decide: QUIC first in internet sessions (needs a speed and battery measurement on a phone), local-only sessions, when to do the live widening, and the upstream report.
- Then add an e2e case that loses Wi-Fi without the gate closing the computer's dead connections; `disconnect` and `refuse` hide this fault.

Done when:
- the cause is named with evidence;
- restarts happen only where unavoidable;
- an e2e case with fast network and level changes shows no stall in repeated CI runs;
- network-level guarantees are kept, with tests.
