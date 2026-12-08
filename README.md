<p align="center"><img src="docs/design/logo/avoska-store-512.png" width="120" alt="Avoska logo: a string bag with a folder, a photo, a document and a cloud"></p>
<h1 align="center">Avoska</h1>
<p align="center"><b>A Syncthing client for Android that carries just the files you pick.</b></p>

Avoska brings files from the [Syncthing](https://syncthing.net) folders on your computers to your phone. Browse everything they share, switch on what you want with you, and open it offline. An *avoska* is a string bag: light, always at hand, filled with exactly what you choose.

| Choose what to keep | Sync when you say | On the networks you allow |
|:---:|:---:|:---:|
| <img src="docs/design/screenshots/files-light.png" width="250" alt="File list with a switch on every file and folder"> | <img src="docs/design/screenshots/files-syncing-dark.png" width="250" alt="Sync in progress with Pause and Stop, dark theme"> | <img src="docs/design/screenshots/sync-network-light.png" width="250" alt="Sync network setting with Wi-Fi selected"> |

## What it does

- **Speaks Syncthing.** Stock Syncthing runs inside the app and pairs with Syncthing on your computers: add a computer by its device ID, show the phone's own ID as a QR code, accept the folder the computer offers, and the file list appears. Encrypted devices with a folder password and your own discovery and relay servers are supported.
- **Syncs what you choose.** The whole folder is there to browse. The files and folders you switch on download to the phone when you press Sync. When you open the app, new versions of them download in the background.
- **Video, offline.** Videos kept on the phone open in your player, such as VLC, wherever you are.
- **Respects your phone.** A sync is a short Android job that finishes and leaves. It runs on the networks you allow (Wi-Fi by default), background updates wait for enough battery and storage, and the notification offers Pause and Stop.

**Next:** QR code scanning, scheduled background sync while charging on Wi-Fi, a built-in video player, F-Droid and Google Play.

**Status:** in active development toward the first release on GitHub Releases; this page describes that release. For Android 14 and newer.

## Build

```sh
./gradlew assembleDebug   # app/build/outputs/apk/debug/app-debug.apk
```

The build needs a JDK, the Android SDK, Go and NDK r30. [docs/ci.md](docs/ci.md) covers the setup and the checks to run before a pull request.

## Learn more

- [Requirements](docs/requirements.md) and [decisions](docs/decisions.md): what ships and why.
- [Design](docs/design/): screens, flows and [more screenshots](docs/design/screenshots/README.md).
- [Verification](docs/verification.md) and [tasks](docs/tasks/): how changes are tested and what is open.

Avoska is an independent project built on [Syncthing](https://syncthing.net), which it bundles under the MPL-2.0. [MIT license](LICENSE).
