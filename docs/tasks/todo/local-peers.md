---
title: Download directly from a computer on a local network
priority: P0
assignee: agent
---

## Goal
When the computer that holds the files is on the same local network as the phone, including the phone's own hotspot, the phone finds it there and downloads from it directly, not through the internet or a relay, and keeps preferring that path while it is available. Such transfers use no mobile data, so with the Wi-Fi sync network setting they run even when the phone's default network is metered, as long as every connection of the transfer goes to a peer on a local network.

## Steps
- [x] Find what Syncthing already does: whether a peer reachable both locally and through a relay connects directly, whether an existing relay or internet connection moves to the local address once it appears, and whether the phone discovers and connects to a client of its own hotspot. Record how Android reports the networks meanwhile (default network, tethering interface, metered state) and the results in `docs/decisions.md`. Check: a host test with two Syncthing instances on one network and a relay available.
- [x] Where Syncthing does not do it by itself on Android, make the app do it, for example local discovery broadcasts while syncing and Syncthing's connection priorities. Check: an emulator end-to-end run where the computer is on the local network shows a direct connection, never a relay.
- [x] Sync networks: the Wi-Fi setting also allows a sync whose connections all go to peers on a local network (a Wi-Fi network or the phone's hotspot), while internet and relay connections stay blocked on a metered network. Update the Sync networks decision. Check: JVM tests of the rule; a host test that Syncthing reports a local connection as local.
- [x] Data used counts these transfers as local network.
- [ ] The Emulator workflow passes on the final head.

## Done
- Findings: the Local peers entry in `docs/decisions.md`; host tests in `engine/local_peers_test.go`.
- On a metered network allowed by a local device, Sync runs in a local-only Syncthing session (`localOnly` network option, `engine/bridge/localnet.go`): relays, global discovery, STUN and NAT off, TCP listeners only, `allowedNetworks` on every device. Downloads use only devices configured when the session started. The run keeps its session, bound to the default network and its links (`SessionHolds.kt`, `transferGate` in `NetworkSettings.kt`). Network switches and device changes are best effort.
- Host tests with a real relay: a local-only session never uses it, a download waits until the direct link returns, an excluded subnet stays unconnected when the phone dials or listens, a computer that reaches the phone only over QUIC connects only in a normal session. Session restart under a second on the host.
- A refused stricter Sync job is cancelled and the Sync stays paused; Sync, Download now and update jobs hold a multicast lock released at stop.
- The emulator run finds the peer by one local announcement, checks the direct local connection, the multicast lock and that no connection since pairing used the relay.

## Next
Run the Emulator workflow on the pushed head. A real hotspot cannot be emulated: the hotspot path and the reconnection time after a session restart on a device are verified from source and host tests only.
