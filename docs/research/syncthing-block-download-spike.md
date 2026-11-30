# Syncthing block download spike (option A)

Checks option A of the `choose-sync-protocol` task: the phone folder keeps `.stignore` = `*` for good, so Syncthing receives the index and never pulls, and the app downloads the selected files itself with `Internals.DownloadBlock()` into storage outside the synced folder. Everything below comes from automated tests; nothing was checked by hand. The spike code (the tests and `engine/bridge/netbind_android.go`) is on the branch `spike-syncthing-block-download`, not on `master`.

## Setup

- Syncthing v2.1.7 at the project pin (`engine/README.md`), Go 1.26.11, build tag `noassets`. Host: `linux/amd64`, 8 cores, ext4. Host timings are orders of magnitude, not phone numbers.
- Host tests: `engine/spike_test.go`, `engine/spike_scale_test.go`, `engine/spike_infra_test.go`. They extend the harness: the phone embeds Syncthing in the test process; the computer and the server are the same binary in helper mode (child processes); all on loopback in the namespace of `dev/test-engine.sh`. The tests run only with `ENGINE_SPIKE=1`, so the default suite and CI are unchanged.
- Command for all host items: `ENGINE_SPIKE=1 bash dev/test-engine.sh -test.run TestSpike`. Measurements are the `RESULT` lines in `.build/engine/test.log`. Numbers are ranges over the runs made for this report (two to four per item).
- The app-side downloader used by all items is `puller` in `spike_test.go` (about 150 lines). Per block it calls `BlockAvailability`, skips copies only in another device's temporary file, calls `DownloadBlock`, checks the SHA-256 against the index, and writes at the block's offset into `<dst>.part`; at the end it fsyncs, sets the modification time and renames. On a restart it re-hashes the blocks in the `.part` file and fetches only those that do not match. 8 blocks in flight for one file; for many small files, 16 files in parallel with one block each.
- Android: `NetworkBindingSpikeTest` (instrumented, opt-in with the instrumentation argument `spike=1`), on the broker's API 35 `google_apis` x86_64 emulator (one network: Wi-Fi, netId 100 or 101). Command: `INSTRUMENT_ARGS='-e spike 1 -e class app.avoska.NetworkBindingSpikeTest' E2E_API=35 bash dev/instrumented-tests.sh` (needs `ANDROID_NDK_HOME`); results are the `spike` lines in `.build/instrumented/logcat.txt`.

## 1. Browsing under `*` — works

- After the computer's index arrives, `GlobalTree(folder, "", -1, false)` returns the whole tree (1003 entries: 2 directories, a 2 GiB file and 1000 small files) and `GlobalFileInfo` returns the file with its full block list (1024 blocks of 2 MiB). The phone folder holds only `.stignore`, before and after all downloads, and the folder ends idle with nothing needed.
- Evidence: `TestSpikeBrowseAndDownload` (asserted: entry count, size, empty folder, folder synced).
- Unknown: browse cost on very deep trees; `GlobalTree` builds the whole subtree in memory, so the app should ask for one level at a time (`levels=0`) in large folders.

## 2. Downloading selected files — works

| Case | Blocks | Requests | Wall time | Notes |
|---|---|---|---|---|
| One 2 GiB random file | 1024 × 2 MiB | 1024 | 6.6–7.6 s (268–309 MiB/s) | 4.9–5.7 s CPU in the phone process (TLS, SHA-256, writes) |
| 1000 files of 200–1200 bytes | 1000 | 1000 | 0.6–1.9 s | 16 files in parallel; one request per file |

- Every block is verified against the index hash before it is written; the final 2 GiB file's SHA-256 equals the computer's, the small files are compared byte for byte (asserted). The computer scanned the 2 GiB file in 1.5–1.6 s.
- Disk: the source file on the computer plus the copy on the phone side (4 GiB in all); the test deletes the copy right after the check.
- Evidence: `TestSpikeBrowseAndDownload`; `ENGINE_SPIKE_BIG_MIB` changes the big file's size (default 2048).
- Unknown: throughput on a phone and over a real network (loopback here); memory with several large downloads (each block in flight is one buffer of up to 16 MiB for files over about 31 GiB, 2 MiB at 2 GiB); the request count for small files cannot drop below one per file.

## 3. Renamed or moved folders — local copies are reused, zero blocks downloaded

- The app keeps a catalogue: global name, local path, `BlocksHash` and size of the version it holds. After the computer renamed `album/` (1000 small files and a 20 MiB file) to `archive/2026/holiday/`, the phone had the new index in 0.5–0.65 s. Matching every catalogue entry whose name is now deleted to a new global file with the same `BlocksHash` and size moved all 1001 local files in 35–71 ms with 0 block requests (asserted, contents checked).
- The rename arrives as additions and deletions in several index batches. A first version of the test matched while the index was still arriving and moved only half the files; the rest still looked present. The app must reconcile only when it holds the peer's index up to the peer's current sequence (`/rest/db/completion?device=…`, field `sequence`), and must not delete local copies of names that disappeared before that.
- Evidence: `TestSpikeRenameReuse`.
- Unknown: a file renamed and changed at the same time (no `BlocksHash` match; reusing its unchanged blocks needs block-level matching in the downloader, not implemented); identical files are matched in name order, which is harmless because their content is equal.

## 4. Resume after a killed phone — works, from verified blocks only

- The phone ran as a child process and downloaded a 256 MiB file (1024 blocks of 256 KiB) with the computer's upload limited to 32 MiB/s; it was killed with SIGKILL once 104 MiB were on disk. The test then corrupted one block that was already correct, restarted the phone in process and resumed: 414–415 blocks verified and kept, 609–610 fetched with as many requests, final SHA-256 correct (asserted: kept blocks equal the blocks the test itself found intact minus the corrupted one, and requests equal the missing blocks). The resume took 6.5 s at the limited rate.
- Right after a restart, `BlockAvailability` is empty until the peer's cluster config has been processed, although the index is already in the database. The downloader has to wait or retry instead of failing.
- Cost: the resume re-reads and re-hashes the existing `.part` file (256 MiB here; up to the full size for a 2 GB file). A small verified-blocks bitmap saved after each fsync would avoid that.
- Evidence: `TestSpikeResumeAfterKill`; the download runs in the phone child process through `helperHook` (`harness_test.go`).

## 5. Computer off, server peer on — works, also with an untrusted server

- Three devices: computer, server and phone share the folder; the server first receives everything from the computer; the computer is stopped; then a fresh phone starts and talks only to the server. It gets the full index from the server and downloads a 48 MiB file and a small file entirely from it (385 requests, about 0.1 s, all to the server; asserted: contents equal, phone not connected to the computer).
- (a) Trusted server (receive-only folder with plain files): works.
- (b) Untrusted server (receive-encrypted folder, with the folder password set for the server on the computer): works with no extra app code. The phone also lists the server as untrusted with the same folder password. Syncthing's encrypted connection wrapper then decrypts the server's index (the phone sees plain names, sizes and block hashes) and turns each `DownloadBlock` into an encrypted request and decrypts the answer (`lib/protocol/encryption.go`, `encryptedConnection.Request`). `BlockAvailability` lists the server like any other device.
- What decryption needs: the phone must know the folder password, so pairing or setup has to deliver it to the phone. Without it the folder cannot be shared with the server from the phone at all. Not tested: a phone without the untrusted flag set on the server device; a wrong password.
- Evidence: `TestSpikeServerPeer/trusted`, `TestSpikeServerPeer/untrusted`.

## 6. Cost of a list refresh at about 20 GB / 10,000 files

Library: 200 sparse files of 100 MiB with 16 distinct bytes in every 128 KiB block (so every block hash and every block list is unique and compression cannot shrink them), plus 9,800 random 1 KiB files: 19.5 GiB, 10,110 items, about 170,000 blocks. Computer scan: 7.5–8.4 s. The phone starts with an empty database. CPU is the phone's process (the computer runs separately); bytes are the phone's connection counters.

| Session | Connected | Index received | Exchange over | CPU | Received | Sent | Phone database |
|---|---|---|---|---|---|---|---|
| Cold, first index | 10–37 ms | 4.7–6.8 s | 21.8–23.9 s | 3.6 s | 6.8 MiB | 153 KiB | 12.9–13.0 MiB |
| Warm, no change | 61–63 ms | 67–69 ms | 1.1 s | 83–98 ms | 0.2 KiB | 0.2 KiB | 12.9–13.0 MiB |
| Warm, 20 files changed, 5 added, one 100 MiB file appended to | 58–87 ms | 1.1–1.2 s | 2.4–3.1 s | 239–273 ms | 34.5 KiB | 1.4–1.5 KiB | 13.0 MiB |

- "Exchange over" means the phone is idle with nothing needed and the computer holds the phone's index. Most of the cold time after the index arrived is the phone writing an ignored row for each of the 10,110 items under `*` and sending them to the computer.
- The wire size is dominated by block hashes: about 40 bytes per block. A library of large video files has fewer, larger blocks (2 MiB at 2 GiB), so 20 GB of video costs much less than this synthetic case.
- Sequence numbers in the v2 database are shared by all devices of a folder: the computer's local sequence jumped by about 10,000 after it stored the phone's ignored rows, although only 26 of its own files changed. The app must compare sequences, not count with them.
- Evidence: `TestSpikeListRefreshCost`; `ENGINE_SPIKE_LIST_BIG` and `ENGINE_SPIKE_LIST_SMALL` change the file counts.
- Unknown: the same on a phone (database writes on flash, CPU), and the battery cost of a session.

## 7. Own relay and discovery servers — works, no default server configured or used

- `strelaysrv` and `stdiscosrv` are built from the pinned module with the module's own `go.sum` (`dev/test-engine.sh` does this when `ENGINE_SPIKE=1`). The relay runs with `-pools=` (joins no public pool) and no status server; the discovery server with a key pair the test generates, so both device IDs are known in advance.
- The computer listens only on `relay://<relay>/?id=…` and announces to our discovery server only; the phone has `dynamic` as the computer's address, our discovery server as its only global discovery server, and no public listener. The phone found the relay address through discovery, connected (type `relay-client`, 62 ms; 10 s in one earlier run with a different phone listener setup, not investigated), and downloaded a 24 MiB file through the relay in about 0.1 s (192 requests).
- No default endpoint: `/rest/system/status` of both devices lists only our relay, our discovery server and the phone's loopback listener (asserted), the relay log never mentions `syncthing.net`, and the namespace has no route beyond loopback.
- Two traps:
  - `stdiscosrv` drops loopback addresses from announcements, so the relay listens on a TEST-NET address added to the namespace's loopback interface.
  - An empty listen-address list is saved as nothing and loads as `default`, which includes `dynamic+https://relays.syncthing.net/endpoint`; the first run of this test showed the phone trying it. The app has to force its own listen addresses, discovery servers and STUN servers on every start. Today's bridge does not, and its tests log attempts to reach `relays.syncthing.net`.
- Evidence: `TestSpikeOwnRelayAndDiscovery`.
- Unknown: relay throughput and stability over the internet; NAT traversal (QUIC, STUN) without public STUN servers; the operating cost.

## 8. Binding Syncthing's sockets to an Android Network — works, no Syncthing patch

- Mechanism (`engine/bridge/netbind_android.go`, about 60 lines without the spike's `SpikeDial`): Go's `net` package creates every socket through the package variable `net.socketFunc`. The bridge replaces it through `go:linkname`, which the bridge build already allows with `-checklinkname=0`. The replacement calls `android_setsocknetwork(handle, fd)` (NDK, `libandroid`) on every new AF_INET/AF_INET6 socket, before it binds or connects. `Bridge.bindNetwork(handle)` sets the handle (0 removes it) and also calls `android_setprocnetwork`, which DNS uses: on Android Go always resolves through cgo, that is bionic's `getaddrinfo` (Go's `net/conf.go`). That covers TCP dials (Syncthing's `lib/dialer`, used for BEP, relays, discovery and HTTPS), QUIC/UDP sockets and listeners, and anything else in the process that uses Go's `net`.
- Measured on the emulator (asserted):
  - Unbound: a TCP connection made with Syncthing's `dialer.DialContext` has mark `0x0`.
  - Bound to the Wi-Fi network: TCP, connected UDP and an unconnected UDP listener (as for QUIC) all carry mark `0x10064` (netId 100, explicitly selected), the netId of that network.
  - Bound to a network that does not exist: every new socket fails ("socket: machine is not on the network", ENONET), TCP and UDP alike. Removing the binding makes connections succeed again.
  - `ConnectivityManager.bindProcessToNetwork` alone does not bind Go sockets: mark `0x0`, because bionic marks only sockets created through libc and Go uses raw system calls.
  - Syncthing started while bound still serves its REST API on 127.0.0.1 to the app (HTTP 200).
- Patching Syncthing instead would touch about eight socket-creation sites (`lib/dialer` twice, `lib/connections` QUIC dial and listen, TCP listen, `lib/beacon`, `lib/upnp`, `lib/pmp`).
- Risks: `net.socketFunc` is an unexported test hook of the Go standard library (unchanged since 2015, but without a compatibility promise), so a Go upgrade can break the build or silently skip the hook; a build-time check or a host test of the symbol is needed. Sockets opened before `bindNetwork` keep their network, so the job binds before it starts Syncthing.
- Unknown: a device with two networks (the emulator has only Wi-Fi), so switching between real networks and losing the bound network mid-transfer were not observed; DNS binding is from source, not measured (the emulator has no external DNS); arm64 devices and 16 KB pages (only x86_64 with 4 KB pages was run); whether listeners bound to one network still accept LAN connections arriving on another.

## 9. Engine start time and APK size

- Start on the API 35 emulator (`engineStartTime`, three runs): loading `libgojni.so` on the first bridge call 72–134 ms; `Bridge.start` until the REST API answers 97–218 ms with a fresh home (keys and config created) and 18–70 ms with an existing home. `Bridge.stop` took about 1.0 s every time, also with no peer (once 2.5 s).
- APK contribution of the bridge (release build, `libgojni.so` stored uncompressed and 16 KB-aligned):

| ABI | In the APK and installed | Deflated (download estimate) |
|---|---|---|
| arm64-v8a | 27.9 MB | 9.8 MB |
| x86_64 | 30.0 MB | 10.8 MB |

- The release APK with both ABIs is 60.9 MB, of which 3.0 MB is not native code. With per-ABI splits from the App Bundle a device gets one library.
- Unknown: start time on real phones; how much of the library is Syncthing code the app would no longer need under option A (GUI API, puller); the size of the network-binding code (not separable, a few kilobytes at most).

## Verdict

Option A holds. Every question of the spike passed on stock Syncthing at the pin: browsing without pulling, verified block downloads of a 2 GiB file and of 1000 small files, renames reused locally with no download, resume after a kill from verified blocks, downloads from a server peer while the computer is off, including an untrusted server holding only encrypted data, a cheap warm refresh at 20 GB, our own relay and discovery with no default server, and per-network binding of all of Syncthing's sockets without patching Syncthing.

No blocker was found. Risks to carry:

- `Internals` (`DownloadBlock`, `BlockAvailability`, `GlobalFileInfo`, `GlobalTree`, `AllGlobalFiles`) has no stability promise. Each Syncthing upgrade needs these spike tests re-run.
- The network binding depends on a Go standard library internal (`net.socketFunc`). The fallback is a patch of about eight call sites in Syncthing.
- The bridge must force its own listen, discovery and STUN addresses, because defaults reach `syncthing.net`.
- An untrusted server needs the folder password on the phone.
- Rename handling must wait for the peer's full index before treating missing names as deleted.
- Not measured on a phone: throughput, battery, database cost, start time on real hardware, two-network switching.

Work to productionize it:

- **Go, in the bridge:** a downloader with progress and cancellation, peer choice and retry, a persisted verified-block bitmap, and block reuse from local files for changed files. Strings-only bridge calls for the tree, file info and download. Network binding only if it turns out to be needed (see `docs/decisions.md`). Forced own infrastructure settings.
- **Kotlin:** the catalogue of downloaded files (version and `BlocksHash`), and rename and move reconciliation after the index has caught up. Handling of deletes and updates. Jobs that start and stop sync by the current network.
- **Setup and server:** delivery of the folder password and the server device to the phone, and a deployment for `strelaysrv` and `stdiscosrv`.
- **Removal**: the download gate and the ignore whitelist become unnecessary, which removes the `minDiskFree` handling from the bridge and the app.
