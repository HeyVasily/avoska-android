---
title: Choose the sync protocol
assignee: together
depends_on: []
touches:
  - docs/decisions.md
---

## Goal
The user and the agent have agreed which protocol and architecture the app uses to get files from the computer, and the decision is in `docs/decisions.md`. Milestone 2 of `end-to-end-prototype` (downloads) is planned on top of it.

## Steps
- [x] The user confirms the use case and the criteria below.
- [ ] The user answers the open questions below.
- [x] Two or three candidates are left. If the published evidence does not decide between them, a spike of 1–3 days each compares them on the same data and the same Android jobs.
- [x] The decision and its reasons are in `docs/decisions.md`. The `Next` of `end-to-end-prototype` is rewritten for it.

## Done

### Use case
- Typical library: about 20 GB in total, files up to 2 GB. Some folders hold about a thousand very small files.
- Folders on the computer can be renamed or moved. That must not cause hours of resyncing or downloading files the phone already has.
- The phone must be able to sync while the computer is off. For each folder the user chooses: a copy is kept on an always-on server, or the server only forwards connections and the computer must be online.
- Sync does not have to be instant. Downloads run in Android jobs; nothing runs in the background permanently.
- Works on the home LAN and over the internet, with the computer behind home NAT and the phone on mobile data.
- The computer side targets Linux first; a desktop GUI for Windows and macOS can wait.
- One-way: computer to phone. All dependencies must be free software (F-Droid).
- A server with a public IP address and unmetered traffic is available. It can host a relay, a tunnel endpoint, or our own Syncthing relay and discovery servers (`strelaysrv`, `stdiscosrv`), so no third party has to see device IDs and addresses.

### Criteria
- Cheaply learning what changed in the whole tree, without downloading.
- Fetching one file, resuming after a dropped connection or a stopped job, and integrity checking.
- Detecting renames and moves, so local copies are reused instead of downloaded again.
- Internet reachability without the user configuring the router, and who sees which metadata.
- Battery and Android fit: short jobs, no permanent service, traffic bound to the job's network.
- What the user installs on the computer, and what we would build and operate ourselves.

### Current state
- The app embeds unmodified Syncthing and selects files with an ignore whitelist. Downloads are held back by the `minDiskFree` gate (`docs/research/sync-download-gate.md`).
- Both the gate and the whitelist turn out to be avoidable with Syncthing too (option A). Milestone 2 as planned around the gate is outdated whichever option wins.

### Options
**A. Stay on Syncthing; the app downloads blocks itself.**
- The ignore file is `*` permanently: the phone still receives the full index but never pulls.
- The app fetches the blocks of the selected files through `Internals.DownloadBlock()` and stores them outside the synced folder. The pinned Syncthing version has this method, and also `GlobalTree` and `BlockAvailability`. The iOS client Synctrain works this way ([puller.go](https://github.com/pixelspark/sushitrain/blob/main/SushitrainCore/src/puller.go)).
- Computer: stock Syncthing. Pairing, discovery, NAT traversal and relays already exist.
- Renames: the index carries block hashes, so a moved file can be matched and reused locally.
- Costs:
  - The full Go engine stays in the APK.
  - `Internals` has no API stability promise.
  - Go sockets are not bound to the job's network without a patch to Syncthing's dialers.
  - Discovery and relays send the device ID and IP address to third-party servers.

**B. A ready-made server on the computer; the app is a WebDAV client.**
- `rclone serve webdav` serves existing folders and is the simplest; Nextcloud is the richer option, with an indexed tree and hierarchical ETags.
- Plain HTTP on Android: range resume and binding to the job's network are straightforward.
- We write no desktop software.
- Costs:
  - rclone has no change feed, so the app recrawls the tree.
  - Renames look like delete plus add, and rclone's default ETag is modification time plus size.
  - Internet access is not solved: port forwarding, a VPN or a tunnel is needed.
  - rclone is a command-line program, which is hard for non-technical users.

**C. Our own small companion on the computer (Go) plus HTTPS.**
- The companion offers a paged tree, a durable change cursor, stable file IDs for renames, range downloads with strong ETags, and QR pairing.
- For the internet, the companion opens an outbound tunnel (for example frp) to a relay we operate. TLS stays end to end.
- Best fit for the criteria.
- Costs:
  - We build, sign and ship desktop software for Windows, macOS and Linux.
  - We operate the relay and pay for relayed traffic.

**D. iroh: blobs for content, docs for the catalogue.**
- Content-addressed, so a rename costs nothing. Verified byte ranges and resume.
- NAT traversal with relay fallback; about 90 % of connections end up direct.
- Costs:
  - A computer-side publisher of our own is still needed.
  - A native Rust library goes into the APK.
  - `iroh-blobs` itself warns about production readiness.
  - Binding to the job's network is unverified.

**Set aside:**
- Resilio is proprietary.
- SMB is for the LAN only, and public port 445 is unsafe.
- SFTP needs expert setup.
- Seafile imports files into its own storage.
- Jellyfin is a media library rather than a file tree; it could be an optional adapter later.
- ownCloud Infinite Scale and Hyperdrive are heavy for this use case.

### Syncing while the computer is off
- Option A: the server runs one more Syncthing peer. "Keep a copy on the server" means sharing that folder with the server device. Syncthing can fetch a block from any peer that has it (`BlockAvailability`). As an untrusted device, the server stores only encrypted data and cannot read names or content; to verify that block downloads from such a peer work.
- Option B: the computer would have to copy the folders to the server, for example with `rclone sync`, and the phone reads from the server when the computer is offline. That is two mechanisms instead of one.
- Option C: the companion uploads the marked folders to storage on the server, and the server serves them over HTTP. That means building our own small cloud: storage, quotas, encryption.
- Option D: iroh blobs can be replicated to the server, but the catalogue and the replication policy are ours to build.

### Is our own desktop program needed?
- The public server never sees folders or files in any option. It only forwards encrypted connections, so it needs no folder protocol. The computer serves the phone itself.
- With stock Syncthing (option A), the user already has a GUI for adding folders and sharing them with the phone: the web GUI, or tray wrappers such as Syncthing Tray. The phone can accept new shared folders through `PendingFolders`.
- With the use case above, the phone's full index is small, so that drawback of option A mostly disappears.
- Our own program (option C) would add:
  - a plain HTTP client on the phone, with exact network binding;
  - pairing designed for this app;
  - no dependency on Syncthing internals.
- Its cost: a desktop GUI app for Windows, macOS and Linux with tray, autostart, installer, signing and updates, plus a file watcher, a catalogue, pairing and the security of a reachable endpoint.
- Option A needs no desktop program of ours. Option C is worth it only if a spike shows that option A fails on network binding, battery, APK size or reliability, or that setting up stock Syncthing is too hard for users.

### Spike result for option A
Details: `docs/research/syncthing-block-download-spike.md`; the spike code is on the branch `spike-syncthing-block-download`. Unmodified Syncthing at the pin; host tests on loopback and Android tests on the API 35 x86_64 emulator.
- Browsing with `*` ignored works; the phone folder holds only `.stignore`.
- Block downloads outside the folder work with hash checks: a 2 GiB file in about 7 s on loopback; 1000 tiny files in 0.6–1.9 s.
- Renames: matching on `BlocksHash` and size moved 1001 local files with 0 block requests. Matching must wait for the full index.
- Resume after kill keeps verified blocks and fetches only the missing ones.
- The computer off, the server on: works with a trusted server, and with an untrusted (encrypted) server when the phone has the folder password.
- List refresh at 19.5 GiB / 10,110 files:
  - cold, 6.8 MiB received and 3.6 s CPU;
  - warm with no change, 0.2 KiB and under 0.1 s CPU;
  - the phone database is 13 MiB.
- Own `strelaysrv` and `stdiscosrv` work. An empty listen-address list loads as `default` and includes the public relay pool, so the current bridge still contacts `relays.syncthing.net`.
- Network binding works without patching Syncthing: about 60 lines in the bridge bind every Go socket with `android_setsocknetwork`. It relies on a Go standard-library internal; the fallback is patching about 8 call sites in Syncthing.
- Engine start is 18–218 ms; stop takes about 1 s. `libgojni.so` adds about 10 MB per ABI to the download.
- Not verified:
  - a device with two networks;
  - arm64 and 16 KB pages;
  - battery and throughput on a real phone and network.
- Productionizing is estimated at 2–3 weeks: a downloader in the bridge, a catalogue with rename handling, and password and server setup. The download gate and the ignore whitelist then go away.

### Published evidence
- **Battery.**
  - Nobody has measured a short "connect, exchange index, disconnect" session.
  - Syncthing-Fork left running cost 5–8 percentage points of battery a day. Running 5 minutes an hour cost about 1 point ([comparison](https://www.reddit.com/r/SBCGaming/comments/1kp2ic5/syncthing_battery_drain_comparison/)).
  - A cellular drain in Syncthing 2.0 local discovery was fixed in 2.0.14 ([#10504](https://github.com/syncthing/syncthing/pull/10504)).
  - A small HTTPS check on 4G costs about 1.6–2.7 J; batching checks saved about 39 %.
  - No evidence that QUIC-based stacks save battery.
  - Pixel 6 and newer expose power rails (ODPM, Power Profiler) for our own measurements.
- **Reachability.**
  - Tailscale and iroh report about 90 % of connections eventually direct.
  - One iroh-based media app relayed 9.3 % of its bytes.
  - There is no published split between mobile carriers with CGNAT and home routers.
- **Relay cost.**
  - Each relayed GB is about one GB of egress.
  - Hetzner Cloud includes 20 TB a month, then charges €1 per TB. Hosted iroh relays cost about $0.09 per GB.
  - A small deployment of our own is estimated at €10–30 a month.
  - Plex does not allow downloads through its relay.

### Decision
- Option A, recorded in `docs/decisions.md`. The phone refreshes the full file list without downloading content, and downloads only the files and folders the user selected.
- An own stack on iroh is the fallback, considered again only if option A does not work or proves inconvenient in practice. Evaluation: `docs/research/iroh-evaluation.md`.
- Binding sockets to the job's network is not required; the app starts and stops sync by the current network.
- Nothing goes through closed third-party code. Open third-party relays are acceptable; our own relay and discovery are used.

### Open questions for the user
1. Whose is the always-on server: only ours for our own use, a server every user runs (NAS, VPS, home server), or a hosted service where we store all users' files?
2. Must the server be unable to read the stored files (end-to-end encryption)?

## Next
Waits for the user's answers to the two open questions; they shape the server setup, not the protocol. Then the user accepts the task.
