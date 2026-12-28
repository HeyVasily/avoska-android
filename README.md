<p align="center"><img src="docs/design/logo/avoska-store-512.png" width="120" alt="Avoska logo: a string bag with a folder, a photo, a document and a cloud"></p>
<h1 align="center"><a href="https://heyvasily.com/avoska-android/">Avoska</a></h1>
<p align="center"><b>A Syncthing client for Android that carries just the files you pick.</b></p>

Avoska brings files from the [Syncthing](https://syncthing.net) folders on your computers to your phone. Browse everything they share, switch on what you want with you, and open it offline. An *avoska* is a string bag: light, always at hand, filled with exactly what you choose.

## Install

<p>
  <a href="https://github.com/HeyVasily/avoska-android/releases/latest"><img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" height="80" alt="Get it on GitHub"></a>
  <a href="https://play.google.com/apps/testing/app.avoska"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="80" alt="Get it on Google Play"></a>
</p>

The GitHub badge opens the latest release with its APK. On Google Play, Avoska is in a closed test that anyone can join:

1. Join the [Avoska testers](https://groups.google.com/g/avoska-testers) group.
2. Open the [test page](https://play.google.com/apps/testing/app.avoska) with the same Google account and tap *Become a tester*.
3. Install [Avoska from Google Play](https://play.google.com/store/apps/details?id=app.avoska).

For Android 14 and newer. Feedback goes to [Issues](https://github.com/HeyVasily/avoska-android/issues).

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/store/readme/01-store-files-dark.webp">
    <img src="docs/store/readme/01-store-files-light.webp" width="200" alt="Tickets, books, apps and films, all at hand: the file list with a switch on every folder">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/store/readme/06-store-files-syncing-dark.webp">
    <img src="docs/store/readme/06-store-files-syncing-light.webp" width="200" alt="New files arrive by themselves: a sync in progress with Pause and Stop">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/store/readme/02-store-files-on-device-dark.webp">
    <img src="docs/store/readme/02-store-files-on-device-light.webp" width="200" alt="Everything you keep works offline: the files on the phone">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/store/readme/05-changes-network-dark.webp">
    <img src="docs/store/readme/05-changes-network-light.webp" width="200" alt="Sync on the networks you choose: Wi-Fi + mobile selected">
  </picture>
</p>

## What it does

- **Speaks Syncthing.** Stock Syncthing runs inside the app and pairs with Syncthing on your computers. Scan a computer's device ID QR code or paste its ID, then approve the phone and share a folder in Syncthing on the computer. Folders of the computers you set up appear by themselves; a folder with a password and one from another computer ask first. Encrypted devices and your own discovery and relay servers are supported.
- **Syncs what you choose.** The whole folder is there to browse. The files and folders you switch on download to the phone by themselves, and so do new versions of them, with the app open or closed. Download now starts at once.
- **Runs in short jobs.** A sync is an Android job that ends when its work is done, and Syncthing stops with it. On charge Avoska looks for your computers about once an hour; on battery it syncs 12 hours after the last sync. Changes and small files use Wi-Fi and mobile data, large files Wi-Fi; both are settings. [A day with Avoska](https://heyvasily.com/avoska-android/#day) shows how it goes.
- **Says what it waits for.** Files names what holds a sync back, such as "Waiting for Wi-Fi" or "No computer found", with a button for the next step.
- **Changes from the phone.** Share a file to Avoska from another app, or delete, rename and move a file that is on the phone: your computers get the change.
- **Video, offline.** Videos kept on the phone play in Avoska wherever you are, with the screen on or off, or open in another player, such as VLC.

**Next:** F-Droid.

## Build

```sh
./gradlew assembleDebug   # app/build/outputs/apk/debug/app-debug.apk
```

The build needs a JDK, the Android SDK, Go and NDK r30. [docs/ci.md](docs/ci.md) covers the setup and the checks to run before a pull request.

## Learn more

- [Requirements](docs/requirements.md) and [decisions](docs/decisions.md): what ships and why.
- [Design](docs/design/): screens, flows and [more screenshots](docs/design/screenshots/README.md).
- [Syncthing apps for Android](docs/comparison.md): what each one does, with sources.
- [Verification](docs/verification.md) and [tasks](docs/tasks/): how changes are tested and what is open.

Avoska is an independent project built on [Syncthing](https://syncthing.net), which it bundles under the MPL-2.0. Avoska is licensed under the [MPL-2.0](LICENSE) too.
