# Google Play listing

Texts for the Avoska store listing, language English (United States). Each field goes into
Play Console as written between its rule lines. `docs/store/README.md` lists the images.

## App name

Limit 30 characters. Chosen by the operator:

---
Avoska: Files Always at Hand
---

Considered and not used: "Avoska: Your Files Anywhere", "Avoska: Your Own File Sync", "Avoska: Your Files, Free" (Play's metadata policy rules out price and promotional words such as "free" in the app name).

## Short description

Limit 80 characters.

---
Your files from your computers, always at hand on your phone. Free, no cloud.
---

## Full description

Limit 4000 characters. Plain text: Play shows line breaks and the `•` bullets as typed.

---
Your files from your computers on your phone, free and without a cloud. Avoska keeps the files you choose on your phone and carries them straight from the computers where you already keep them: documents, books, photos, music, videos, app packages, anything. Your own disks hold your library, and the phone keeps what you pick. An avoska is a string bag: light, always at hand, filled with exactly what you pick.

ANY FILE, ALWAYS WITH YOU
• Browse every folder your computers share, with the size of every file and folder.
• Switch on a file or a folder, and it downloads to the phone by itself, together with new files and new versions.
• Tap a file to download and open it right away.
• Open opens any file in the app that handles it; Open with lets you pick the app.
• Save to Downloads copies a file where file managers and other apps can open it.
• The On device tab shows everything kept on the phone and the space it takes, ready offline.
• Search finds files by name in every shared folder.
• Install apps from the packages (APK) you keep on your computers: Android's installer asks before every install.

WORK WITH YOUR FILES ON THE PHONE
• Share a file from any app to Avoska: it goes to your computers with the next sync.
• Rename, move or delete a file or a folder on the phone, and your computers get the change.

SYNC ON YOUR TERMS
• Choose the networks for downloads: Wi-Fi by default.
• Background sync runs mostly while the phone charges on Wi-Fi, in short jobs that finish and leave.
• Sync starts a download at once; the notification shows progress with Pause and Stop.
• Offline mode keeps the app fully off the network.
• Data used shows what Avoska received and sent each month, on the local network and over the internet.

VIDEOS, OFFLINE
• Videos on the phone play in the built-in player, from where you stopped last time.
• Double-tap the left or right edge to seek back or forward.
• Subtitle files next to the video show up by themselves: SubRip, WebVTT and SubStation Alpha.
• The sound keeps playing with the screen off.
• Open with sends a video to another player, such as VLC.

YOUR DEVICES, YOUR FILES
• Files go straight between your own devices, encrypted end to end, and are stored on your phone and your computers. When no direct connection is possible, a relay passes on the encrypted data.
• Avoska works with Syncthing, the open sync program: install Syncthing on your computers, pair a computer by scanning its device ID QR code or pasting the ID, then share a folder.
• Start right away: Avoska needs only your devices, with no sign-up.
• Devices that keep only encrypted data work too: enter the folder password.
• Use Syncthing's public discovery and relay servers or your own.

Light and dark themes follow your system. For Android 14 and newer.

Avoska is free and open source under the MIT license, built on Syncthing, which it bundles under the MPL-2.0.
---

## Category and tags

- App or game: App
- Category: Tools
- Tags (Play Console picks up to 5 from its list): File management, Productivity tools, Video players & editors. Pick the closest names the Console offers.
- Search words the description already carries: files, documents, sync, offline, folders, Syncthing, video player, subtitles, Wi-Fi.

## Contact details

For the operator to fill in Play Console.

- Email: required, shown on the listing.
- Website: https://github.com/HeyVasily/avoska-android
- Phone: optional.
- Privacy policy URL: https://github.com/HeyVasily/avoska-android/blob/master/docs/privacy.md (also the Settings row Privacy policy in the app).

## App content declarations

Answers for Play Console > App content.

- Privacy policy: the URL above.
- Ads: none.
- App access: "Is any part of your app restricted?" Yes. Name "Pair a computer with Syncthing", no username or password, with the instructions below (the field takes 500 characters). There is no demo computer for reviewers.

  ```text
  No account or backend: Avoska is a Syncthing client. To see files:
  1. Install Syncthing on a computer (syncthing.net), open http://127.0.0.1:8384, Actions > Show ID.
  2. In Avoska tap Add a device, scan the QR or paste the ID.
  3. On the computer accept the phone and share a folder. Files appear; switch one on to download, tap a video to play.
  Our CI does the same with a test peer: github.com/HeyVasily/avoska-android/blob/master/docs/verification.md#emulator-check-with-a-peer
  ```

- Data safety: Device or other IDs, collected and shared, optional, for app functionality: the Syncthing device ID that global discovery and relay servers see (Settings > Discovery and relays turns them off). Diagnostics are not declared: Send diagnostics opens the user's own email app, and the app sends nothing itself. Users can request deletion: Yes, at https://github.com/HeyVasily/avoska-android/blob/master/docs/privacy.md#delete-your-data.
- Foreground service, Media playback (`FOREGROUND_SERVICE_MEDIA_PLAYBACK`), the only type in the manifest. Use case: media playback. The video shows a video started in the player that keeps playing after the screen turns off, with the media notification. Description:

  ```text
  Avoska plays videos that the user keeps on the phone in its built-in player (Media3). When the user starts a video and then turns the screen off or presses Home, the mediaPlayback foreground service keeps the sound playing, with the standard media notification and its play/pause controls. The service starts only from playback the user started; Back, swiping the app away, or a pause of 10 minutes ends it. The setting "Keep playing with the screen off" turns this off.
  ```

  User impact if deferred or interrupted:

  ```text
  If the system deferred or stopped the service, the sound of the video the user is watching would stop as soon as the screen turns off or the user leaves the app, and the user would lose the media controls in the notification.
  ```

- `REQUEST_INSTALL_PACKAGES`, core functionality "File sharing, transfer or management". Description:

  ```text
  Avoska is a file sync and file management app: it transfers files between the user's own devices over Syncthing and keeps chosen files on the phone. Among those files can be app packages (APK) the user keeps in a synced folder. When the user taps such a file or chooses Open, Avoska hands it to Android's package installer, after the user allows Avoska in "Install unknown apps". Avoska never installs anything by itself; the system installer asks the user to confirm every install.
  ```
