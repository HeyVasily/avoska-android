# Screenshots

Screenshots of the demo app on the emulator, one per screen and state, in the light and dark theme. The app runs on in-memory demo data: no Syncthing, no sync, no network. Compare them with the [mockups](../mockups/).

| Screen or state | Light | Dark | Mockup |
|---|---|---|---|
| Folder list | `folders-light.png` | `folders-dark.png` | none |
| Files, All files | `files-light.png` | `files-dark.png` | `files.html` |
| Files, first selection | `files-first-light.png` | `files-first-dark.png` | none |
| Files, getting the first list | `files-getting-list-light.png` | `files-getting-list-dark.png` | none |
| Files, empty folder | `files-empty-light.png` | `files-empty-dark.png` | none |
| Files, On device tab | `files-on-device-light.png` | `files-on-device-dark.png` | `files.html` |
| Tap to open, downloading | `files-tap-download-light.png` | `files-tap-download-dark.png` | none |
| Tap to open, metered confirmation | `files-metered-download-light.png` | `files-metered-download-dark.png` | none |
| Files, syncing | `files-syncing-light.png` | `files-syncing-dark.png` | `files.html` |
| File menu, file on device and outdated | `files-menu-light.png` | `files-menu-dark.png` | `files-states.html` |
| Remove confirmation | `files-remove-light.png` | `files-remove-dark.png` | `files-states.html` |
| Offline mode | `files-offline-light.png` | `files-offline-dark.png` | `files-states.html` |
| No player for a video | `files-no-player-light.png` | `files-no-player-dark.png` | none |
| Settings | `settings-light.png` | `settings-dark.png` | `settings.html` |
| Sync network | `sync-network-light.png` | `sync-network-dark.png` | `settings.html` |
| Discovery and relays | `network-servers-light.png` | `network-servers-dark.png` | none |
| Discovery and relays, expanded addresses | `network-servers-addresses-light.png` | `network-servers-addresses-dark.png` | none |
| Discovery and relays, your servers with a problem | `network-servers-custom-light.png` | `network-servers-custom-dark.png` | none |
| Folder password, accepting an offer | `folder-password-light.png` | `folder-password-dark.png` | none |
| Folder password, wrong password | `folder-password-wrong-light.png` | `folder-password-wrong-dark.png` | none |
| My device ID | `device-id-light.png` | `device-id-dark.png` | `settings.html` |
| Add a device, first launch | `add-device-light.png` | `add-device-dark.png` | `first-launch.html` |
| Confirm on your computer | `pairing-waiting-light.png` | `pairing-waiting-dark.png` | `first-launch.html` |
| Folder offer | `folder-offer-light.png` | `folder-offer-dark.png` | `first-launch.html` |

The system notification in `first-launch.html` is not built yet. Screens without a mockup follow [ui.md](../ui.md#other-screens).

## Real engine

Taken by `bash dev/e2e-emulator.sh --screenshots` ([verification.md](../../verification.md)): the debug app with Syncthing running in-process, paired with a peer on the host that shares the folder "Test media". Files shows the peer's list and explains how to select files to download. The peer's device ID is new on every run.

| Screen or state | Light | Dark |
|---|---|---|
| Folder offer from the peer, first launch | `real-folder-offer-light.png` | `real-folder-offer-dark.png` |
| Files with the peer's list | `real-files-light.png` | `real-files-dark.png` |

## How they were taken

Run `bash dev/screenshots.sh` (or `bash dev/screenshots.sh <scene>...` for some of them). It builds the debug APK, leases an emulator from `android-broker`, opens each scene in the light and the dark theme, and saves the PNGs here at 540 x 960 with an 8-bit palette. It needs ImageMagick.

- Build the demo with AGP from the [version catalog](../../../gradle/libs.versions.toml), Gradle 9.9.2, Kotlin 2.4.21, Compose BOM 2026.11.01 (Material 3 1.5.0), compileSdk 37.2 and targetSdk 36.
- Emulator: `android-broker` phone profile, API 36 `google_apis` x86_64 image (build `BE2A.250530.026.F3`), 1080 x 1920 at 420 dpi, software GLES.
- Status bar in SystemUI demo mode: clock 12:00, full battery and Wi-Fi.
- A scene is a fixed demo state opened by a debug-only intent extra, after a force stop so the demo data starts fresh: `adb shell am start -n app.avoska/.MainActivity --es scene files-syncing`. Scene names are the file names without the theme suffix. They live in `app/src/debug/java/app/avoska/DebugHooks.kt`; release builds contain a no-op instead.

## Differences from the mockups

- Sizes and counts are computed from the demo data instead of copied from the mockups. The On device tab and Storage show 18.5 GB (the mockups say 17.3 GB), because the outdated local copy and all eight episodes inside Series count. "6.8 GB to download", "2.3 of 6.8 GB" and "34%" match.
- Folder rows show the size of their selected content, as flows.md says, not the full content size as in the mockup: Series reads "14.2 GB · On device", and Courses, with nothing selected, reads "Not selected" (the mockup: "8.4 GB"). A partly selected folder would read "2.9 GB selected".
- Rows are sorted: folders first, then by the chosen order. The mockups list Series before Courses and the files in no particular order.
- The On device tab lists every kept file across subfolders, so it shows Episode 01 to 08 where the mockup shows two.
- The waiting step of pairing shows the phone's name and full device ID with steps to confirm the request in Syncthing on the computer.
- In the folder offer the demo device is "Office PC" offering "Photos" (the mockup: "Home PC" offering "Movies"), because the demo already shares Movies with a Home PC.
- The back arrow on "Confirm on your computer" returns to Add a device.
- My device ID shows a QR code generated with `io.nayuki:qrcodegen` and the ID in two lines of four groups.
- Fonts and spacing follow Android's Roboto and the Material 3 components, so text sits a few pixels differently than in the browser mockups.
- The emulator screen is 1080 x 1920, shorter than the 390 x 844 mockup frame, so Settings is cut off and scrolls.
- Add a device has the Untrusted device switch, and Settings the Discovery and relays row, which the mockups do not draw.
