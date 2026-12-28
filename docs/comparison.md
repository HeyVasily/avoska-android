# Syncthing apps for Android

What each app does, in its project's own terms. The landing page's "Which Syncthing app fits you?" takes its cells from here. Checked on 2026-12-25; when the page or this file changes, read the sources again and move the date.

## Avoska

| Point | Fact | Source |
|---|---|---|
| In the background | Android jobs: on charge a check for a computer on the local network about once an hour, on battery a sync 12 hours after the last one, at once when the user asks. Syncthing stops when the work is done | [decisions.md](decisions.md) "Background sync", "Job types" |
| On the phone | The files and folders the user turns on, kept in the app's storage; the rest of each folder can be browsed; videos play in the app | [decisions.md](decisions.md) "Selected content syncs by itself", "Built-in player" |
| Setup | The QR code of the computer's device ID; folders of a computer from the setup are added by themselves | [decisions.md](decisions.md) "Pairing QR scanner", "Automatic folder acceptance" |
| Android | 14 and newer | [app/build.gradle.kts](../app/build.gradle.kts) `minSdk` |

## Syncthing-Fork

[researchxxl/syncthing-android](https://github.com/researchxxl/syncthing-android), a wrapper of Syncthing, version 2.2.0.2 of 2026-12-15 on [GitHub](https://github.com/researchxxl/syncthing-android/releases) and [F-Droid](https://f-droid.org/en/packages/com.github.catfriend1.syncthingfork/).

| Point | Fact | Source |
|---|---|---|
| In the background | A foreground service with a persistent notification | [AndroidManifest.xml](https://github.com/researchxxl/syncthing-android/blob/main/app/src/main/AndroidManifest.xml) `SyncthingService`, [wiki](https://github.com/researchxxl/syncthing-android/blob/main/wiki/Persistent-Notification-required.md) |
| Run conditions | Wi-Fi, metered Wi-Fi, chosen Wi-Fi networks, mobile data, roaming, power source, minimum battery level, Android's battery saver and auto-sync settings, a time schedule | [strings.xml](https://github.com/researchxxl/syncthing-android/blob/main/app/src/main/res/values/strings.xml) "Run Conditions" |
| On the phone | Syncthing folders in internal or external storage, of the types Send & Receive, Send Only, Receive Only and Receive Encrypted; ignore patterns per folder | the same file, "Folder Type", "Ignore Patterns" |
| Setup | A welcome wizard for storage, battery, location, local network and notification permissions; a QR scanner for device IDs | [onboarding pages](https://github.com/researchxxl/syncthing-android/tree/main/app/src/main/java/com/nutomic/syncthingandroid/onboarding/pages), strings.xml "Scan QR Code" |
| Android | 6.0 (API 23) and newer | [libs.versions.toml](https://github.com/researchxxl/syncthing-android/blob/main/gradle/libs.versions.toml) `min-sdk` |

## BasicSync

[chenxiaolong/BasicSync](https://github.com/chenxiaolong/BasicSync), "a simple app for running Syncthing on Android", version 3.35 of 2026-12-18 on [GitHub](https://github.com/chenxiaolong/BasicSync/releases) and [F-Droid](https://f-droid.org/en/packages/com.chiller3.basicsync/).

| Point | Fact | Source |
|---|---|---|
| In the background | A foreground service that runs Syncthing as a library. Automatic mode starts and stops it by run conditions; manual mode leaves that to the user | [README](https://github.com/chenxiaolong/BasicSync#readme) "Usage", "Permissions" |
| Run conditions | Network and battery conditions, chosen Wi-Fi networks, a periodic schedule | README "Features", "Permissions" |
| On the phone | Syncthing folders, also on SD cards and USB drives, by direct file access or Android's storage access framework | README "Features", "Storage access framework" |
| Setup | Syncthing's own web UI, "as would be done on a computer", with a folder picker and a QR code scanner added | README "Features", "Usage" |
| Android | 8 (API 26) and newer | README "Features", [build.gradle.kts](https://github.com/chenxiaolong/BasicSync/blob/master/app/build.gradle.kts) `minSdk` |

## Other projects

| Project | Fact | Source |
|---|---|---|
| Syncthing for Android, the official app | Discontinued; the last release, 1.28.1, is of 2024-12-03 and the repository is archived | [README](https://github.com/syncthing/syncthing-android#readme), [announcement](https://forum.syncthing.net/t/discontinuing-syncthing-android/23002) |
| Syncthing-Lite | Downloads and uploads files from an active device "instead of synchronizing a local copy of the entire folder"; a revival of an earlier app, "still in early development"; version 2.0.0.1 of 2025-11-17 | [README](https://github.com/researchxxl/syncthing-lite#readme) |
| Syncthing Tray | Syncthing as a background service with a notification; a "Remote files" browser that manages a folder's ignore patterns; Android 9 and newer; version 2.1.10 of 2026-12-08 | [docs/android.md](https://github.com/Martchus/syncthingtray/blob/master/docs/android.md) |
| SyncUp | A React Native app for Android and iOS with Syncthing in its process; QR pairing, a folder browser with previews, photo backup; version 1.1.20 of 2026-12-22 | [README](https://github.com/siddarthkay/syncup#readme) |
