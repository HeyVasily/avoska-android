# Decisions

## Accepted

All decided on 2026-11-02.

- **Product scope:** this app is a Syncthing client and nothing else. The other Syncthing clients it syncs with are out of scope for this project.
- **Minimum Android version:** Android 14 (API 34). Older versions are not supported.
- **Selective sync:** the user picks files to keep locally, similar to offline files in Yandex Disk.
- **Storage:** synced files live in the app's internal storage, not on external storage.
- **Video playback:** videos open in an external player through `FileProvider` (`content://` URIs). VLC must work. A built-in player comes after the first release.
- **Sync in the first release:** newly selected files download when the user presses Sync. When the app opens, it connects and refreshes the list of available files. Updates of selected content download automatically, see below.
- **Leaving the app during a sync:** a sync started with the button keeps running after the app is minimized, then ends on its own. It runs as a user-initiated data transfer (UIDT) job.
- **Sync notification:** a notification shows progress during a sync and lets the user stop or pause it.
- **Automatic background sync (2026-12-04):** periodic checks without opening the app are a low-priority task. They may come before the first release but do not block it. See the `background-sync-design` task.
- **Battery:** the app must not stay running in the background permanently. Saving battery is a hard requirement.
- **Distribution:** GitHub and Google Play. F-Droid is planned.
- **Order of work:** app design first (approved), then the end-to-end prototype; the verification setup is built along with it.
- **Verification setup (2026-12-04):** as documented in [verification.md](verification.md): host Go tests, the app build, the installed app with the real engine and a host peer on a yard emulator, and CI instrumented tests on API 34 with 4 KB pages and API 36 with 16 KB pages. This setup is not a project deliverable.
- **Network levels (2026-11-14):** offline mode: Syncthing does not run and the app uses no network. Online: the file list refreshes on any network and never downloads anything by itself. Every download runs in a background job that obeys the sync network setting; only Download now on one file ignores the setting, as decided for flow 6 on 2026-11-13.
- **Automatic updates in the first release (2026-11-14):** new versions of files kept on the device and new files in selected folders download on their own in a background job, on the networks the sync network setting allows. They are noticed when the app refreshes the list; the job keeps running after the app is closed and then ends.
- **Folder size (2026-11-14):** a folder row shows the total size of its selected content, the part kept for offline use.
- **Application ID (2026-11-14):** `app.avoska`. It cannot change after the first Google Play release.
- **App name:** "Avoska"; the repository becomes `avoska-android`. The store title is the Latin "Avoska"; the product targets the worldwide market.
- **Git workflow:** short branches with pull requests into `master`. Agents commit and open pull requests when the operator asks; merging needs the operator's approval. Detailed commit rules come from the agents' own workflow outside this repository.
- **Syncthing integration:** unmodified Syncthing runs in-process as a Go library through a thin gomobile bridge (`engine/bridge`), controlled through its REST API.
- **Toolchain:** Go 1.26.11, NDK r30 (`30.0.16248370`), Syncthing pinned in `engine/go.mod`, AGP 9.5.3, compileSdk 37.2, targetSdk 36.
- **App design (2026-11-14):** approved. Screens and flows are in [design/flows.md](design/flows.md), visual style and control layout in [design/ui.md](design/ui.md).
- **Sync protocol (2026-12-01):** option A of the `choose-sync-protocol` task. The phone runs stock Syncthing with the folder ignore set to `*`, so it receives the full index (names, sizes, block hashes) but no content, and the file list refreshes without downloading anything. The app downloads only the files and folders the user selected, block by block through Syncthing's `Internals` API, into storage outside the synced folder, and reuses local copies when files are renamed or moved. The computer runs stock Syncthing. Evidence: [spike report](research/syncthing-block-download-spike.md).
- **Fallback protocol (2026-12-01):** an own stack on iroh, considered again only if option A does not work or proves inconvenient in practice, for example if selective download fails. Evaluation: [iroh research](research/iroh-evaluation.md).
- **Network for downloads (2026-12-01):** the app starts and stops sync according to the current network and the sync network setting. Binding Syncthing's sockets to a specific Android network is not required; the binding from the spike stays as a fallback.
- **16 KB checks (2026-12-04):** native libraries stay uncompressed (`useLegacyPackaging = false`). CI checks ELF alignment of every 64-bit library and ZIP alignment of APKs, including those generated from the App Bundle.
- **16 KB runtime testing (2026-12-04):** test inside the installed app, not through `adb shell`, because app seccomp rules do not apply there. Test on a 16 KB image with compatibility mode off, and on a normal 4 KB image at API 34.
- **F-Droid free-software check (2026-12-04):** a weekly CI job runs `fdroid scanner` from a pinned fdroidserver. It does not block merges; an agent reviews its findings from time to time.
- **End-to-end check in CI (2026-12-04):** the end-to-end test with a Syncthing peer (`dev/e2e-emulator.sh`) runs on GitHub runners weekly and on demand; it moves to nightly once downloads are stable.
- **No always-on server (2026-12-01):** there is no hosted service and no guaranteed always-on device. The user shares a Syncthing folder between their computers and adds the phone to the same folder; the phone syncs only while one of those computers is online, from whichever is.
- **Untrusted devices (2026-12-01):** the app also works when the folder is shared with an untrusted device that holds only encrypted data: given the folder password, it lists and downloads from that device like from any other. The app has a screen to enter the folder password, as stock Syncthing does. The operator's own setup does not use one.
- **Relays and discovery (2026-12-04):** by default the app uses Syncthing's public global discovery and relay servers, like stock Syncthing. A setting turns them off or replaces them with custom servers. A device with a reachable address is connected to directly in any case.
- **Job types (2026-12-04):** Sync and Download now use user-initiated data transfer (UIDT) jobs on Android 14 and later. They show a notification and have no app-imposed 10-minute limit. Automatic updates use plain WorkManager work and can continue across runs of about 10 minutes. They require an allowed network, battery not low and storage not low. They do not require charging.
- **Sync networks (2026-12-04):** Wi-Fi means an unmetered default network. Wi-Fi and mobile data means a non-roaming default network. Any network requires a default network. Sync and automatic updates obey this setting. Download now can run independently of it.
- **Pause and stop behaviour (2026-12-04):** both end the job and release its Syncthing session hold. The visible app can keep Syncthing running for browsing. Pause keeps a notification with Resume, which opens the app so it can schedule a UIDT job. A user-started transfer paused by a network change waits for Resume. WorkManager resumes automatic updates on its own. Stop removes the notification. Both actions keep partial downloads for reuse.
- **Connection loss (2026-12-04):** a transfer fails with connection lost after five minutes without a connected device. Automatic updates retry later through WorkManager. Opening the app still connects and refreshes the list.
- **Transfer messages (2026-12-04):** other failures show “Sync failed”. A paused update can show “Waiting for an allowed network”. The bar gives the applicable reason when the current network is disallowed. The paused notification for a user-started transfer includes a Resume action.
- **Deletes on other devices (2026-12-04):** a file deleted on another device is deleted on the phone too, including its catalogue entry.
- **Index completeness (2026-12-04):** reconciliation uses whatever index the phone holds. A remote deletion arrives as an explicit tombstone. A tombstoned local copy whose size and `BlocksHash` match a new indexed name is moved locally. An individually moved file stays selected if its old copy was kept. The folder-level rule stays at its original path. At the end of any Syncthing session, including an app visit, a final reconciliation removes unmatched tombstoned copies and their catalogue entries. The app uses unmodified Syncthing.
- **ARM64 testing (2026-12-04):** ARM64 testing is not planned. GitHub's hosted `ubuntu-24.04-arm` runner lacked `/dev/kvm`, which prevented hardware-accelerated boots of the API 34 and API 36 ARM64 images. [Runner probe](https://github.com/HeyVasily/avoska-android/actions/runs/47333361821).

## Proposed, not yet confirmed

- **ABIs:** ship `arm64-v8a`. Use `x86_64` for emulator testing, possibly only in a test variant.
- **Sync direction:** computer to phone only, using a receive-only folder on the phone.
