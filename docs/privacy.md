# Avoska privacy policy

Effective date: the day this page is first published. App: Avoska (package `app.avoska`) for Android, published by HeyVasily. Source code: https://github.com/HeyVasily/avoska-android

Avoska keeps the files you choose from your computers on your phone: documents, books, apps, music, videos and any other files. It syncs them between your own devices with Syncthing and plays your videos on the phone. This page says what data the app handles, where it goes and how to remove it.

## Delete your data

This applies to Avoska (listed in Google Play as "Avoska: Files Always at Hand"), developed by HeyVasily.

1. What we hold: only the diagnostics reports you chose to send us by email from Settings > About and licences > Send diagnostics. Avoska has no accounts, and nothing else reaches us.
2. To have them deleted, send an email to avoska@heyvasily.com from the address that sent the report, with the subject "Delete my data".
3. We will do our best to delete every report from that address, and the emails that carried them, as soon as we can.
4. Data on your phone is yours to remove at any time: Remove from device or Remove folder deletes copies, and Settings > Reset Avoska… or uninstalling Avoska deletes everything it stored. The entries that Syncthing's discovery servers keep for your phone's device ID expire on their own within a short time.

## Data on your phone

Avoska keeps in its private app storage on your phone:

- the files and folders you choose to keep, and the list of your shared folders;
- its Syncthing identity (a device ID and the private key behind it), your paired devices and your settings;
- the positions where you stopped your videos;
- a diagnostic event log of about the last 7 days (sync, connection and pairing events), which can include the names of files being synced.

Your paired computers (device ID, name and whether you marked it untrusted), your shared folders, which files you keep and your settings go to Android's backup with Google, encrypted on the phone with your screen lock, and move to a new phone in Android's device-to-device transfer. The Syncthing identity goes to the backup with Google in the same encrypted form and returns only to the same phone. Settings > Back up to Google turns this off and removes the copy at the next backup. Settings > Save backup… writes the same computers, folders and settings to a file you choose, encrypted if you give it a password; with "Include this phone's ID and folder passwords" the encrypted file also holds the Syncthing identity and the folder passwords. Everything else on this list stays on the phone. Remove from device and Remove folder delete copies at any time; Settings > Reset Avoska… and uninstalling Avoska delete everything it stored. After a reset the next backup replaces the copy with Google and deletes the Syncthing identity from it. Save to Downloads copies a file to your phone's Download/Avoska folder at your request; that copy is yours to keep or delete.

## Data that travels between your devices

Your files, folder lists and file names go directly between your phone and the devices you paired, over Syncthing's TLS connections, encrypted end to end. When no direct connection is possible, a Syncthing relay server forwards this encrypted traffic, which only your devices can read. A file you share to Avoska from another app goes to your computers the same way.

## Syncthing discovery, relay and STUN servers

To find your devices across networks, Avoska uses Syncthing's public servers by default, as Syncthing itself does:

- Global discovery servers, run by the Syncthing project, receive your phone's Syncthing device ID and its network addresses (IP address and port) and keep them for a short time so your devices can find each other.
- Relay servers, run by volunteers, see the device IDs and IP addresses of the two devices they connect.
- STUN servers see your IP address to help open a direct connection.

On the local network, Avoska announces its device ID and addresses to other Syncthing devices (local discovery). Before a background sync it may send one such announcement under a random ID with no addresses, to hear whether one of your computers is nearby.

You control this in Settings > Discovery and relays: keep the public servers, use your own, or turn them off. Offline mode keeps Avoska off the network entirely. Syncthing's security notes: https://docs.syncthing.net/users/security.html

Avoska talks only to your devices and the servers described above.

## Diagnostics you send

Settings > About and licences > Send diagnostics builds a text report and opens your email app with it attached; nothing is sent until you send that email. The report holds the app and Android versions, the phone's manufacturer and model, the connection and sync state, shortened device IDs, the names of your computers and shared folders, the event log of the last 6 hours, and the last crash trace of the sync engine, if any. Full device IDs, network and server addresses and credentials are removed from it. You can read the report first (View report). We use a report you send only to find and fix the problem, share it with no one, keep it as long as that takes, and do our best to delete it as soon as we can when you ask.

## Permissions

- Camera: to scan a device ID QR code when you tap Scan QR code. Frames are decoded on the phone and kept nowhere.
- Notifications: to show sync progress and playback controls.
- Network access and Wi-Fi multicast: to sync with your devices and find them on the local network.
- Background work (user-initiated transfer jobs, media playback service, wake lock): to finish a sync you started and to keep a video's sound playing with the screen off.
- Install unknown apps, if Avoska asks for it and you allow it in Android's settings: to hand an app package (APK) you open in Avoska to Android's installer, which asks you before every install.

## Children

Avoska is a general file sync tool for adults.

## Contact

Questions and deletion requests: avoska@heyvasily.com

## Changes

Changes to this policy are published on this page, with their history in the repository.
