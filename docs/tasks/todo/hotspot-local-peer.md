---
title: Sync with a computer on the phone's hotspot
priority: P1
assignee: agent
---

## Goal
When the phone shares its connection as a hotspot and the computer is connected to it, the computer counts as a local peer: the phone finds it on the hotspot network and downloads from it directly. Such transfers use no mobile data, so with the Wi-Fi sync network setting they run even when the phone's own default network is metered, as long as every connection of the transfer goes to a peer on a local network.

## Steps
- [ ] Find whether Syncthing on the phone discovers and connects to a client of the phone's hotspot, and how Android reports the networks meanwhile (default network, tethering interface, metered state). Record the result in `docs/decisions.md`.
- [ ] Sync networks: the Wi-Fi setting also allows a sync whose connections all go to peers on a local network (a Wi-Fi network or the phone's hotspot), while internet and relay connections stay blocked on a metered network. Update the Sync networks decision. Check: JVM tests of the rule; a host test that Syncthing reports a local connection as local.
- [ ] Data used counts hotspot transfers as local network.
