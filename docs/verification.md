# Verification

How the app is checked, from host-only tests to the installed app on an emulator. CI runs the repository and build checks, the instrumented tests, and the end-to-end test with a Syncthing peer. [CI](ci.md)

| Level | Command | What it covers |
|---|---|---|
| Host Go tests | `bash dev/test-engine.sh` | Bridge API, downloads, cancellation and recovery against real Syncthing peers ([engine/README.md](../engine/README.md)) |
| App build | `bash dev/build-app.sh` | Bridge AAR, debug and minified release APKs, lint, JVM unit tests, 16 KB checks |
| Emulator, instrumented tests | `bash dev/instrumented-tests.sh` | The installed app starts Syncthing through the bridge, the library runs from the APK; cold starts, the database after kills, Go crash traces, the watcher and a Sync job under device conditions; also in CI on 4 KB and 16 KB pages |
| Emulator, release bundle | `bash dev/bundle-smoke.sh` | The minified release bundle's APKs install, start Syncthing and keep its identity when installed again; in CI next to the instrumented tests |
| Emulator, real engine | `bash dev/e2e-emulator.sh [--screenshots]` | Installed app with Syncthing in-process, paired with a peer on the host, also in CI twice a day when `master` has changed, weekly and on demand |
| Emulator, resilience | `bash dev/resilience.sh [--seed N] [--rounds R]` | Seeded rounds of peer changes, app actions and faults during sync, each round checked against the invariants; in CI nightly when `master` has changed and on demand ([below](#resilience-suite)) |
| Emulator, demo screens | `bash dev/screenshots.sh` | Debug scenes on the demo engine ([screenshots](design/screenshots/README.md)) |

## Toolchain

- JDK 17, Android SDK with platform `android-37.2` and build-tools `37.0.0` (`ANDROID_HOME`).
- NDK r30, `30.0.16248370`, at `ANDROID_NDK_HOME`. The shared SDK may be read-only; install the NDK into a writable SDK root and point the variable at it, for example `sdkmanager --sdk_root=$HOME/.cache/avoska-sdk "ndk;30.0.16248370"` and `export ANDROID_NDK_HOME=$HOME/.cache/avoska-sdk/ndk/30.0.16248370`.
- Go 1.26.11, as specified in `engine/go.mod`. With an older `go` installed, `GOTOOLCHAIN=auto` fetches it.
- gomobile and gobind `v0.0.0-20261011034528-197770444867`, pinned by `tool` directives in `engine/go.mod` and built into `.build/bridge/bin/` by `dev/build-bridge.sh`.

## Host engine checks

The default suite checks pairing and browsing with `*` on the phone, that
index updates resume after unpausing a folder, and that repeated starts and
stops stay within resource and latency limits. Bridge tests check one-level
browsing, metadata, per-file and job progress, modification time and
byte-for-byte output for a 32 MiB file and 129 small files, including an empty
file. The synced folder stays empty during bridge downloads.

A cancelled transfer leaves a readable part and bitmap. A SIGKILL test uses the
real bridge in a child process, settles the interrupted batch, corrupts a
checkpointed block, and verifies that the next job fetches exactly the missing
or corrupt blocks. A separate late-kill test verifies that resume reads only
256 KiB from a part whose previous checkpoint covered 7 MiB. Other checks cover
a replacement part, a kernel `ENOSPC` from `/dev/full`, cancellation during a
request, fallback to another peer, and hash rejection.

Virtual-clock scheduler tests cover available files behind 200 offline files,
provider startup and reconnects, and replies that take up to 12 minutes.
They check that silent peers stay within their windows, that hedges preserve
slow reads, that healthy peers share work without duplicates, and that
received blocks become durable while another request hangs. The tests also
cover temporary index gaps, changing queue sizes, the distinction between
transport and content errors during reconnects, and outstanding reads across
job cancellation and restart. Disk and index tests cover parking and reopening
a part, directory sync order, and preserving a checkpoint after disk full.
A real peer supplies an indexed 255-byte basename under `footage.part` and
files whose names would collide with adjacent staging files. A separate real
index test checks composed and decomposed spellings of the same file. Real trusted
and receive-encrypted peers also serve files while the original computer
is stopped. With a wrong or missing folder password, the phone gets Syncthing's
Failure event with the exact text the app recognises and no
`ClusterConfigReceived` from that peer; the app's fix (the folder's device list
with the password, the device's trust unchanged) lets the download through.
Staging tests list and discard parts by folder and name with Syncthing stopped
or running, skip the part a running job writes, and remove parts no bitmap
names, including those whose bitmap lacks the file's name.

A network test observes discovery, relay pool and STUN requests at its plain
custom endpoints on loopback. It verifies there are no DNS lookups in that
fixture and disabled mode makes no requests to those services. Custom servers
replace the public defaults and can redirect requests. `ValidateNetwork`
applies Syncthing's run-time rules for discovery and relay addresses before a
start, and the three JSON strings the app's Discovery and relays screen writes
are checked as golden samples.
The stock public addresses are checked as configuration. The 20 GB index
scale case is opt-in. Run it with
`ENGINE_INDEX_SCALE=1 bash dev/test-engine.sh -test.run '^TestBridgeIndexScale$'`.
[Host setup and scale controls](../engine/README.md#running)

A host test publishes names with leading and trailing spaces, a newline, a tab,
a case-only pair, a directory ending in a space, and pattern characters
byte-for-byte. Bridge tests check `CheckDatabase` on a clean and a damaged
database, and that a panic from `PanicForTest` leaves its trace in the file
`SetCrashOutput` names.

## Transfer tests

JVM tests exercise catalogue persistence and journal recovery, selection migration, reconciliation, network capabilities, and the transfer state machine with fake hosts and virtual time. The instrumented UIDT test schedules a real job from a resumed activity and checks its notification. `dev/instrumented-tests.sh` also starts a Sync job, leaves the app in the background and kills the process: JobScheduler must keep the job and run it again in a new process; when it holds a ready job back, the script asks it to run the job at once. `SyncThenHomeTest` starts a Sync job and presses Home at once, five times; the job must keep running while its transfer checks for devices. Tests that schedule the job first wait until every pending broadcast is delivered (`am wait-for-broadcast-barrier`): the force-stop that starts an instrumentation sends ACTION_PACKAGE_RESTARTED, and on API 34 that broadcast once arrived 2.5 s late and made JobScheduler cancel the newly scheduled job (STOP_REASON_USER, "app force stopped"). A rerun counts once the state probe of the new process shows the job's transfer running. In that process, without instrumentation, the job keeps running after the app's task is removed from Recents, in Doze and with Battery Saver on: under each condition the same process keeps the active job and its running notification, and the device still reports the condition, at every poll until the state probe of that process shows ten more checks of its device past the first count it showed. Denying notifications ends the process; the job runs again the same way, and its transfer keeps checking. With restricted battery use the system stops the running job while its process stays alive (a new job stop in the state probe with stop reason background restriction or app standby; the emulators report background restriction), JobScheduler drops it, and one notification snapshot shows "Sync stopped" and no running notification. The host suite checks batched index arrival and tombstones, pinned download identity, allocated stage bytes, and atomic replacement.

## The bridge build

Gradle's `buildBridge` task (a dependency of every app build) runs `dev/build-bridge.sh`, which runs `gomobile bind` on `engine/bridge` for `android/arm64` and `android/amd64` with `-tags noassets`, `-checklinkname=0` and explicit 16 KB page-size linker flags, into `.build/bridge/bridge.aar` (gitignored, never committed). The task is up to date while the script, `engine/go.mod`, `engine/go.sum` and `engine/bridge/` are unchanged; a fresh build takes about 2 minutes, a rebuild about 15 s.

16 KB checks, all failing the build:

- `dev/build-bridge.sh`: every `LOAD` segment of both `libgojni.so` is aligned to at least 16 KiB (`llvm-readelf -l`).
- `dev/build-app.sh`, for the debug and the release APK: `zipalign -c -P 16 4`, every `lib/*.so` stored uncompressed (`useLegacyPackaging = false`), and the same ELF check on the libraries inside the APK.

## Emulator check with a peer

`dev/e2e-emulator.sh` builds the debug APK and the harness test binary, then starts a peer on the host: stock Syncthing from the pinned module (the binary's helper mode, as in the host tests), with discovery, relays and NAT off, sharing a folder with two 64 MiB videos, smaller files, a `Series/` subdirectory and a `Sizes/` folder of files around page and block boundaries, including the names `a [b] {c} #d !e.txt` and a non-ASCII name.

By default the script leases an emulator from `android-broker`. CI uses `E2E_CONNECTED=1 bash dev/e2e-emulator.sh` with an already connected x86_64 emulator. You can run that command locally and set `ANDROID_SERIAL` if several devices are connected. The test replaces any existing debug app install on the selected emulator. In connected mode the peer relay listens on host loopback and the emulator dials `10.0.2.2`. Set `E2E_HOST_IP` to use a different host address that the emulator can reach. [CI schedule and artifacts](ci.md#emulator)

The script checks, in order:

1. The installed app starts Syncthing in its own process (the state probe shows it running; a `base.apk` mapping in `/proc/<pid>/maps` whose offset lies inside `libgojni.so`'s bytes in the APK, since the library is mapped from the APK without extraction).
2. The peer adds the phone's device ID (from the phone's REST API) and shares the folder with it. The phone adds the peer through the app's Add a device screen: the ID is typed in chunks of 8 characters and each chunk checked in the field (the emulator's `input text` drops characters under load), and Enter, the field's Done action, adds it.
3. The phone gets a static address for the peer through its REST API, called with `adb shell` and the key from the debug app's config (`run-as`). In broker mode the peer relay listens on the host's IP address because the broker's adb server runs in another network namespace.
4. The folder offer appears on the Connect a folder screen and is accepted in the app.
5. Files lists the peer names, sizes and subdirectory content.
6. Nothing is downloaded: the folder is receive-only and ignores `*`. The phone's database has 0 local bytes and needs nothing. Only `.stignore` is on disk, and the peer sees the phone at 100%. Selecting a file stores the intent in `files/selection.json`.
7. Sync publishes the selected file under `files/library`. The app copy and the peer copy have the same SHA-256, and the state probe shows the job finished with exactly that one publication.
8. Home during a gated transfer leaves the UIDT job active in JobScheduler. Android's notification service reports the progress notification, and the job publishes the file byte-for-byte in the background; then the background session stops.
9. After some blocks are staged, the peer pauses the phone to hold the notification steady while the test taps Stop. This ends the background session and leaves a part file. Sync resumes with the durable blocks.
10. Disabling Wi-Fi pauses the unmetered transfer. The bar shows the current network reason, and the notification records the reason at the pause. Turning Wi-Fi back on gives a new peer connection, one the peer set up after the drop (its `startedAt`), and enables Resume and leaves the transfer paused until it is pressed. The resumed copy matches the peer and the engine reports reused blocks.
11. Forcing a system stop of an active UIDT job shows the failure in the bar and notification.
12. Editing a selected file on the peer triggers WorkManager. Renaming it moves the local copy without a transfer and preserves selection. Deleting it from the peer keeps the local copy until the browsing session ends.
13. Deselecting a folder while its Sync stages a part removes the part and ends the job successfully. On-device files ask first; afterwards no regular file is left under `files/library`, the catalogue is empty and `selection.json` has no pending removal. Screenshots `deselect-confirm` and `deselect-done`.
14. Files of 4095, 4096, 4097, 16383, 16384, 16385 and 131073 bytes in `Sizes/` (around 4 KiB pages, 16 KiB pages and the 128 KiB block) arrive in one Sync with the peer's SHA-256; the state probe shows that Sync job start, end and finish with every file. Deselecting `Sizes/` removes them.
15. Home without a transfer: Syncthing stops within 5 s (device clock, read just before Home, to the probe's stop time; the open `/rest/events` long-poll is cancelled, not waited out), its REST API closes, the peer sees the phone disconnect. Opening the app starts it again and reconnects.
16. Discovery and relays set to Off: Syncthing restarts once, its options have global discovery, relays and STUN off, and the peer at its static address connects again.
17. Offline mode in Settings: Syncthing stops within 5 s and stays stopped; Files says "Offline mode". After `am force-stop` and a cold start, the stored setting keeps Syncthing stopped.
18. No crash in the crash buffer: the crash buffer, read whole after the checks, has no entry of the app after the marker the script wrote into it when the device phase began; the same after the VLC stage. A buffer without the marker was cleared or rotated, and the check fails (`dev/crash-coverage.py`).
19. With `E2E_VLC_APK` (CI fetches the newest F-Droid VLC with `dev/fetch-vlc.sh`): the peer also shares a generated colour clip (`dev/e2e-clip.py`, one palette colour per 10 seconds) and its subtitles. Tapping the clip downloads it and opens it in VLC through `content://app.avoska.files/`; VLC's first-run tips are dismissed, and a UI dump is saved if they are not recognised. The screen colour shows playback, and fast forward must move it at least two colours on. Back returns to the app. Whether VLC shows the subtitles from the intent's `ClipData`, or from VLC's `subtitles_location` extra (a debug-only marker file adds it), is logged as an observation, not a check. Screenshots `vlc-playing`, `vlc-after-seek`, `vlc-subtitles-clipdata` and `vlc-subtitles-extra`.

The peer relay gives in-flight stages a finite allowance of peer-to-phone bytes.
The initial allowance is 4 MiB, enough to stage a durable batch and smaller than
any gated fixture. The Wi-Fi step starts its new job with the allowance closed.
The peer pauses the phone before the device action and confirms disconnection.
After the action reaches its state barrier, the relay and peer open again.
Outside those stages the peer transfers at full speed.

Device setup sets each setting and reads it back: animations off, the screen awake on any power source, the "Viewing full screen" note confirmed, the demo status bar allowed and night mode off; `hide_error_dialogs` is set where the image accepts it, and the log says so either way. A system "isn't responding" dialog that still shows, in a UI dump or in focus, is answered with Wait and the observation counts as unknown; the same dialog for the app fails the run. When the device phase ends, the script collects `logcat.txt` and saves the screen as `final.png` or `failure.png`.

### Rules for the script

`dev/lint-e2e.sh` enforces these rules in `dev/e2e-emulator.sh`; `dev/lint-e2e-baseline.txt` lists the remaining exceptions, and the list only shrinks.

- **Synchronise on conditions.** `wait_for` and `wait_until` ask an observer once a second until it holds, with a wall-clock timeout. `E2E_TIMEOUT_SCALE` multiplies every timeout. The wait primitive is the only place that sleeps.
- **Observers answer true, false or unknown.** An observer (tagged `#@observer`) returns 0, 1, or 2 and more when it could not observe, for example when adb failed. A wait retries unknown like false, and `not` negates true and false and keeps unknown. Each predicate of a wait or `refute` is a tagged observer, also after `not`.
- **Bound every call.** Each adb call has a wall-clock timeout (`ADB_TIMEOUT`, default 60 s) and each peer request one of 30 s; a call that times out reads as unknown, and a wait that times out reports its last observation.
- **Never wait on a log line.** logd's live readers can skip entries that its buffer keeps: one run on API 36 lost the app's startup line in the live stream while `logcat -d` still had it. Waits ask for state instead: the state probe, dumpsys, files (VLC's font cache is a file in its private data, read as root on the userdebug image). One host-side `adb logcat` stream of the main, system and crash buffers runs for the whole device phase into `logcat-stream.txt` as a diagnostic record only (`#@diagnostics`). A claim about the log reads the buffer whole after the fact (`#@after`, for `refute`, never a wait predicate), as the crash checks read `logcat -d -b crash` from a marker the script wrote into that buffer (`dev/crash-coverage.py`), so a cleared or rotated buffer fails instead of passing. Logs are named only in comments and in these two kinds of functions (lint rule `log-text`), and each of them starts with `log_source`: `wait_until` fails the run when a poll reached one, however the observer called it.
- **Conclude an absence only from a completed read.** `device_sh` (`dev/device-wait.sh`) runs a device command with a sentinel that carries its exit status; without the sentinel the read is unknown. An observer answers "gone" or "none" (a process, a task, a listener, a resumed activity) only from such a read, and compares a file by the digest the device computes, never by a stream over adb. `dev/test-device-wait.py` checks these observers against a stalled adb, `device offline`, exit 255, a missing sentinel and empty output.
- **Reconnect means a new connection.** After a phone restart or a network drop, the trigger starts on a new whole second (`second_mark`) and the wait asks the peer for a connection it set up at or after that second (`peer_connected_since`, by `startedAt`, which Syncthing reports in whole seconds), because the peer keeps a stale connection until it notices the drop.
- **Read adb and curl output whole** before `grep -q`, `grep -m1` or `head`, so an early exit cannot fail the pipeline with SIGPIPE.
- **Confirm commands.** Taps wait for their target on screen; the shade, Home, Wi-Fi, night mode and toggles are confirmed by the state they change.
- **Wait on exact app state.** The state probe below gives counters from the app's own events. A check takes a cursor (`probe_cursor`) before the stimulus and waits for the counters to move past it; `probe_expect` then checks the snapshot that wait returned.
- **Claim absence at a barrier.** `refute` fails when its observer or after-the-fact claim holds or cannot observe. A one-shot `refute` on an observer counts as a lint exception; the baseline is empty.

### State probe

The debug build has a read-only content provider, `app.avoska.probe.EngineProbeProvider`, guarded by `android.permission.DUMP`, which the shell holds. `dev/check-debug-probe.sh`, run by `dev/check-android.sh`, checks that the debug APK declares it and that the release App Bundle has no trace of it. The engine and the transfer job report events through the `EngineTrace` interface; the release build passes a no-op.

- `adb shell content read --uri content://app.avoska.e2e/state` answers one JSON snapshot.
- `.../await?after=<seq>&boot=<boot>&timeout=<ms>` blocks until `seq` passes `after` or the process has another `boot`, at most `timeout` ms (default 10 s, at most 60 s). It compares under the lock that advances `seq`, so no change is lost.

The snapshot:

- `boot`, a nonce of the process, and `seq`, advanced by every event;
- `session`: the inputs the engine last evaluated for its Syncthing session (`visible`, `offline`, `holds`), its `decisions`, and `startDecisions`, those that asked for a running session; each is reported before the engine acts on it;
- `engine`: `running`, `starts`, `stops` of Syncthing, `deviceId`, its device ID since the first start, and `stoppedAt`, the device's wall clock in ms at the last stop;
- `transfer`: `phase`, `kind`, `pause` and `failure` of the current transfer, and `checks`, how many times a running transfer checked its device connection (about once a second);
- `job`: `starts` and `stops` (`stopReason`) of the UIDT job, its `ends` and the last `result`;
- `downloads`: `published` and `removedAfterDeselect` counts, and the `last` published file with its `reused` and `fetched` blocks. The debug probe also reports its persisted download request journal's ID and names across app process restarts. Each publication goes to the diagnostic log as `Download published: <name>`;
- `reconcile`: folder `reads`, local copies `moves`, and per folder the `auto` files the next update fetches.

The provider adds `pid`, the answering process. Reading the probe starts the app's process when it is not running.

Every wait appends its description, timeout, elapsed time, polls and unknown answers to `waits.jsonl`. At the end, `waits-summary.txt` lists the waits that used most of their timeout; a wait above half of it is a margin to look at before it fails.

Results go to `.build/e2e/result.txt`, one `CHECK ok:` line per check. The logcat stream, the crash buffer at the crash checks (`crash.txt`), the waits, the peer log and raw screenshots stay in `.build/e2e/` until the next run. The script removes the peer's temporary data on exit. The transfer captures are written to `.build/screenshots/`. `--screenshots` also saves the `real-*` screenshots in [design/screenshots](design/screenshots/README.md).

The broker's API 36 image has 4 KB pages (`getconf PAGE_SIZE` is 4096). CI runs the instrumented and end-to-end tests on the API 36 `google_apis_ps16k` image, and after the end-to-end test `dev/page-size-compat.sh check` confirms the app ran without page size compatibility mode. [CI emulator jobs](ci.md#emulator)

## Resilience suite

`dev/resilience.sh` builds the debug APK and the peer binary of the end-to-end test, starts the same peer (one throttled folder, discovery, relays and NAT off) and runs `dev/resilience/run.py`, Python 3 with the standard library only. Like the end-to-end script it leases an emulator from `android-broker` (`E2E_API`, default 36) or, with `E2E_CONNECTED=1`, uses the connected one. Device setup sets the app's sync network to Any, so Sync runs on the network each image makes default. [CI](ci.md#resilience)

A run is one seed: `--seed N` fixes the plan of every round and the bytes of every file. Which file a step aimed at the file being downloaded hits depends on the staging the phone shows; `trace.jsonl` records it. The run prints its replay command with the API it ran on, `E2E_API=34 bash dev/resilience.sh --seed N --rounds R`. After pairing, it plays R rounds (default 3, at least 1). Each round:

1. **Kick-off:** first the anchor step: round 1 selects the smallest initial file, and each later round renames it once, a plain rename that the round's checkpoint checks with `reuse`; no other step of the run touches the anchor. Then the peer creates a large file, the app selects it and one other unselected file, and Sync starts. The burst begins once the probe shows the transfer `RUNNING` and staging holds a part with bytes.
2. **Burst:** 6 to 9 seeded steps:
   - **peer changes:** modify, rename or move, delete and create, half of them aimed at the file being downloaded (its part name in staging);
   - **app actions:** select, deselect, reselect, Sync, Stop and Resume; a refused select or deselect fails the run, a refused Sync or Resume is recorded. No select or deselect aims at a name a rename produced in the current round: the app's `followMove` keeps a moved name over an earlier deselect, and a select races the move, which [resilience-renames](tasks/todo/resilience-renames.md) covers;
   - **faults:** a process kill (`kill -9` of an observed process, in a new second, then the app is opened again), and Wi-Fi off, back on one to three steps later or at the heal.
3. **Heal:** Wi-Fi on, the app in front, and the peer connected, by a connection set up after the last kill or reopen.
4. **Converge:** once the phone has the peer's index up to its sequence (`remoteSequence` in the phone's `/rest/db/status`), Sync runs until a Sync job ends with `Finished(files=0)`; a paused transfer is stopped first.
5. **Checkpoint:** once the phone is quiet (the idle invariant holds) on a consistent snapshot (the probe's `seq` is the same before and after it is read), every invariant below holds on that snapshot; a violation fails the run at once. Then the expected selection settles (below).
6. **Session end:** Home; once the probe shows Syncthing stopped, the invariants hold again with nothing left of deleted files; then the app opens again and the peer gets a new connection.

The harness is the peer folder's only writer: the watcher and periodic rescans are off; each content is written outside the folder with unique bytes and mtime, renamed in, and followed by a scan. Its model of the folder lists every content ever installed at a path. It also keeps the expected selection apart from the app's, and stores no evidence about the phone:

- **Selected names:** the names the app must keep: it acknowledged a select, or a passed checkpoint showed the copy of a renamed name. A new file is not selected; a deselect, a peer delete and a rename remove the name.
- **Settled names:** selected names whose copy the last passed checkpoint confirmed and that no peer edit, deselect or delete has changed since. Just before a rename the phone must hold the copy of a settled name, also after a repeated select; a missing one fails the run (`complete`).
- **Plain rename:** a single rename of a settled name that nothing touched in the round gives the new name the copy and its selection (due) until the next checkpoint ([decision](decisions.md)). The copy is reused (`reuse`): the debug probe's journal, written before the native download call, contains no request for the fresh destination name. No copy is left at the old name at the checkpoint.
- **Races:** a rename of a name not settled or touched in the round (a select, a peer edit), a second rename in the round and a peer edit after the rename make the new name optional: absent and not kept, or present, kept and the right bytes. An unselected file renamed stays unselected.
- **Settling:** after a checkpoint where every invariant held, each optional name becomes selected when its copy is on the phone and unselected otherwise, and the selected names are settled.

The expected selection is True for a selected or due name, either for an optional one and False otherwise. Names never renamed, every explicit select and deselect, the bytes, staging, the catalogue, `selection.json`, idle and the session end stay exact. The host tests check this model against a small reference app that follows the app's rules with an index, a folder read and downloads that each run late: the reference app passes every random scenario, an app that never moves a copy passes the races and fails a plain rename, an app that downloads the new name again fails it, and an app that loses a settled copy, drops a moved selection after a peer edit, selects a name by itself or moves a copy without its selection fails.

Invariants (`dev/resilience/oracle.py`), read from the files (`adb shell run-as`), the peer's REST API and the probe:

- **peer-index:** the peer has indexed exactly the folder the harness wrote, each file with the size and mtime of its last content.
- **copies:** every file in `files/library/<folder>/` is byte for byte the peer's indexed version. While the browsing session runs, a file deleted on the peer may keep a copy that is one whole version; after the session it is gone.
- **complete:** every file of the expected selection, and every optional file the app keeps, is on the phone.
- **reuse:** each plain rename of the round moved the local copy: no download request for the new name, and no copy at the old name.
- **selection:** `selection.json` loads as `SelectionStore.load` reads it (an absent file is the empty selection; a file the app would replace by the empty selection fails: not an object, not version 3, a folder's rules, `manual` or `removing` that are not objects of rules or lists of paths), keeps exactly the expected selection, no other file is on the phone, and `selection.json` has no pending removal.
- **catalogue:** a present `catalogue.json` is a version 1 catalogue that `Catalogue` can load, every row has the fields it needs, rows exist only for this run's folder and match its files one to one with equal sizes, no row is a pending move, and no `.tmp` file is left.
- **staging:** no file under `files/library/.avoska-parts-*` (listed by name), but, while the session runs, the part of a file deleted or renamed on the peer, which the session's final reconciliation removes.
- **idle:** the transfer is `IDLE` without a failure, no engine hold, nothing left for the next update, no app job running or waiting to run in JobScheduler, and Syncthing runs during the session and is stopped after it.
- **crash:** no crash-buffer line of the app in the dumps at each checkpoint and at the end of the run.

The suite follows the [rules for the script](#rules-for-the-script): it waits on observed state with the same true, false or unknown answers, wall-clock timeouts and `E2E_TIMEOUT_SCALE`, and writes `waits.jsonl` and `waits-summary.txt`. The host tests in `dev/resilience/tests/`, run by `dev/check.sh`, check that only `waits.py` sleeps and starts processes, that every blocking call there has a timeout and that adb is called only through `device.py`. They also check that a seed gives the same scenario, that scenarios play on the model alone, the model's rules for renames and settling, the reference app above, that `run.py` changes the model only in its steps and after a passed checkpoint, that a peer REST call ends within one wall-clock deadline also when the answer keeps streaming, that each invariant fails on a broken fixture (`dev/resilience/tests/fixtures/bad-*.json`), that a failed read of the phone counts as unknown, and that a wait reports an answer after its deadline as a timeout. `python3 dev/resilience/run.py --check SNAPSHOT` checks a saved snapshot.

App actions go through the debug build's engine commands, `app.avoska.probe.EngineCommandProvider` (authority `app.avoska.e2e.command`): `adb shell content call --uri content://app.avoska.e2e.command --method <command> [--extra folder:s:<id> --extra path:s:<path>]`. The commands are `select`, `deselect`, `sync`, `stop`, `resume`, `syncNetwork` (`--extra network:s:ANY`), `addDevice` and `acceptFolder`; each calls the engine or settings method the screens call, on the main thread, and answers `ok` and `detail`. A provider's permission does not cover `call`, so the provider checks that the caller holds `android.permission.DUMP`. `dev/check-debug-probe.sh` checks that the release App Bundle has no trace of it.

The startup wait uses the debug state probe and pairing gets the phone's device ID from Syncthing's REST API. The suite sets the crash buffer to 1 MiB before launch. Each crash dump must cover from the last verified read on the same logd process. Rotation of already verified entries is allowed. The quiet wait pins the first quiet consistent snapshot, checks its known invariants immediately, and includes retries for outstanding evidence in the same budget. Saved checkpoints with incomplete evidence fail offline verification. The live logcat stream is a diagnostic artifact.

A run leaves in `.build/resilience/`: `result.txt` with a line per round and its times, `verdict.json`, `scenario.json`, `trace.jsonl` (each step with its resolved file and result), `waits.jsonl`, `waits-summary.txt`, `logcat-stream.txt`, `logcat.txt`, `crash.txt`, `peer.log` and `checkpoint-round<N>.json` snapshots. A failure names the seed, the round, the invariant and the replay command.
