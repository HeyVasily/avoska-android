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

## Further computers

The pairing view-model tests cover offers from the newly added computer, adding and ignoring
incoming requests, filling the device ID from discovery and enabling or dismissing the
introducer offer. REST parser tests cover pending devices, the discovery cache and the
introducer fields. The host tests verify an incoming dial and its pending-device event,
a local announcement in the discovery cache and a device received through an introducer.
`OpenRequestsTest`, `RequestNoticeTest`, `EngineRunTest` and `RequestNotificationsTest` cover the
notification of requests: what is open at the end of a run, each request told about once also after
the process ends, one notification for several, and none on screen. The Emulator check shares a
folder while Avoska is closed and looks for the notification. `TestUserNameForAComputerSurvivesReconnectAndRestart`
checks the user's name of a computer against a real Syncthing peer.
The `setup-offers` and `add-device` scenes show offers that are asked and nearby computers.

`DeviceIdsTest` checks checksums, ASCII validation and line-bounded clipboard extraction.
`SetupModelTest` covers what a Paste adds and skips, the scanner's repeated codes, the state of each
computer and folder, which offers are accepted without a question, and when a computer leaves the
setup. `SetupViewModelTest` covers failed saves, Undo, the accept loop, every folder of a computer that
comes while the user is in Files, and two computers that are off when only the second comes back. `ApprovalWatchTest` and the
host tests in `engine/device_approval_test.go` cover "Found. Waiting for approval" against a real
Syncthing peer. `ComputersScreenTest` drives the screen, including Paste from an empty clipboard and a
non-text clip, and `QrScannerCameraTest` reads a code from the camera while the scanner stays open.
`DeviceIdScreenTest` checks the instruction and ID in the share chooser's outgoing intent.

## Long labels

`LongLabelsTest` uses a 360 dp layout and English samples as long as German and Russian
labels. It checks where the paused Sync bar places its actions, where a long Settings
row places its value, and that the On device label fits its tab. It also checks inline
and stacked actions in offline and offer banners at 360 dp and 280 dp.

## Toolchain

- JDK 17, Android SDK with platform `android-37.2` and build-tools `37.0.0` (`ANDROID_HOME`).
- NDK r30, `30.0.16248370`, at `ANDROID_NDK_HOME`. The shared SDK may be read-only; install the NDK into a writable SDK root and point the variable at it, for example `sdkmanager --sdk_root=$HOME/.cache/avoska-sdk "ndk;30.0.16248370"` and `export ANDROID_NDK_HOME=$HOME/.cache/avoska-sdk/ndk/30.0.16248370`.
- Go 1.26.12, as specified in `engine/go.mod`. With an older `go` installed, `GOTOOLCHAIN=auto` fetches it.
- gomobile and gobind `v0.0.0-20261011034528-197770444867`, pinned by `tool` directives in `engine/go.mod` and built into `.build/bridge/bin/` by `dev/build-bridge.sh`.

## Release APK and App Bundle

The Release workflow builds `app-release-unsigned.apk` and the unsigned `app-release.aab` twice
on the same runner from the same commit, in different checkout paths with separate empty Gradle
user homes, Go module caches and Go build caches. Gradle's build cache is disabled
and dependency verification is strict for both builds. The release APK is reproducible: SHA-256
and a byte-for-byte comparison of the two APKs are logged before signing, and after the checks,
which run Gradle again in the first checkout, the APK is compared with the second build once
more, so the APK signed is the APK compared. The App Bundle is built and signed as the Android
Gradle Plugin and Google design it and is not byte-identical across build paths: AGP 9 keeps
the source file names of resource values in `base/resources.pb`, numbered by the order of the
build's resource directories by absolute path. The APKs that bundletool generates from it are
identical, which the release check verifies at the same two points: `dev/compare-bundle-apks.sh`
runs `bundletool build-apks` (the split APK set) on both bundles with one throwaway key and
requires every generated APK and the table of contents to be byte-identical. The pinned gomobile tool is patched at build time to use relative
paths for local Go module replacements, which Go records in the bridge library.
The release build also omits Android Gradle Plugin VCS metadata, which otherwise
depends on how the source was checked out. The bridge build needs GNU `patch`. See [CI](ci.md#github-releases) for dispatch
and operator setup.

The workflow runs `dev/check.sh`, which checks the App Bundle (bundletool validation, 16 KB
alignment of the APKs generated from it, no debug probe), and the F-Droid tracked-source scan. It
also checks the actual release APK for 16 KB alignment and the absence of the debug probe and
commands. `apksigner` signs with `--alignment-preserved true`: from Build Tools 35 it otherwise
pads the already aligned entries again, and F-Droid's reproducible-build check, which copies the
GitHub APK's signature onto its own unsigned build with apksigcopier, then fails to verify
([apksigcopier issue 105](https://github.com/obfusk/apksigcopier/issues/105)). After signing, it
verifies the APK signature with `apksigner` and checks 16 KB alignment again. Both signatures must carry only the certificate whose SHA-256 is
`RELEASE_CERT_SHA256`. The App Bundle's JAR signature (SHA-256 with RSA) is then verified with
`jarsigner -verify -strict` against a trust store holding only that certificate, since the
self-signed certificate is otherwise reported as an untrusted chain. Then it generates the
checksums. To check a downloaded release or dry-run APK and App Bundle, run these commands next
to their checksum files and compare the printed certificate SHA-256 with the release
certificate's.

```sh
sha256sum --check avoska-v0.1.0.apk.sha256 avoska-v0.1.0.aab.sha256
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --verbose --print-certs -Werr avoska-v0.1.0.apk
jarsigner -verify avoska-v0.1.0.aab && keytool -printcert -jarfile avoska-v0.1.0.aab
```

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
slow reads, that healthy peers share work without duplicates, that a peer on
the local network serves alone until it fails, and that
received blocks become durable while another request hangs. The tests also
cover temporary index gaps, changing queue sizes, the distinction between
transport and content errors during reconnects, and outstanding reads across
job cancellation and restart. Disk and index tests cover parking and reopening
a part, directory sync order, and preserving a checkpoint after disk full.
With one computer linked directly and one through a relay, a real download
takes every block from the direct one, and from the relayed one once the direct
one is gone.
A real peer supplies an indexed 255-byte basename under `footage.part` and
files whose names would collide with adjacent staging files. A separate real
index test checks composed and decomposed spellings of the same file. Real trusted
and receive-encrypted peers also serve files while the original computer
is stopped. With a wrong or missing folder password, the phone gets Syncthing's
Failure event with the exact text the app recognises and no
`ClusterConfigReceived` from that peer; the app's fix (the folder's device list
with the password, the device's trust unchanged) lets the download through.
`TestBridgePasswordFolderAddedWhileConnected`: a download over connections that were
open before the folder got its password fails, and works in the next session.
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
The local peer host tests run a private relay (`strelaysrv` from the pinned
module) and read its `/status` counters. A normal session pulls a file through
the relay only, and the relay's proxied bytes grow by at least the file size.
A local-only session reachable only through that relay never connects, and the
relay proxies nothing for it. A download that started over the direct link
waits while only the relay is left and finishes once the direct address
returns, with no relay session. With two local networks, the Wi-Fi the phone
uses and its hotspot, a local-only session reaches the computer on the Wi-Fi;
one that names the hotspot's subnet keeps it unconnected until it is reachable
there, and a configuration change keeps the list. With the phone as the only listener, a local-only session refuses the
computer's dial from outside its local networks and accepts the same dial once
they include the address. A computer that can dial the phone only over QUIC
never connects to a local-only session, which listens on TCP only, and a
normal session accepts it over QUIC. Each test logs its session restart times as `RESULT` lines. Bridge tests
check that a local-only start turns the servers and NAT off, keeps only TCP listeners, restricts
every device and the defaults until a normal start, fails without local
networks or when the interface enumeration finds none, that a session naming its
subnets allows exactly those and fails with none, and that downloads use
only devices configured when the session started. JVM tests cover which runs
hold a local-only session, where an automatic run works with and without
tethering and the subnets it admits, the transfer gate per held session and network, that an
automatic run taking over the open app's session restarts it once, straight into a local-only one,
the policy read at the moment of the hold and of dispatch, a hold that never
counted releasing nothing, a refusal classified by the constraint it
attempted, cancelling only a refused stricter Sync job, ending a Sync start
Android dispatched before the refusal without a transfer, a retry or a
notification of its own, also after another request is stopped, and keeping the paused Sync
through Download now runs, before or after the refusal, and refused resumes, and
releasing the multicast lock once, at the stop of a job or an update.
The stock public addresses are checked as configuration. The 20 GB index
scale case is opt-in. Run it with
`ENGINE_INDEX_SCALE=1 bash dev/test-engine.sh -test.run '^TestBridgeIndexScale$'`.
[Host setup and scale controls](../engine/README.md#running)

Redial host tests (`TestAnnounceKnown*`,
`TestDialNowRedialsBeforeTheNextAttempt`): a phone that knows the computer only
as `dynamic` and hears no announcement connects once `AnnounceKnown` hands
local discovery the remembered address, skipping a relay and an unspecified
address, and the computer's configured addresses stay `dynamic`. A remembered
old address after the computer announced a new one leaves the discovery
entry with the new one only, and the phone connects there. A phone whose
first dials failed while the computer was down connects within 5 seconds of
`DialNow`, more than ten seconds before Syncthing's next redial; `DialNow` with
the computer connected pauses nothing and drops nothing, and a computer it
paused that config.xml saved as paused is resumed at the next start, also when its list is torn. JVM tests cover the remembered addresses read from
`/rest/system/connections` and discovery and dropped after a dial that failed since the computer was last seen, but kept when it connected after the failure, the list confirmation times and their
cache, "List from … ago" in place of "Synced … ago", and a pull to refresh that
lasts until a computer of the folder connects.

A host test publishes names with leading and trailing spaces, a newline, a tab,
a case-only pair, a directory ending in a space, and pattern characters
byte-for-byte. Bridge tests check `CheckDatabase` on a clean and a damaged
database, and that a panic from `PanicForTest` leaves its trace in the file
`SetCrashOutput` names.

### Changes from the phone

`bash dev/test-engine.sh -test.run '^TestPhoneChange'` runs the switch against the pinned Syncthing with two computers and the app's folder settings: new files in a new and an existing directory, and nothing else changes; the restore keeps the phone's list and the computers' indexes, and the next download works; a held copy takes the global version and announces nothing; delete, rename and move, the computers keeping a renamed file's inode; a concurrent edit or delete on a computer loses no content; a kill after every stage, after both computers have the change and after one has it while the other is off, and the change runs again; a computer's file pulled before the switch refuses the change; names with glob characters; a rename whose new name a computer took is sent again under a conflict name, also when it is retried after a cancel that did not record the result; a new file or rename onto a newer deletion; cancel before and after a computer has the change; an unreadable or unsafe journal, with which nothing moves, invalid requests and the forced folder settings; a folder with a nested and an empty subdirectory moved and then deleted, the computers keeping the files' inodes and every directory following; a file a computer added to the folder refuses its change; a kill after the disk stage and after both computers have a folder's change; a computer that keeps a deleted folder for a file it ignores; a rename without room says how much it needs; a file and a folder deleted with no free space; after a kill in a delete each file is either in the library or in Syncthing's folder, and in the library before the next start, also when only some files of a folder had moved; a journal of 0.8.0; a pull cut short by the switch leaves no temporary file. A hard link in the app's data directory is refused on the API 34 and 36 emulators, so the switch copies files, or moves them for a delete.

`TestPhoneChangeKeptBlockSize` uses sparse files that grew or shrank past Syncthing's 250 MiB block size limit on a computer (about 35 seconds): delete, rename, move and a folder's move apply, a copy with other content is refused, a file that a computer deletes during its delete comes back, and a file takes the name of a deleted one, also when the change is cancelled or run again.

JVM tests: `MovedFilesTest` (the files of a delete cut short are back before the list of files is read, and a failure of that does not stop the app), `FolderListTest` (the app opens while they are brought back, and a file deleted right after its download has its row after a kill; with no room for the catalogue the folder is still read, a deletion sent, and copies and a folder removed), `CatalogueTest` (the same for its files, a start in that state, a rename that waits, and the writes that follow once there is room), `PhoneChangesTest` (the queue; a folder change guards everything inside at both ends and excludes changes inside it; a folder qualifies only with every file current on the phone), `PhoneChangeFinishTest` (finishing a confirmed change, also after a stop between any two steps, for files and folders with their nested rules; a lost new name sent under a conflict name, also for a file of a renamed folder; cancel; an unreadable queue guards everything until reset; guarded files cannot be deselected or removed), `PhoneChangeAddTest` (a shared file copied and queued with identical bytes; a refused name refuses the whole share; a failed or cancelled copy queues nothing, and a failed one stays listed until dismissed; a start drops an interrupted copy), `TransfersTest` (changes before downloads, none in Download now or a Sync waiting for its network, a failing folder held back, the confirmation timeout, Pause, the automatic update's failure limit), `RemovalsTest` (a guarded file survives its directory's cleanup), `FilesModelTest` (the file menu and its conditions, none of the changes for an outdated copy or a folder with files not on the phone), `FilesViewModelTest` (a changed row stays with its change and the cancel in its menu, files in a changed folder carry the folder's change, an added file and a failed copy are rows of their own directory, and a cancel from the menu drops the change), `FileSearchTest` (search results offer the changes of their own folder and keep its guard). Instrumented: `MovedFilesStorageTest` moves a file of 128 MB between the library and Syncthing's folder on the app's own storage with half of that free; `ShareTargetTest` shares two files from a provider of the test APK, under its own UID, closes the share screen right after Add and ends the provider's reads, as Android ends the read permission; both files are queued with their bytes; `DownloadsSaverTest` saves the exact bytes to `Download/Avoska` under the file's name and type; `AppNavigationTest` opens Pending changes from the line on the folder list, cancels a change there and returns to the line's new count. The Resilience suite sends changes from the phone with a kill and a Wi-Fi loss during the switch, and a deletion with less free space than the file ([below](#resilience-suite)).

## Transfer tests

JVM tests exercise catalogue persistence and journal recovery, selection migration, reconciliation, network capabilities, and the transfer state machine with fake hosts and virtual time. After the first-launch tests, the UIDT fixture selects an indexed file that the app library has yet to fetch before each job lifecycle group. The peer stays disconnected. The instrumented UIDT test schedules a real job from a resumed activity and checks its notification. `dev/instrumented-tests.sh` also starts a Sync job, leaves the app in the background and kills the process: JobScheduler must keep the job and run it again in a new process; when it holds a ready job back, the script asks it to run the job at once. `SyncThenHomeTest` starts a Sync job and presses Home at once, five times; the job must keep running while its transfer checks for devices. `AutomaticSyncThenHomeTest` does the same with the automatic run the open app offers: a user-initiated job with no second run in WorkManager, which Stop ends. Tests that schedule the job first wait until every pending broadcast is delivered (`am wait-for-broadcast-barrier`): the force-stop that starts an instrumentation sends ACTION_PACKAGE_RESTARTED, and on API 34 that broadcast once arrived 2.5 s late and made JobScheduler cancel the newly scheduled job (STOP_REASON_USER, "app force stopped"). A rerun counts once the state probe of the new process shows the job's transfer running. In that process, without instrumentation, the job keeps running after the app's task is removed from Recents, in Doze and with Battery Saver on: under each condition the same process keeps the active job and its running notification, and the device still reports the condition, at every poll until the state probe of that process shows ten more checks of its device past the first count it showed. Denying notifications ends the process; the job runs again the same way, and its transfer keeps checking. For restricted battery use, a separate job first shows its running notification. The system stops that job with reason background restriction or app standby, JobScheduler drops it, and the same process reports the job has ended. One notification snapshot shows "Sync stopped" and no running notification. The host suite checks batched index arrival and tombstones, pinned download identity, allocated stage bytes, and atomic replacement. `EngineRunTest` runs transfers through the real engine on a fake Syncthing with the app closed: files left by a Download now are offered although its end stopped Syncthing, and a folder that could not be read does not count as synced. `BackgroundScheduleTest` runs on WorkManager's test implementation (`work-testing`), in its own instrumentation run because it replaces the process's WorkManager: the background checks carry their constraints and delays from the plan and replace the works of earlier versions, each tier's run waits for its own network (none on charge soon after a sync, any network first for a check's run, the Changes level's otherwise) and follows a change of the level, a run that waits for its network gives way to a check's run, and turning background sync off cancels its queued download and continuation but not the app's own run. `EngineRunTest` also probes for a computer with the app closed: heard on the phone's hotspot, the run is local-only to that subnet.

## The bridge build

Gradle's `buildBridge` task (a dependency of every app build) runs `dev/build-bridge.sh`, which runs `gomobile bind` on `engine/bridge` for `android/arm64` and `android/amd64` with `-tags noassets`, `-checklinkname=0` and explicit 16 KB page-size linker flags, into `.build/bridge/bridge.aar` (gitignored, never committed). The task is up to date while the script, `engine/go.mod`, `engine/go.sum` and `engine/bridge/` are unchanged; a fresh build takes about 2 minutes, a rebuild about 15 s.

16 KB checks, all failing the build:

- `dev/build-bridge.sh`: every `LOAD` segment of both `libgojni.so` is aligned to at least 16 KiB (`llvm-readelf -l`).
- `dev/build-app.sh`, for the debug and the release APK: `zipalign -c -P 16 4`, every `lib/*.so` stored uncompressed (`useLegacyPackaging = false`), and the same ELF check on the libraries inside the APK.

## Emulator check with a peer

`dev/e2e-emulator.sh` builds the debug APK and the harness test binary, then starts a peer on the host: stock Syncthing from the pinned module (the binary's helper mode, as in the host tests), with local discovery and a private relay (`strelaysrv` from the pinned module), and global discovery and NAT off, sharing a folder with two 64 MiB videos, smaller files, a `Series/` subdirectory and a `Sizes/` folder of files around page and block boundaries, including the names `a [b] {c} #d !e.txt` and a non-ASCII name.

By default the script leases an emulator from `android-broker`. CI uses `E2E_CONNECTED=1 bash dev/e2e-emulator.sh` with an already connected x86_64 emulator. You can run that command locally and set `ANDROID_SERIAL` if several devices are connected. The test replaces any existing debug app install on the selected emulator. In connected mode the peer relay listens on host loopback and the emulator dials `10.0.2.2`. Set `E2E_HOST_IP` to use a different host address that the emulator can reach. [CI schedule and artifacts](ci.md#emulator)

`StartStackTest` covers which screen the state calls for. `DeviceQrCodeTest` decodes
an app-generated QR code. The host tests `TestPendingDeviceAdvertisesPhoneName` and
`TestRemovedFolderDropsIndexAndIsOfferedAgain` check the phone's name and the result of
folder removal against a real Syncthing peer. `FolderRemovalTest` covers interrupted cleanup.

The script checks, in order:

1. The installed app starts Syncthing in its own process (the state probe shows it running; a `base.apk` mapping in `/proc/<pid>/maps` whose offset lies inside `libgojni.so`'s bytes in the APK, since the library is mapped from the APK without extraction).
2. The peer adds the phone's device ID (from the debug state probe) and shares the folder with it. The phone adds the peer through the app's first screen: the ID is typed in chunks of 8 characters and each chunk checked in the field (the emulator's `input text` drops characters under load), and Enter, the field's Done action, adds it. The runner checks that Syncthing's Auto Accept flag is off.
3. The phone finds the peer by local discovery. The peer has joined its relay (the relay's `/status` counts its connection). The emulator's network does not pass the host's broadcasts, so the harness sends the peer's announcement, with its direct address and its relay address, to Syncthing's discovery port on the device three times; the harness test binary writes the packet. The phone's discovery cache holds both addresses, the phone connects directly, and Syncthing marks the connection local. The emulator's host alias 10.0.2.2 is on the guest's own network; a routed host address (broker mode, or another `E2E_HOST_IP`) is listed in the phone's `alwaysLocalNets` first. The later scenarios restart Syncthing, which empties the discovery cache, so the harness then sets the peer's direct address on the phone. In broker mode the peer relay listens on the host's IP address because the broker's adb server runs in another network namespace.
4. Your computers accepts the peer's folder without a question, and Files opens by itself. The runner waits for it to show the peer's list.
5. Files lists the peer names and subdirectory content, including names with special characters.
6. Nothing is downloaded: the folder is receive-only and ignores `*`. The phone's database has 0 local bytes and needs nothing. Only `.stignore` is on disk, and the peer sees the phone at 100%. Selecting a file stores the intent in `files/selection.json`. The runner holds automatic sync with the debug `automaticSync` command while it selects files for the Sync button cases, and allows it for the automatic cases.
7. The transfer cases run with both levels on Wi-Fi (debug `syncLevels`). With automatic sync allowed, the selected file downloads by itself under `files/library` without a Sync job. The app copy and the peer copy have the same SHA-256, the state probe shows exactly that one publication, and the Files header says "Synced just now".
8. The running Sync job holds the multicast lock for local discovery (`dumpsys wifi`). Home during a gated transfer leaves the UIDT job active in JobScheduler. Android's notification service reports progress. The file is published byte-for-byte, the background session stops, and the job ends. The file must be absent before Sync and match the peer by SHA-256 afterward. If Android replaces the process after publication, the replacement can finish with zero files and must still report a job end and session stop.
9. After some blocks are staged, the peer pauses the phone to hold the notification steady while the test taps Stop. This ends the background session and leaves a part file. Sync resumes with the durable blocks.
10. Disabling Wi-Fi pauses the unmetered transfer. The bar shows the network reason and Change opens Sync changes on. The notification reads “Waiting for an allowed network” and offers Stop. Bring Avoska to the background and restore Wi-Fi. Without any network the Sync waits for one, so JobScheduler runs it again while Avoska is in the background; on a network the levels do not allow it would end instead. The resumed copy matches the peer and the engine reports reused blocks.
11. With the peer connected and its byte allowance closed, forcing an Android timeout yields the timeout reason, the job failure, and the corresponding bar and notification.
12. Editing a selected file on the peer triggers automatic sync, a user-initiated job while the app is open. Deleting it from the peer keeps the local copy until the browsing session ends.
13. Background sync: with Avoska at Home and Syncthing stopped, the battery unplugged and the peer's byte allowance set, the peer edits `Big video.mkv`. The debug `backgroundPeriod` command (tier `CHARGE`) does what the charging check does when it is due, as if 4 hours had passed since the last sync (WorkManager runs the check only on its own schedule), so a run waits for charging; then the app process is killed with a signal, as a low-memory kill does (`am kill` counts as the user's request, which WorkManager takes for a force stop). Plugging in starts the process and the run with Avoska closed; it stages the edited file, and the notification shows "0 of 1 file" with the sizes. Another kill in the middle of the file, with the charger and Wi-Fi still there, leaves the run to its second try: the debug `secondTry` command makes the try the run armed at its start due in a minute, and after the kill the test reads only the process list until Android starts the new process by itself; the run works again with its part. Unplugging stops the run with the charging stop reason and stops Syncthing; the part remains. Plugging in again starts it again; turning Wi-Fi off ends it (the connectivity stop reason, or the run's own network pause), and the peer gate drops the connection the phone could not close. With mobile data on and `files/debug-hold-session` in place, Wi-Fi returns and a run decides to start Syncthing, which the debug probe holds; Wi-Fi goes off, and once mobile data is the default network the hold ends: the run and its session end within 30 seconds and the part is unchanged byte for byte, though the peer can be reached over mobile data. With mobile data off and Wi-Fi back and the allowance open, the file arrives byte-for-byte, the engine reports reused blocks and the run ends `Finished(files=1)`, all in the background. The peer shared another folder before Wi-Fi returned: once the run ends, the notification of requests names it.
14. Restricted background: with `RUN_ANY_IN_BACKGROUND` denied and an edited selected file waiting, Home shows "Update waiting", on its own or in the group of Avoska's notifications; Sync now opens Avoska and starts a Sync job that fetches the file.
15. Deselecting a folder after its active Sync stages a fresh part removes the part and finishes the job with zero files while the peer stays paused. On-device files ask first; afterwards no regular file is left under `files/library`, the catalogue is empty and `selection.json` has no pending removal. Screenshots `deselect-confirm` and `deselect-done`.
16. Files of 4095, 4096, 4097, 16383, 16384, 16385 and 131073 bytes in `Sizes/` (around 4 KiB pages, 16 KiB pages and the 128 KiB block) arrive in one Sync with the peer's SHA-256; the state probe shows that Sync job start, end and finish with every file. Deselecting `Sizes/` removes them.
17. Mobile data with the default levels: Wi-Fi off, mobile data on, changes on Wi-Fi + mobile and large files on Wi-Fi. The phone reaches the peer only on the host's routed address, outside the emulator's own network and not in `alwaysLocalNets` (a second peer gate listens there; the on-link gate turns the phone away), and Syncthing reports the link as not local. With automatic sync allowed, selecting `Sizes/` and `Series/` fetches the small files by themselves over mobile data while both episodes stay absent, and the bar says "Large files wait for Wi-Fi". Download now asks "Download … over mobile data?"; Download fetches both episodes in one Sync job that finishes with both files. Screenshot `once-dialog`. The on-link address and gate, Wi-Fi, mobile data and the Wi-Fi levels of the other cases are restored, the routed gate then turns the phone away, and both folders are removed.
18. Home without a transfer: Syncthing stops within 5 s (device clock, read just before Home, to the probe's stop time; the open `/rest/events` long-poll is cancelled, not waited out), its REST API closes, the peer sees the phone disconnect. Opening the app starts it again and reconnects.
19. Saving Discovery and relays Off stops and restarts the running session exactly once. The new session applies the saved options and reconnects the static peer.
20. Offline mode stops Syncthing within 5 s. A cold start preserves the stopped session and the Offline mode banner. Turning Offline mode off starts Syncthing and reconnects the static peer.
21. Every connection of the phone that the peer recorded since pairing (`DeviceConnected` events) was direct; none went through the relay.
22. No crash in the crash buffer: the crash buffer, read whole after the checks, has no entry of the app after the marker the script wrote into it when the device phase began. A buffer without the marker was cleared or rotated, and the check fails (`dev/crash-coverage.py`).

`SizesTest` verifies size formatting. `FilesScreenTest` verifies the rendered row size and the idle free-space hint. `NetworkServersScreenTest`, the network settings tests, and `TestCustomNetworkAndDisabledServers` cover the Discovery and relays controls and configuration. `ReconcilerTest`, `RenamesTest` and the Resilience rename invariants cover moving a local copy with its selection and reusing its bytes. `RenamesTest` plays the histories of [Renames on the computer](decisions.md) through the stores, the folder read and the engine's select and deselect, and checks each file, its catalogue row and its rule as read back from disk: chains, a copy published after the rename and a later edit; a deselect planned before or after the move, also before the copy is published, and Remove from device; a select that ends the cancellation, a select of another folder or of a name not listed yet that does not, and identical bytes that move by their own selection; a reused old name; a deselect that fails when the index or the write fails, and one of a name not listed yet; and the session's cleanup, which leaves no cancellation and no removal.

### Interrupted pairing

The Syncthing job runs these cases after the existing transfer and lifecycle checks. Each starts with fresh app data and unshared host folders. The app adds each computer through the UI, and the host peers see the phone as a pending device before the runner accepts it.

- **Leave and confirm later.** Leave Your computers with Back or Home in separate runs. Reopen the app once the peer accepts the phone and shares the folder.
- **Restart while pending.** Leave Your computers in the background and kill the app process. Confirm it stays gone while the peer saves the share, then open the app.
- **Settings during first run.** An untrusted computer's offer stays on Your computers. Open Settings from there and from its Folder password form, verify the computer's row under Devices and return to the originating screen. Remove the computer with its cross and add it again as trusted to finish the setup.
- **Two computers, one slow.** Add both. The first accepts the phone and shares the folder: its row reads Ready with one folder, the second reads "Found. Waiting for approval". Open files shows Finish setup, also after the app process is killed. The second computer accepts and shares two folders, the first computer's and one of its own: both come without a tap, and Finish setup is gone.

Each case requires the Test media file list to open once the trusted computer shares. The runner selects `Café menu.txt`, waits for it to download by itself and compares the published file's SHA-256 with the host's. The result log records each case's outcome and elapsed time and the total added time. Failures save the available screen capture and UI dump alongside the logcat stream.

### Backup and restore

These scenarios reinstall or reset the app (`dev/e2e/backup.py`). In CI they run in a job of their own ([ci.md](ci.md)), locally after the others; `E2E_SCENARIOS=backup bash dev/e2e-emulator.sh` runs them alone. Four use Android's local backup transport, which can report encryption on the device; the last runs with Android's backup off, as the rest of the run does: the suite turns it off before it installs the app and checks that it is still off before these scenarios. On the AOSP image the run fails if Google services are installed; the 16 KB image has them, and the log says so.

After each restore the phone has the same folders, computers and selection as before the reinstall. The suite reads as root what Android's transport holds of the app.

- **Google's encrypted backup.** The transport holds the settings and the identity. After a reinstall the phone has the same device ID, the computer connects without a pending device, the selected file downloads again and the computer's files are unchanged.
- **Reset Avoska, also interrupted.** With the identity in the transport and a rename the paused computer has not got, Reset Avoska… in Settings warns about the change and closes the app. The next start has a new ID, no computer, folder or file. Then the suite makes the state of a clear that was cut short: the marker, with part of the stores gone. A backup run starts the process, which clears again; the transport then holds the settings without the identity, and a reinstall, with Avoska not opened in between, brings neither an old ID nor a computer back. With the marker at its limit the app deletes its data itself and stays open under a new ID. The computer's files are unchanged at the end.
- **Back up to Google off** and **a transport without encryption.** The transport holds nothing of the app, so neither the settings nor the identity. The reinstalled app starts with a new ID on the first screen. A backup file saved before brings the computers back, and the computer sees the phone as a new device; once it accepts the phone, the file selected before downloads again. The file of the second case holds the ID, and the restore answers Create a new ID.
- **A backup file with the ID and a folder password.** The phone reads a folder that an untrusted computer holds encrypted. After a reinstall the file returns the previous ID, the folder password and the computer's untrusted mark: the computer connects without a pending device and the file downloads without a password question. The passwords and the private keys appear in neither the device log nor the app's log files.

The run ends with a check of the whole device log: the same warning or error of the app, by its log tags and whatever its numbers, more than twice fails it.

`AppResetTest` covers the order of a reset, a refusal that changes nothing, the repeat, its limit and what the app's own deletion leaves; `ResetViewModelTest` covers what each dialog says; `BackupTest` covers when the stored identity goes: not after a restore that failed, waits or cannot be read, nor for an unreadable identity. `SettingsBackupAgentTest` repeats the difference between a reset and a failed restore through Android's backup manager. `ResetFlowTest` goes from the row to a refused reset and through Save backup…, also on a 320 dp screen with text at twice its size. `TestPhoneChangeKill`, `TestPhoneChangeFolderKill` and `TestPhoneChangeLargeFolderCutOff` check what the computers hold when the phone is killed at each stage of a change and does not come back.

`BackupFileTest`, `BackupTest` and `BackupFlowViewModelTest` cover the file format, the rules of Android's backup and the save and restore flow on the JVM; `BackupFileDeviceTest` and `BackupFlowTest` repeat the key derivation and the flow on the device. `EngineRestoreTest` checks that an identity is installed only between Syncthing sessions. In Go, `engine/bridge/identity_test.go` kills the install at each step, and `TestKeptIdentityResumesSync` in `engine/identity_test.go` proves with real computers that sync resumes under a kept ID with nothing deleted or reverted. `TestChangeAcrossInstalledIdentity` replaces the ID twice between the attempts of a change from the phone: a new, renamed, moved or deleted file and a moved folder are each done once, without a conflict copy.

### Upgrade

`E2E_SCENARIOS=upgrade bash dev/e2e-emulator.sh` installs this build over the last release (`dev/e2e/upgrade.py`). `dev/build-previous-release.sh` builds the debug app of the last release tag before the commit on the same machine, so both have the same debug key. The release build pairs, downloads a file, changes both network levels, gets part of a 64 MiB file and queues a rename and a new file while the computer is away. After `adb install -r` the device ID, folders with their computers, the selection, the bytes of every file and both waiting changes must be the same, Settings must show the levels, and the next write of the settings file must keep every other setting. Once the computer is back it must know the phone, the download must reuse its part, and the computer must get both changes.

The scenario drives the release through its debug engine commands and reads its files, so a new command is usable here one release later.

### Built-in player

`PlaybackTest` plays a two-minute H.264 and AAC clip from the test APK's assets in airplane mode. It opens the clip as a tap on its row does, checks that the subtitle file in the phone's language shows, closes the player past one minute and checks that the clip resumes there. With the screen off, the position the service saves must keep growing while its notification shows a foreground service, and the picture must return when the screen turns on. Other tests close the player with Back or from outside while the clip plays: its sound must go on, and the app's bar, read and tapped as an accessibility service does, pauses it, plays it, returns to it and ends it; a clip that ends, a deleted file, another video, the screen setting and swiping the app away are covered with the player closed too. The notification returns to the clip after Back. Back during the first buffering, made in one task of the main thread so that Media3 has not read the tracks yet, leaves the sound playing, and ends a clip whose sound the phone cannot decode with its position kept. Open with, on that clip and with the system's chooser caught by the test, ends playback. `dev/instrumented-tests.sh` runs the test of the bar once more with notifications denied. A second test covers the player with another screen and returns to it through the notification: the same file plays on, and an update published meanwhile waits at its beginning. A return to a video that the app's engine no longer has empties the session, and Play from the system then starts nothing. A third replaces the open file with a damaged one and seeks back, which must keep playing the open file; then another file of the same size and time must start from the beginning, and a renamed one must resume. The other two expect a pause with the screen when the setting is off, and the clip to play without its missing subtitle file. A video opened while the closed player's service is still bound, by a controller of the test, plays in the foreground. Each close with Back on a paused clip, each swipe of the app and each test's end waits until the session and the playback notification have stayed gone for 2 seconds, so a notification posted late, after the service removed it, fails the test that left it. `PlayerScreenTest` checks that the play and pause button fits on the smallest screens, and `PlaybackBarTest` that the bar covers nothing and leaves files in view on a phone, on its side and on a tablet, and on the smallest phone with 2x text once the header is pushed away. `PinnedVideoTest` reads past the end of an open file and after it was closed. `PlaybackPositionsTest` covers stored, watched and damaged positions on the host.

### VLC playback

The separate VLC job sets `E2E_VLC_APK` to the latest F-Droid package downloaded by `dev/fetch-vlc.sh`. With this variable set, the runner pairs the app and runs the playback scenario. The peer shares a generated colour clip (`dev/e2e-clip.py`, one palette colour per 10 seconds) and its subtitles. After the selected subtitles download by themselves, the device inventory confirms the clip is absent. Tapping the clip triggers a new AVI publication and opens the built-in player, which cannot decode this uncompressed clip and offers Open with. That opens it in VLC through `content://app.avoska.files/`; VLC's first-run tips are dismissed, and a UI dump is saved if they are not recognised. After the first playback, the runner opens the downloaded clip twice through Open with in the file menu. Each time it waits for the Android chooser and selects VLC. The screen colour shows playback, and fast forward must move it at least two colours on. Back returns to the app. Whether VLC shows the subtitles from the intent's `ClipData`, or from VLC's `subtitles_location` extra (a debug-only marker file adds it), is logged as an observation, not a check. Complete PNG screenshots `player-open-with`, `open-with-menu`, `vlc-playing`, `vlc-after-seek`, `vlc-subtitles-clipdata` and `vlc-subtitles-extra`.

The peer relay gives in-flight stages a finite allowance of peer-to-phone bytes.
The initial allowance is 4 MiB, enough to stage a durable batch and smaller than
any gated fixture. The Wi-Fi step starts its new job with the allowance closed.
The peer pauses the phone before the device action and confirms disconnection.
The relay then closes the phone-side stream with its allowance still held.
After the action reaches its state barrier, the relay and peer open again.
Outside those stages the peer transfers at full speed.

Before device setup, the E2E runner waits for Android boot and for the one-minute load to fall below 1.5 per CPU. A "not responding" dialog that System UI, the launcher or Play services showed while the boot loaded the device is then closed; any other app's dialog fails at once. The runner then waits for a visible System UI status bar that has drawn and an unobstructed focused window, then up to 30 seconds for a navigation bar window of its normal size. `wm size` and `wm density` while the launcher starts can leave that window at an intermediate size, where it takes the taps at the bottom of every app until the launcher restarts. The CI emulators therefore take their display from a device profile and never resize it. Device setup sets each setting and reads it back: animations off, the screen awake on any power source, the "Viewing full screen" note confirmed, the demo status bar allowed and night mode off. If a system dialog appears, such as an ANR, a permission prompt, a volume overlay or a Wi-Fi alert, the guard fails with its window title before UI input, assertions or screenshot publication. The screenshot script uses the same guard. The instrumented tests settle and wait for the same readiness before they start; on an image without System UI (API 34 ATD) a focused activity takes the place of the status bar. When the device phase ends, the script collects `logcat.txt` and attempts to save `final.png` or `failure.png` if startup readiness passed and the screen is clear.

### Rules for the script

`dev/e2e-emulator.sh` prepares the APK, the fixtures, the peer and the device
lease. The Python device phase in `dev/e2e/` uses the standard library.
`dev/lint-e2e.sh` checks the launcher and the device phase. Host tests use a
fake executable adb and a loopback peer relay.

- **Synchronise on conditions.** The wait primitive polls on a monotonic deadline. `E2E_TIMEOUT_SCALE` scales the budget, including nested waits. The wait module controls polling and stress pacing.
- **Observers answer true, false or unknown.** Python observers return `True`, `False` or `None`. A wait retries an unknown answer. `negate` preserves unknown.
- **Bound every call.** A device read or peer request gets at most the time left in its wait. Transport failures and timeouts answer unknown. Each wait records its last observation and headroom.
- **Observe state during waits.** Host logcat is a continuous diagnostic stream. Crash checks dump the crash buffer after the scenario and require the interval marker to still be present. The device runner rejects attempts to read logs from a wait, including nested waits.
- **Conclude an absence from a completed read.** A fresh sentinel carries the device command's exit status. A cut transport, missing sentinel or unexpected service output answers unknown. A completed file inventory can be empty, and a digest is computed on the device. Host fixtures cover interrupted and malformed reads, a stopped REST listener, bad HTTP framing, UI dumps and probe snapshots.
- **Reconnect means a new connection.** Observe a completed disconnect before waiting for a connection. A stale connection cannot satisfy both barriers.
- **Read adb and curl output whole** before `grep -q`, `grep -m1` or `head`, so an early exit cannot fail the pipeline with SIGPIPE.
- **Confirm commands.** Taps wait for their target on screen; the shade, Home, Wi-Fi, night mode and toggles are confirmed by the state they change.
- **Wait on exact app state.** The state probe below gives counters from the app's own events. A check takes a cursor (the runner's `cursor`) before the stimulus and waits for the counters to move past it; The assertion then checks the snapshot that wait returned.
- **Claim absence at a barrier.** A state predicate observes the expected condition after the action has reached its barrier.

The stress lanes use the same observations and gates. A seeded pacing delay
runs after a successful outer wait and outside its deadline. Set
`E2E_DELAY_SEED` to the recorded seed to repeat the sequence of delays,
and set `E2E_TIMEOUT_SCALE` to the recorded scale. Reproduce the lane with
the same emulator core count. Diagnose failures from the original wait
trace and device artifacts, then verify the fix on a new commit.

### Screen reader

`dev/e2e/ui.py` finds elements in the format of `uiautomator dump`. The tree comes from the `:e2e` module: an APK of its own (`app.avoska.e2e.screens`) that instruments itself, so killing, clearing or reinstalling the app does not touch it. It runs for the whole test and answers each connection to its port on the device's loopback with the active window's elements. The runner reads it with `nc` in `adb shell`.

- An answer is read from the app, never from the reader's cache, after 500 ms without a change, counted from the request or from the last change, whichever is later. `uiautomator dump` starts a process for each read and waits 1 s.
- A cut, missing or unparsable answer is unknown, and `waits.jsonl` has the reason. So is `busy` (the screen kept changing for 10 s) and `incomplete` (an element could not be read, also when tried again). The log has an `incomplete` line of the tag `ScreenReader` for each such try.
- A loop on the device starts the reader again when it ends, with a `starting` line in the log. Each run checks this once. The runner uninstalls the reader at the end, which ends the loop too.
- A crash of the reader is a line in `result.txt`, not a failure of the app.
- The reader holds the device's only UiAutomation connection, so `uiautomator dump` does not work beside it, and accessibility is on in the app for the whole run.

The Resilience suite still runs `uiautomator dump` ([decision](decisions.md#accepted)).

### State probe

The debug build has a read-only content provider, `app.avoska.probe.EngineProbeProvider`, guarded by `android.permission.DUMP`, which the shell holds. `dev/check-debug-probe.sh`, run by `dev/check-android.sh`, checks that the debug APK declares it and that the release App Bundle has no trace of it. The engine and the transfer job report events through the `EngineTrace` interface; the release build passes a no-op.

- `adb shell content read --uri content://app.avoska.e2e/state` answers one JSON snapshot.
- `.../await?after=<seq>&boot=<boot>&timeout=<ms>` blocks until `seq` passes `after` or the process has another `boot`, at most `timeout` ms (default 10 s, at most 60 s). It compares under the lock that advances `seq`, so no change is lost.

The snapshot:

- `boot`, a nonce of the process, and `seq`, advanced by every event;
- `session`: the inputs the engine last evaluated for its Syncthing session (`visible`, `offline`, `holds`), its `decisions`, and `startDecisions`, those that asked for a running session; each is reported before the engine acts on it;
- `engine`: `running`, `starts`, `stops` of Syncthing, `deviceId`, its device ID since the first start, `stoppedAt`, the device's wall clock in ms at the last stop, and `apiAddress`, the current loopback REST listener. The harness reads the API key through `run-as` between two snapshots that agree on the running session's boot, start count and address. The probe retains the last address after stop for the public health check of socket closure;
- `transfer`: `phase`, `kind`, `pause` and `failure` of the current transfer, and `checks`, how many times a running transfer checked its device connection (about once a second);
- `job`: `starts` and `stops` (`stopReason`) of the UIDT job, its `ends` and the last `result`;
- `worker`: `starts` of the automatic run's worker with its `tier`, its `stops` (`stopReason`), `ends` and the last `result`;
- `downloads`: `published` and `removedAfterDeselect` counts, and the `last` published file with its `reused` and `fetched` blocks. The debug probe also reports its persisted download request journal's ID and names across app process restarts. The `AvoskaDiag` publication marker is `Download published:` followed by file type, byte size and block counts;
- `reconcile`: folder `reads`, local copies `moves`, and per folder the `auto` files the next update fetches.

The provider adds `pid`, the answering process. Reading the probe starts the app's process when it is not running.

Every wait appends its description, timeout, elapsed time, polls and unknown answers to `waits.jsonl`. At the end, `waits-summary.txt` lists the waits that used most of their timeout; a wait above half of it is a margin to look at before it fails.

Results go to `.build/e2e/result.txt`, one `CHECK ok:` line per check. The logcat stream, the crash buffer at the crash checks (`crash.txt`), the waits, the peer log and raw screenshots stay in `.build/e2e/` until the next run. The script removes the peer's temporary data on exit. The transfer captures are written to `.build/screenshots/`. `--screenshots` also saves the `real-*` screenshots in [design/screenshots](design/screenshots/README.md).

The broker's API 36 image has 4 KB pages (`getconf PAGE_SIZE` is 4096). CI uses the API 36 AOSP `default` image with 4 KB pages for instrumented tests, end-to-end repeats, and Resilience. The API 36 `google_apis_ps16k` image runs instrumented tests and one end-to-end job whenever the workflow plans end-to-end runs. After the 16 KB end-to-end job, `dev/page-size-compat.sh check` confirms the app ran without page size compatibility mode. [CI emulator jobs](ci.md#emulator)

## Resilience suite

`dev/resilience.sh` builds the debug APK and the peer binary of the end-to-end test, starts the same peer (one throttled folder, discovery, relays and NAT off) and runs `dev/resilience/run.py`, Python 3 with the standard library only. Like the end-to-end script it leases an emulator from `android-broker` (`E2E_API`, default 36) or, with `E2E_CONNECTED=1`, uses the connected one. Device setup sets the app's sync network to Any, so Sync runs on the network each image makes default. [CI](ci.md#resilience)

A run is one seed: `--seed N` fixes the plan of every round and the bytes of every file. Which file a step aimed at the file being downloaded hits depends on the staging the phone shows; `trace.jsonl` records it. The run prints its replay command with the API it ran on, `E2E_API=34 bash dev/resilience.sh --seed N --rounds R`. After pairing, it plays R rounds (default 3, at least 1). Each round:

1. **Kick-off:** first the anchor step: round 1 selects the smallest initial file, and each later round renames it once, a plain rename that the round's checkpoint checks with `reuse`; no other step of the run touches the anchor. Then the peer creates a large file, the app selects it and one other unselected file, and Sync starts. The burst begins once the probe shows the transfer `RUNNING` and staging holds a part with bytes.
2. **Burst:** 6 to 9 seeded steps:
   - **peer changes:** modify, rename or move, delete and create, half of them aimed at the file being downloaded (its part name in staging);
   - **app actions:** select, deselect, reselect, Sync, Stop and Resume; a refused select or deselect fails the run, a refused Sync or Resume is recorded. No select aims at a name a rename produced in the current round, since a select races the move; half of the renames in a burst are followed at once by a deselect of the new name. A deselect of such a name waits until the phone lists the rename: its `remoteSequence` in `/rest/db/status` reaches the peer's sequence, retried for 20 seconds; when no read succeeds or the phone stays behind, the step is skipped and the trace records `unavailable` or `delayed`;
   - **faults:** a process kill (`kill -9` of an observed process, in a new second, then the app is opened again), and a network loss: Wi-Fi and mobile data go off together, since with one of them left the link can stay up, and come back one to three steps later or at the heal. The peer keeps the lost connection half open, as after the reboot below, so the suite closes it there.
3. **Heal:** the network on, the app in front, and the peer connected, by a connection set up after the last kill or reopen.
4. **Converge:** once the phone has the peer's index up to its sequence (`remoteSequence` in the phone's `/rest/db/status`), Sync runs until a Sync job ends with `Finished(files=0)`; a paused transfer is stopped first.
5. **Checkpoint:** once the phone is quiet (the idle invariant holds) on a consistent snapshot (the probe's `seq` is the same before and after it is read), every invariant below holds on that snapshot; a violation fails the run at once. Then the expected selection settles (below).
6. **Session end:** Home; once the probe shows Syncthing stopped, the invariants hold again with nothing left of deleted files; then the app opens again and the peer gets a new connection.

In round one the suite publishes the anchor before the larger transfer, then reboots Android with bytes in staging. It waits for a new kernel boot ID and unlocked user storage. The emulator's network leaves the peer's connection to the old boot half open, and Syncthing refuses new connections from the phone until its 300 s receive timeout; so the suite pauses the phone on the peer until that connection is closed, then resumes it. WorkManager's boot receiver may start the app process. The debug build writes the boot count to `no_backup/debug-storage-boot` before it builds the object graph, through which every read and repair of stored files goes. After reading the files the suite compares it with the device's boot count: if any process of this boot opened the storage, also one that has ended, the snapshot is invalid and the round fails. Otherwise it saves `checkpoint-reboot.json` and checks the anchor, all published bytes, selection and catalogue. Selected files can still be incomplete and keep staging. A new whole copy can await its catalogue row, while the anchor must retain its row. The next quiet checkpoint requires a complete catalogue and no temporary metadata. The suite checks the crash buffer before reboot and starts coverage from entry zero on the new boot. After reopening, it reconnects and starts Sync again. It enables deep idle on the new boot, then forces Doze, Battery Saver and the restricted standby bucket in sequence. Each state is applied while a transfer runs at a reduced rate and held until the transfer has checked its connection three times under it, or Android has stopped its job; JobScheduler's idle state, the global low-power setting or the package's bucket must read the same before and after that. The bucket is set while the app is in the background. Once the power faults finish, the suite starts a fresh Sync and observes staging for a new file immediately before the seeded burst.

After the first seeded checkpoint, the suite selects a fresh file and reserves space in `/data/local/tmp` on the library's filesystem. It reads available bytes as the app, checks that Sync reports `OUT_OF_SPACE`, and waits for the old engine to stop before releasing the space. The anchor must survive and the selected file must still be absent. With enough space available again, the suite forces the storage-low broadcast and checks JobScheduler's storage state. It disables Wi-Fi, enables mobile data, reads the active cellular transport and opens a fresh peer connection. The app must record publication of the selected file during that session while the simulated storage-low state holds. Both network settings and the storage signal are restored and read back, then the suite checks the full invariants again.

The first round also drives two file actions through the screen. With automatic runs held, Download now in a file's menu must transfer and select that file. While another selected file is pending, the Sync job counter must stay unchanged. With automatic runs allowed again, the suite suspends the indexed peer before starting the next transfer. It observes staging, taps the incomplete file, a PDF by name so that it opens in another app, and verifies that the open is pending and the viewer is still unopened before releasing the peer. The debug build directs the real file-opening intent, with its content URI and read grant, to a viewer activity in the instrumented test APK, which runs under its own UID. The viewer must receive the correct file exactly once and read its byte count and SHA-256 to EOF. The return to Avoska must pass a full checkpoint.

Then a deletion on a full phone: the file of the full-disk case, held after the adopt stage, is in Syncthing's folder and not in the library when the app is killed. The shared storage is filled to 8 MiB, less than the file, and the app starts without a network: the file has to be in the library again. With the network back, the deletion has to reach the peer while the storage is still full.

Then come changes from the phone, through the debug commands that call what the share target and the file menu call: the app adds a file of seeded bytes (SHA-256 blocks of the seed, the same in the app and the harness), renames and moves one settled file and deletes another. Before the first change the debug `holdChanges` command makes the bridge hold every change after its switch stage (the journal written, the folder send-only); the hold lives in the app process. The app sends the queue by itself (the harness asks for a Sync or Resume only after 30 seconds without a switch). Once a change is held, the network goes away until the switch ends, then comes back. Once a change is held again, the app is killed, which drops the hold; `releaseChanges` then turns the hold off and lets the latest change go on, also one that has not reached its hold yet. Afterwards the folder must be receive-only again with no journal left. Syncs then run until the queue in `files/changes.json` is empty, and a full checkpoint follows: the peer's index is exactly the model with the phone's changes (the added file with the phone's modification time, which the model leaves open), so a computer never lost a file the user did not delete; the phone keeps the added and the renamed file, selected, and no longer has the deleted one. A switch not held within 120 seconds fails the run as a harness error. `trace.jsonl` records each fault as `phone_change_fault` with the observation it acted on.

The harness is the peer folder's only writer, but for the phone's changes, which its model records as the user's: the watcher and periodic rescans are off; each content is written outside the folder with unique bytes and mtime, renamed in, and followed by a scan. Its model of the folder lists every content ever installed at a path. It also keeps the expected selection apart from the app's, and stores no evidence about the phone:

- **Selected names:** the names the app must keep: it acknowledged a select, or a passed checkpoint showed the copy of a renamed name. A new file is not selected; a deselect, a peer delete and a rename remove the name.
- **Settled names:** selected names whose copy the last passed checkpoint confirmed and that no peer edit, deselect or delete has changed since. Just before a rename the phone must hold the copy of a settled name, also after a repeated select; a missing one fails the run (`complete`).
- **Due renames:** a rename gives the new name the copy and its selection (due) until the next checkpoint ([decision](decisions.md)) when the phone held the current copy of a selected or carried name, with its catalogue row, just before it, or when the name was due itself; so a settled copy stays due through chains and races until a deselect, a delete or an edit ends it. A peer edit of a due name keeps it due when the phone showed the moved copy just before the edit; the new content must then arrive, and a rename before the phone holds it makes the next name optional. The copy is reused (`reuse`): the debug probe's journal, written before the native download call, contains no request for the new name, and no copy is left at the old name at the checkpoint.
- **Races:** any other rename of a selected or carried name, and a peer edit of a due name before the phone shows its move, make the new name optional: absent and not kept, or present, kept and the right bytes. An unselected file renamed stays unselected, and so does a renamed name the user deselected, through later renames.
- **Old names:** a selected name renamed before the phone held its copy keeps its rule in `selection.json`, checked on its own at the round's checkpoint: a copy published after the rename moves with it.
- **Settling:** after a checkpoint where every invariant held, each optional name becomes selected when its copy is on the phone and unselected otherwise, and the selected names are settled.

The expected selection is True for a selected or due name, either for an optional one and False otherwise. Names never renamed, every explicit select and deselect, the bytes, staging, the catalogue, `selection.json`, idle and the session end stay exact. The host tests check this model against a small reference app that follows the app's rules with an index, a folder read and downloads that each run late, where a download whose name the peer renamed or changed meanwhile fails, as the bridge's by name does: the reference app passes every random scenario, an app that never moves a copy passes the races and fails a due rename, an app that downloads the new name again fails it, and an app that loses a settled copy, does not move a moved copy again, drops a moved selection after a peer edit, drops the old name's rule, lets a move win over a deselect, keeps cancellations after the session, selects a name by itself or moves a copy without its selection fails.

Invariants (`dev/resilience/oracle.py`), read from the files (`adb shell run-as`), the peer's REST API and the probe:

- **peer-index:** the peer has indexed exactly the folder the harness wrote, each file with the size and mtime of its last content.
- **copies:** every file in `files/library/<folder>/` is byte for byte the peer's indexed version. While the browsing session runs, a file deleted on the peer may keep a copy that is one whole version; after the session it is gone.
- **complete:** every file of the expected selection, and every optional file the app keeps, is on the phone.
- **reuse:** each due rename of the round moved the local copy: no download request for the new name, and no copy at the old name.
- **selection:** `selection.json` loads as `SelectionStore.load` reads it (an absent file is the empty selection; a file the app would replace by the empty selection fails: not an object, not version 3, a folder's rules, `manual` or `removing` that are not objects of rules or lists of paths), keeps exactly the expected selection and the rules of old names, no other file is on the phone, `selection.json` has no pending removal and, after the session, no cancelled move.
- **catalogue:** a present `catalogue.json` is a version 1 catalogue that `Catalogue` can load, every row has the fields it needs, rows exist only for this run's folder and match its files one to one with equal sizes, no row is a pending move, and no `.tmp` file is left. It is read when no transfer runs, so the rows that a running download adds to `catalogue-added.jsonl` are in it.
- **staging:** no file under `files/library/.avoska-parts-*` (listed by name), but, while the session runs, the part of a file deleted or renamed on the peer, which the session's final reconciliation removes.
- **idle:** the transfer is `IDLE` without a failure, no engine hold, nothing left for the next update, no app job running or waiting to run in JobScheduler, and Syncthing runs during the session and is stopped after it.
- **crash:** no crash-buffer line of the app in the dumps at each checkpoint and at the end of the run.

A fault counts only once the device or the peer shows its effect: a new process, no default network, the state read while the transfer worked under it. A round whose counted faults differ from its planned ones fails as a harness error, so a fault that no longer works cannot pass. `result.txt` lists the faults of each round and `verdict.json` their sum.

The suite follows the [rules for the script](#rules-for-the-script): it waits on observed state with the same true, false or unknown answers, wall-clock timeouts and `E2E_TIMEOUT_SCALE`, and writes `waits.jsonl` and `waits-summary.txt`. The host tests in `dev/resilience/tests/`, run by `dev/check.sh`, check that only `waits.py` sleeps and starts processes, that every blocking call there has a timeout and that adb is called only through `device.py`. They also check that a seed gives the same scenario, that scenarios play on the model alone, the model's rules for renames and settling, the reference app above, that `run.py` changes the model only in its steps and after a passed checkpoint, that a peer REST call ends within one wall-clock deadline also when the answer keeps streaming, that each invariant fails on a broken fixture (`dev/resilience/tests/fixtures/bad-*.json`), that a failed read of the phone counts as unknown, and that a wait reports an answer after its deadline as a timeout. `python3 dev/resilience/run.py --check SNAPSHOT` checks a saved snapshot.

App actions go through the debug build's engine commands, `app.avoska.probe.EngineCommandProvider` (authority `app.avoska.e2e.command`): `adb shell content call --uri content://app.avoska.e2e.command --method <command> [--extra folder:s:<id> --extra path:s:<path>]`. The commands are `select`, `deselect`, `sync`, `stop`, `resume`, `syncLevels` (`--extra changes:s:EVERYWHERE --extra large:s:EVERYWHERE`), `addDevice`, `acceptFolder`, and for the emulator suite `automaticSync`, `backgroundPeriod` and `secondTry` (`--extra seconds:s:60`); each calls the engine or settings method the screens call, on the main thread (select and deselect on an IO thread, as the screens call them), and answers `ok` and `detail`. A provider's permission does not cover `call`, so the provider checks that the caller holds `android.permission.DUMP`. `dev/check-debug-probe.sh` checks that the release App Bundle has no trace of it.

The startup wait uses the debug state probe and pairing gets the phone's device ID from Syncthing's REST API. CI installs a static overlay for the framework's automatic power-modes flag in the disposable emulator so Android can load it at reboot. The suite reads back the flag and checks the App Standby service before setting the restricted bucket. If the service cannot be enabled, the suite collects the remaining cases and still reports the setup failure. The suite sets the crash buffer to 1 MiB before launch. Each crash dump must cover from the last verified read on the same logd process. Rotation of already verified entries is allowed. The quiet wait pins the first quiet consistent snapshot, checks its known invariants immediately, and includes retries for outstanding evidence in the same budget. Saved checkpoints with incomplete evidence fail offline verification. The live logcat stream is a diagnostic artifact.

A run leaves in `.build/resilience/`: `result.txt` with a line per round and its times, `verdict.json`, `scenario.json`, `trace.jsonl` (each step with its resolved file and result), `waits.jsonl`, `waits-summary.txt`, `logcat-stream.txt`, `logcat.txt`, `crash.txt`, `peer.log` and `checkpoint-round<N>.json` snapshots. A failure names the seed, the round, the invariant and the replay command.

### Scale and failure replays

Dispatch `profile=index` to bulk-index 100,000 distinct files and ask the phone to keep the last root entry. The peer's local count and the phone's global count and remote sequence must agree. Only the selected file may appear in the library, with its expected length and digest. Dispatch `profile=large` to download a sparse Matroska file with a cue at 19 seconds beyond 4 GiB. The harness kills the process after the on-disk bitmap has verified blocks, then requires a new process to reuse at least those blocks and fetch more. Exactly one complete file must be published with its peer length and SHA-256. The built-in player cannot decode its Motion JPEG and offers Open with. VLC must open its Avoska content URI, show a frame from before the gap, and seek to a frame from beyond it faster than ordinary playback could reach it. The skips start at most 5 seconds into the video, read from VLC's media session, so the first one lands before the gap; a frame later than the skips can reach does not count. The peer stores the fixture sparsely and the phone writes the verified blocks. CI installs VLC and uses ImageMagick for the fixture frames.

The `relay` profile launches pinned `stdiscosrv` and `strelaysrv` on runner loopback. A replay uses `E2E_CONNECTED=1 bash dev/resilience.sh --profile relay --seed N --rounds R` with an emulator that reaches runner loopback at `10.0.2.2`. The computer uses only its relay listener. Its TLS-authenticated discovery announcement gives the phone the emulator-reachable address of that relay. The phone must find exactly that endpoint while the device address stays dynamic. Both peers must report exclusively relay connections and the relay must account for transferred bytes. Stopping the relay disconnects both peers before publication while the discovery record survives. Restarting it with the same address and identity must establish a new relayed session and produce the selected file with the exact peer digest.

The `api37` profile runs the target-36 app on the stable API 37 emulator image. It sets and reads back the app UID's local-network AppOp, observes that a fresh direct connection is blocked, then restores access and verifies a 48 MiB sync. The target-37 runtime permission UI is [deferred](research/build-strategy.md#one-uidt-job-per-sync-with-no-foreground-service-or-wake-lock).

A failed rounds run saves the attempted burst operations through its failed round as a replay plan. The workflow can recover the last prefix and outstanding wait after an interruption; a run that outlasted its time budget ([ci.md](ci.md#resilience)) gets one `BUDGET` verdict instead, with nothing to reduce. The scheduled reducer removes groups of operations and then individual operations, preserving the original seed, identifiers, kickoff and checks. It only saves a smaller trace after the same failure signature occurs. The `minimal` field records whether every remaining valid single deletion was tried without reproducing the failure. A deadline preserves the last confirmed trace and completed deletion trials for the same commit. Inconclusive trials go behind fresh candidates and are revisited before minimality is recorded. Supply a saved plan through the workflow's `trace` input or `dev/resilience.sh --trace FILE` with the trace outside `.build/resilience/`. For a red corpus replay, inspect the issue and the job's trace, waits and checkpoint evidence.

## Exploratory checks

These runs look for defects that no other check names. They run at night in the Exploratory workflow ([ci.md](ci.md#exploratory)). Every finding prints the command that repeats it.

### Race detector

`bash dev/test-engine.sh --race` runs the bridge's tests three times in random order under Go's race detector. `dev/explore/findings.py` reads the log: a race is a finding unless both of its functions are a pair in `KNOWN_RACES`, races inside the pinned Syncthing that were looked at. Check that list when the pin moves. A known race explains only the failure of the test it was reported in: a test with any other line in its report is a finding, so the bridge's tests log only in verbose runs (`testing.Verbose()`). Each pass is a process of its own, and one that crashed, timed out or did not run is a finding too. The log names the seed of the order; add `-test.shuffle=<seed>` to repeat it.

### Fuzzing

`engine/bridge/fuzz_test.go` has three targets:

- `FuzzIgnoreLines`: Syncthing's own matcher takes exactly the paths of a change from the phone out of the ignore lines the bridge writes for it.
- `FuzzPartialFile`: a partial download goes through kills and damage under any name. A block counts as verified only with its bytes on disk, and a resume reads again only what the last batch left open.
- `FuzzAnnouncedID`: the reader of local discovery packets agrees with Syncthing's own message format on any input.

Their seeds and the saved inputs in `engine/bridge/testdata/fuzz/` run as ordinary tests in `dev/test-engine.sh`. `bash dev/fuzz-engine.sh [time] [target...]` searches for new ones. Commit a failing input together with its fix.

### Scenes and the random walk

`bash dev/walk.sh` runs on a connected emulator, on the demo engine (`dev/explore/walk.py`). It opens every debug scene of `DebugHooks.scenes` in light, turns the theme dark while the scene is open and presses Back until the app closes. Then it walks: each episode starts at a random scene and takes 25 random actions, taps, Back, swipes, typing, Home and the end of the process, followed by a return.

After every action:

- the screen can be read, without a crash or "isn't responding" dialog of the app;
- the app's process is the same, and the crash buffer has no entry of the app;
- something on the app's screen reacts to a tap.

Back leaves the app within 15 presses, with Discard as the answer to "Discard changes?". The walk never confirms Reset Avoska, which ends the demo. It keeps the screen's size and rotation.

The seed and the episode's number decide every choice: `--seed N --episode N` repeats one, `--scenes NAME` opens one scene. `.build/explore/trails.txt` has the actions of every episode, and each finding has a screenshot, the screen's elements and the log. An episode that another app's dialog covered counts as interrupted, not as passed.
