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
- **Automatic background sync (2026-12-07):** periodic checks without opening the app come right after the first release (`P1`). See the `background-sync-design` task.
- **Battery:** the app must not stay running in the background permanently. Saving battery is a hard requirement.
- **Distribution (2026-12-07):** the first release is published on GitHub Releases, with a release flow that also fits F-Droid. F-Droid and Google Play are planned.
- **Order of work:** app design first (approved), then the end-to-end prototype; the verification setup is built along with it.
- **Verification setup (2026-12-04):** as documented in [verification.md](verification.md): host Go tests, the app build, the installed app with the real engine and a host peer on a yard emulator, and CI instrumented tests on API 34 with 4 KB pages and API 36 with 4 KB and 16 KB pages. This setup is not a project deliverable.
- **Network levels (2026-11-14):** offline mode: Syncthing does not run and the app uses no network. Online: the file list refreshes on any network and never downloads anything by itself. Sync and automatic updates obey the sync network setting. Download now and tap-to-open downloads can run independently of it. Tap to open asks first on a metered or unknown network.
- **Automatic updates in the first release (2026-11-14):** new versions of files kept on the device and new files in selected folders download on their own in a background job, on the networks the sync network setting allows. They are noticed when the app refreshes the list; the job keeps running after the app is closed and then ends.
- **Folder size (2026-11-14):** a folder row shows its total size. A partly selected row also shows the selected subtotal.
- **Application ID (2026-11-14):** `app.avoska`. It cannot change after the first Google Play release.
- **App name:** "Avoska"; the repository becomes `avoska-android`. The store title is the Latin "Avoska"; the product targets the worldwide market.
- **Git workflow:** short branches with pull requests into `master`. Agents commit and open pull requests when the operator asks; merging needs the operator's approval. Detailed commit rules come from the agents' own workflow outside this repository.
- **Syncthing integration:** unmodified Syncthing runs in-process as a Go library through a thin gomobile bridge (`engine/bridge`), controlled through its REST API.
- **Toolchain:** Go 1.26.12, NDK r30 (`30.0.16248370`), Syncthing pinned in `engine/go.mod`, AGP 9.5.3, compileSdk 37.2, targetSdk 36.
- **App design (2026-11-14):** approved. Screens and flows are in [design/flows.md](design/flows.md), visual style and control layout in [design/ui.md](design/ui.md).
- **Sync protocol (2026-12-01):** option A of the `choose-sync-protocol` task. The phone runs stock Syncthing with the folder ignore set to `*`, so it receives the full index (names, sizes, block hashes) but no content, and the file list refreshes without downloading anything. The app downloads only the files and folders the user selected, block by block through Syncthing's `Internals` API, into storage outside the synced folder, and reuses local copies when files are renamed or moved. The computer runs stock Syncthing. Evidence: [spike report](research/syncthing-block-download-spike.md).
- **Fallback protocol (2026-12-01):** an own stack on iroh, considered again only if option A does not work or proves inconvenient in practice, for example if selective download fails. Evaluation: [iroh research](research/iroh-evaluation.md).
- **Network for downloads (2026-12-01):** the app starts and stops sync according to the current network and the sync network setting. Binding Syncthing's sockets to a specific Android network is not required; the binding from the spike stays as a fallback.
- **16 KB checks (2026-12-04):** native libraries stay uncompressed (`useLegacyPackaging = false`). CI checks ELF alignment of every 64-bit library and ZIP alignment of APKs, including those generated from the App Bundle.
- **16 KB runtime testing (2026-12-04):** test inside the installed app, not through `adb shell`, because app seccomp rules do not apply there. Test on a 16 KB image with compatibility mode off, and on 4 KB images at API 34 and 36.
- **F-Droid free-software check (2026-12-04):** a weekly CI job runs `fdroid scanner` from a pinned fdroidserver. It does not block merges; an agent reviews its findings from time to time.
- **End-to-end check in CI (2026-12-04):** the end-to-end test with a Syncthing peer (`dev/e2e-emulator.sh`) runs on GitHub runners twice a day when `master` has changed, weekly, and on demand.
- **API 36 emulator images (2026-12-07):** run instrumented tests, end-to-end repeats and Resilience on the 4 KB AOSP phone image (`default`, 3072 MiB). It has the phone UI and avoids Google background apps. Run native 16 KB instrumented and App Bundle checks on `google_apis_ps16k` with 4096 MiB. Run one native 16 KB end-to-end job per end-to-end dispatch on that image with 6144 MiB for background-transfer memory headroom. Apply the memory readiness gate to the 16 KB image.
- **No always-on server (2026-12-01):** there is no hosted service and no guaranteed always-on device. The user shares a Syncthing folder between their computers and adds the phone to the same folder; the phone syncs only while one of those computers is online, from whichever is.
- **Untrusted devices (2026-12-01):** the app also works when the folder is shared with an untrusted device that holds only encrypted data: given the folder password, it lists and downloads from that device like from any other. The app has a screen to enter the folder password, as stock Syncthing does. The operator's own setup does not use one.
- **Relays and discovery (2026-12-04):** by default the app uses Syncthing's public global discovery and relay servers, like stock Syncthing. A setting turns them off or replaces them with custom servers. A device with a reachable address is connected to directly in any case.
- **Job types (2026-12-04):** Sync and Download now use user-initiated data transfer (UIDT) jobs on Android 14 and later. They show a notification and have no app-imposed 10-minute limit. Automatic updates use plain WorkManager work and can continue across runs of about 10 minutes. They require an allowed network, battery not low and storage not low. They do not require charging.
- **Sync finished (2026-12-10):** Sync and Download now show completion for about 3 seconds while Avoska is visible. A background completion disappears after 30 seconds. Tapping the notification opens Avoska, and opening Avoska clears the background notification.
- **Sync networks (2026-12-04):** Wi-Fi means an unmetered default network. Wi-Fi and mobile data means a non-roaming default network. Any network requires a default network. The Sync job and automatic updates carry the selected network constraint. Download now uses its own job and can run on any network while Sync waits.
- **Pause and stop behaviour (2026-12-04):** both end the current attempt and release its Syncthing session hold. The visible app can keep Syncthing running for browsing. Pause keeps a notification with Resume, which opens the app so it can schedule a UIDT job. On network loss, JobScheduler resumes Sync when an allowed network returns, including in the background. WorkManager resumes automatic updates on its own. Stop cancels the job and removes its notification. These actions keep partial downloads for reuse.
- **Connection loss (2026-12-04):** a transfer fails with connection lost after five minutes without a connected device. Automatic updates retry later through WorkManager. Opening the app still connects and refreshes the list.
- **Transfer messages (2026-12-04):** other failures show “Sync failed”. A Sync waiting for the network shows “Waiting for an allowed network” with Stop in its notification. A paused update can show the same message. The bar gives the applicable reason and offers Change to open Sync network. A pause from the Pause button shows Resume in its notification.
- **Deletes on other devices (2026-12-04):** a file deleted on another device is deleted on the phone too, including its catalogue entry.
- **Index completeness (2026-12-04):** reconciliation uses whatever index the phone holds. A remote deletion arrives as an explicit tombstone. A tombstoned local copy whose size and `BlocksHash` match a new indexed name is moved locally. An individually moved file stays selected if its old copy was kept. The folder-level rule stays at its original path. At the end of any Syncthing session, including an app visit, a final reconciliation removes unmatched tombstoned copies and their catalogue entries. The app uses unmodified Syncthing.
- **ARM64 testing (2026-12-04):** ARM64 emulator tests run on GitHub's hosted `ubuntu-24.04-arm` runner once it offers hardware acceleration (`/dev/kvm`) ([runner probe](https://github.com/HeyVasily/avoska-android/actions/runs/47333361821)). Tests on physical phones start once Subyard can pass a phone through to the yard. Until then, CI tests the `x86_64` build on emulators, and the `arm64-v8a` library is checked for building and for 16 KB alignment.

- **Deselect removes local data (2026-12-05):** turning off an entry removes its local copies and partial downloads at once. An entry with a copy on the device asks first; one with only a partial download does not. The order is: the removal is recorded in `selection.json` (`removing`, written atomically), then the files go, then the catalogue entries, then the record. A start finishes any recorded removal, then removes library files that no catalogue entry records and the selection does not keep (a copy published just before the process died). A path selected again meanwhile is kept, since every file is checked at deletion time. A corrupt or missing `selection.json` never deletes anything. Symlinks under the library are never followed.
- **An explicit deselect wins (2026-12-05):** a Download now that Android restarts, or that the user resumes, does not select its files again. Deselecting the file of a running Download now ends it; deselecting a file of a Sync cancels it and discards its part after the cancel. When a fresh read finds no selected file left to fetch by the index the phone holds, the job finishes and releases its session hold even while the computer is away. Pending work or an unreadable index waits for a connection when the computer is away. A file deselected just before it completes is removed and not counted.
- **Renames on the computer (2026-12-06):** a single, untouched rename of a settled file reuses its local copy and carries its selection; a chain of renames or any concurrent change is a race. In a race the phone may drop the new name's selection, and the user selects it again. Every file stays clean: each copy has its catalogue row and its selection, and nothing is left stuck or orphaned.
- **Opening files (2026-12-05):** a file on the device opens through a `FileProvider` (`content://app.avoska.files/…`) with `ACTION_VIEW` and only a read grant. The MIME type comes from the file name. Subtitle files next to a video, with the same base name, travel in the intent's `ClipData`, so the player gets read access to them too. VLC 3.7.2 does not show them, a known limitation of the first release (`docs/tasks/todo/external-subtitles.md`). A video with no app to play it offers VLC: the store page, then VLC's web page, then the address to copy. An outdated copy opens as it is.
- **Applying network servers (2026-12-05):** Discovery and relays offers Public servers, Off and the user's own servers. Syncthing takes them only at start, so saving restarts the Syncthing session, once no transfer holds it; until then the screen says the change waits for the transfer. The bridge checks the servers before Save. A start that fails never falls back to the public servers, and neither do saved settings that cannot be read: Syncthing then does not start, and the screen asks the user to choose again. Local discovery stays on in every mode.
- **Redirects from your own servers (2026-12-05):** the user's own discovery and relay servers decide their redirects, as in stock Syncthing, and the screen says that they are followed. There is no switch: the public servers are the default, and Off and Your servers stay basic.
- **Folder password problems (2026-12-05):** Syncthing reports a wrong or missing folder password as a Failure event without a device name, including on an established connection. The app marks the sole connected device or shows a possible problem for each connected device when several could be responsible. The warning survives a disconnect and clears on that device's next `ClusterConfigReceived`. The app reads Syncthing's default event subscription, which buffers from the start. A new password goes into the same configuration write as the folder's device list and leaves the device's trust as it is, as in stock Syncthing. A device is untrusted when it was added that way, or after an encrypted accept when every folder shared with it has a password, because Syncthing silently unshares a folder an untrusted device has without one. Since the result is per device, the password screen opened from a device lets the user pick the folder. The stored password is never shown again.

- **Adding a computer (2026-12-07):** Add requires an active Syncthing session. In Offline mode, the form asks the user to go online. The phone's own ID and a change to an already configured computer's trust are refused at entry. The app opens Files once the accepted folder is in Syncthing's configuration.

- **Phone name in Syncthing:** before connecting, the app uses Android's device name
  (`Settings.Global.DEVICE_NAME`), with the model as fallback, when Syncthing's own name is
  blank or matches the hostname default. A custom Syncthing name is preserved.

- **First-run automatic folder acceptance:** the wait screen accepts the awaited trusted,
  connected computer's sole offer after it stays eligible for one second. Offers that need
  a folder password on either side, offers for previously removed folders, and multiple
  offers from that computer stay on cards for manual handling. The app creates the
  receive-only folder paused, installs ignore `*`, then resumes it and opens Files once the
  folder is configured. Syncthing's Auto Accept flag stays off.

- **Device changes follow Syncthing (2026-12-10).** Add checks the running configuration and writes once. It uses PUT for a new computer and an empty PATCH for a computer with matching trust. Remove sends one DELETE in an active session. Only HTTP 200 confirms a save. Other responses show an error, and the device list follows the running configuration. On restart the app shows the devices Syncthing loaded. Device changes have no app journal.
- **Saving a folder password.** The form follows Syncthing's GUI and reports the local configuration save. A configured offer opens through the usual navigation. A later peer problem appears in the device row and on Files.

- **Pairing QR scanner (2026-12-10):** CameraX provides the preview, lifecycle binding and
  autofocus. ImageAnalysis keeps the latest frame and passes its luminance to ZXing Core
  for QR decoding on the phone. Android asks for permission when the user taps Scan. CameraX
  1.5.3 avoids the MIT-licensed Checker Framework annotations pulled in by later CameraX
  versions. About includes the BSD-3-Clause notice for libyuv bundled in Camera Core.
  Paste covers cameras that may struggle to focus on a nearby code because they support
  only continuous-video autofocus or single-shot autofocus without focus regions.

- **Removing a shared folder (2026-12-09):** after confirmation, one atomic selection write
  records the folder ID and drops its selection rules and pending deselections. The folder
  disappears at once. The engine ends its active batch, deletes library files, catalogue rows
  and staged parts, then deletes the Syncthing configuration entry. Only HTTP 200 confirms the
  configuration save. The engine then deletes its own Syncthing folder directory, clears the
  cached index receipt and clears the journal. Startup repeats local cleanup and the next
  session repeats the configuration DELETE, including after an HTTP 500. The phone reconnects
  once no transfer holds the session so the computer can offer the folder again. Removing a
  device keeps its folders, selections and copies.

## Proposed, not yet confirmed

- **ABIs:** ship `arm64-v8a`. Use `x86_64` for emulator testing, possibly only in a test variant.
- **Sync direction:** computer to phone only, using a receive-only folder on the phone.
