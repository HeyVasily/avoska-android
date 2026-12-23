# Screens and flows, first release

Status: approved by the user on 2026-11-14. Visual style and control layout are in [ui.md](ui.md).

## Screens

| Screen | Purpose |
|---|---|
| Pairing | First launch: add the first device and accept a shared folder. |
| Files | Main screen: browse remote files, select which to keep, start sync, open files. |
| Settings | Devices, this phone's device ID, network, storage use, licences. |

Outside the app: the sync notification.

## Model

The app follows the Syncthing model. It can be connected to any number of devices, and each shared folder can be shared with any of them. The file list is the folder's global state as Syncthing reports it. The app assumes the other devices keep converging among themselves and downloads from whichever of them are connected.

## When Syncthing runs

- App visible: Syncthing runs and connects in the session the Changes level (flow 9) allows on the current network; elsewhere in a local-only session that reaches only computers on a local network, with the stored list. Add a device and the wait for a computer's folder (flow 1) allow changes on the current network while they are on screen and the app is visible, roaming included and without a question; large files keep their level, and automatic runs do not get this. A refresh queues an automatic sync in WorkManager while selected content waits to download.
- A running transfer job also keeps Syncthing running. On an orderly session stop, after a job or an app visit, the app reconciles once more and removes unmatched tombstoned copies.
- Downloads run only in a background job: Sync (flow 5), automatic sync (flow 5a) and Download now (flow 6). Sync and automatic sync move changes and large files only on the networks their levels (flow 9) allow, or once after the user confirms.
- Offline mode on: Syncthing does not run and the app uses no network.
- Global discovery, relays and STUN use Syncthing's public servers by default, as in stock Syncthing. Discovery and relays (flow 9) turns them off or replaces them with the user's own servers. Local discovery stays on. A change restarts Syncthing once no transfer holds it.
- App leaves the screen with no sync running: Syncthing stops.
- A background sync run (flow 5a) starts Syncthing without opening the app and stops it when the run ends.
- Download job running: Syncthing runs inside the job until it finishes, is paused or is stopped.

## Flows

### 1. Pairing (first launch)

Restore from backup… on this screen brings the computers and folders back from a file instead (flow 9).

1. To add a device, scan its QR code or enter its ID and tap Add. Paste fills the field in dashed form when the clipboard contains exactly one distinct valid ID after excluding the phone's own ID when known. The ID can be in a message. Otherwise, Paste keeps the field as it is and shows “Paste one device ID”. Add accepts the ID alone as 56 characters or as eight groups of seven joined by single dashes throughout or single spaces throughout. Syncthing on a computer shows its QR code under Actions > Show ID. Tapping Scan requests camera permission, and Paste remains available if permission is refused. A valid scan adds the device.
2. After Syncthing saves the device, the app shows Your computers until the computer offers a folder, then "Confirm on your computer" for it. In Syncthing's New Device notice, find the phone's name, match the full device ID starting with its first seven characters, then click Add Device. Open Sharing, tick the folder and click Save. Keep the screen open while the devices connect. The app keeps the screen awake for up to 10 minutes while waiting. The phone's ID is also available as QR code and text under "Show my device ID".
3. When the awaited trusted computer connects and its only offer stays eligible for one second, Avoska accepts it automatically. The share must be password-free on both sides. The app adds it as receive-only with ignore `*` and an empty selection. Syncthing's Auto Accept flag stays off. Offers for previously removed folders and other offers that need a decision remain as cards with the folder name and offering device.
   - The device was added with the Untrusted device switch on, or it holds the folder encrypted: Accept opens Folder password first. The password is saved with the folder in one step.
   - The device would store the phone's copy encrypted, so it treats the phone as untrusted: the offer explains that the app cannot show such a folder and offers only Ignore.
4. The app opens Files once the accepted folder is in Syncthing's configuration.

Advanced expands to show the Untrusted device switch. Share next to “Needs Syncthing on your computer” opens the system share sheet with the Syncthing downloads link.

Add a device stays open with an explanation if the ID is invalid, belongs to this phone, or belongs to a configured computer with a different trust setting. When Offline mode is on, turn it off before adding a device. While the offer list is empty, "No offer yet?" asks the user to check the connection and the folder share.

The wait screen lists offers from every configured computer and names the source on each card.
Use another ID is available while Syncthing runs. It removes the computer shown on the wait
screen; the screen then follows from the remaining state. In Offline mode, both pairing screens
offer to turn it off.

Pairing screens follow the state, not particular events. On start, on restore, after every
navigation and on every change of the configured computers, their connections, pending
folder offers and configured folders, one rule sets the screen:

- A configured folder: Files, or the folder list if there are several. The pairing screens
  give way, including a Folder password screen of an offer.
- No folder and a computer with a pending offer: Confirm on your computer for that computer,
  where its sole eligible offer is accepted automatically. The computer already shown keeps
  the screen while it offers; otherwise a connected one comes first. Syncthing keeps pending
  offers across restarts, so a restart returns here once Syncthing runs and the app has read
  them. Until then a restored wait screen stays. The Folder password screen of a pending offer
  of any configured computer can stay open above it while the offer still takes a password.
- No folder, computers configured, no offer: Your computers. It lists every configured
  computer as Connected, Connecting… while Syncthing starts, or Offline with when Syncthing
  last saw it, says what to do next, and shows the phone's name and ID with the pairing steps.
  Add another computer opens Add a device above it.
- No folder and no computer: Add a device, with My device ID above it.

The screen the rule sets is the home screen of pairing: it has no back arrow, and Back leaves
the app. Every screen above it stays, in order, while the state still supports it: Add a
device above Your computers, My device ID above Your computers or Add a device, a Folder
password form while its offer is pending and takes a password or, once its Accept was sent,
while that accept decides, and Discovery and relays above
any home screen. A computer added from a pairing screen or from its requests shows up in the
rule's next screen. Every pairing screen, including Folder password and Discovery and relays
opened from pairing, has a Settings action. Settings stays open above the home screen. What
opens from it stays while its folder or computer is configured; until Syncthing's configuration
is read, a folder missing from the startup cache counts as configured unless the phone is
removing it. A computer added there opens its wait screen above Settings once Syncthing's
configuration lists it and the screen it was added on is on top, and Done returns to Settings.
Each of several computers added this way gets its wait screen in turn.

Add a device lists up to five nearby devices with their identicons. Tap an ID to fill the
field, then tap Add device. The app holds a multicast lock for local discovery while this screen is open.

Requests to connect appear in Add a device, My device ID and under Devices in Settings. Add
on a pairing screen adds the computer to pairing, which shows Your computers until it offers a
folder; Add in Settings opens Confirm on your computer above Settings. Ignore tells Syncthing
to ignore future attempts from that computer. On first run, My device ID asks the user to add
the phone in Syncthing and keep the screen open.

When adding a computer from Settings, Confirm on your computer shows that computer's offers
above Done. Accept or ignore each offer on that screen. Done becomes available when the device
connects and returns to Settings. Later offers also appear on Files and the folder list.

Files offers once to bring in other computers through the first trusted paired computer.
It introduces devices that share the folder with it, and they leave when it drops them.
Each introduced device approves the phone once. A device that needs a folder password
is added by hand. The Settings device sheet shows the Introducer switch and, for an
introduced device, the name of its introducer.

### 2. Opening the app

1. The folder list or Files opens at once according to the folder count. Files shows any local copies and a "Connecting" status. A spinner shows while Syncthing starts and reads the list.
2. When at least one device connects, the list refreshes and the status shows how many devices are connected.
3. With no device connected the status is "No computer connected". Downloaded files stay usable, selection stays editable, and Sync and Download are disabled.
4. In offline mode the app does not connect. The status is "Offline mode" with an action to turn it off, and the screen behaves as in step 3.
5. Until a computer of the folder confirms the list on its current connection, the status says how old the stored list is, "List from 2 h ago", in place of "Synced … ago": when a computer of the folder last confirmed it. The app holds a Wi-Fi multicast lock while it is visible, so it hears the computers' announcements, and Syncthing dials the addresses each computer last connected on first.
6. Pulling the list down in Files or the folder list dials the computers that are not connected now, without restarting Syncthing or touching a running transfer, and reads the list again. Where the Changes level does not allow the network, it also starts a Sync of changes once on this network; while roaming it asks first ("Refresh the list while roaming?"). The indicator stays until a computer of the folder sent its list, or for 30 seconds.
7. For an empty listing still waiting for its first index, Files asks the user to connect a computer that shares the folder. With a folder peer connected, it shows progress for up to 30 seconds. After that it shows an empty folder if a browse succeeded, or "The file list is unavailable" if it could not read the list. A failed start or first refresh also shows the unavailable message when there is no listing to show.

A folder offered later by any device appears as a banner on Files and on the folder list.
Accept opens that folder once it is configured.
Tapping the connection status opens a sheet with each computer and advice for connecting.
If Syncthing could not start, the sheet offers Retry. It also offers Discovery and relays when the saved choice is unreadable.

### 3. Browsing and selecting

- With several shared folders the app opens on the folder list. Each row shows the folder name,
  when it was last synced and the device count. Tap a row to open its Files screen. Back at the folder root returns to the list.
- A folder is synced when a run finishes with a computer of that folder connected, its list
  confirmed on that connection, and nothing selected left to download there. The folder list and the Files top bar show "Synced … ago".
- With one folder the app opens straight into Files and the folder root has no back arrow.
  With no folders the app opens pairing as flow 1 sets it.
- The folder list and Files show the same global Sync bar.
- Two tabs: "All files" and "On device". Files opens on On device when Offline mode is on or the phone has no network. The tab label shows the total size of files on the device.
- On device groups files by their parent folder. Each heading shows the path in the share, or the share name for files at its root. The group's Remove action shows its size and confirms the removal of the listed files together. A single journal write deselects the group so startup can finish an interrupted removal.
- Sort by name, size or modification date from the sort menu in the top bar. The app saves the order across folders. The default is name.
- Search from the top bar of Files or the folder list: typing part of a name lists the matching files and folders of every shared folder on All files, or the matching files on the device on On device. Case and accents do not matter. Each result shows its shared folder and path and keeps the switch, tap and menu, with Rename…, Move… and Delete… as its own shared folder allows and the switch guard of a pending change; a folder opens on tap, in its own shared folder. Folders whose index is not read yet are left out with a note; the search waits only when no folder can answer. Back closes the search and shows the folder or the folder list again.
- Each row shows name, size and state. Folders show their total size. A partly selected folder shows how much of the total is selected.
- Each row has a "keep on device" toggle. Toggling a folder applies to everything inside it, including files added to it later.
- File states: not selected, selected and waiting for sync, downloading, on device, update available.
- The bottom bar shows "Turn on what you want on this phone. It downloads by itself." when the selection and local library are empty. While bytes remain to download it shows the pending size. When the selected files are on the phone it says "Everything is on the device". The second line shows free space when Sync is available and can show why Sync is blocked when a network restriction applies.
- An empty All files tab distinguishes a first index wait, Offline mode, a missing folder connection, an unavailable list and a removed folder. A successful empty browse shows "This folder is empty" after an index arrives or after about 30 seconds with a connected folder peer.
- Each row has a menu: Download now (flow 6), Open, Open with, Save to Downloads, Rename…, Move…, Delete…, Details. Only the actions that apply to the file's state are shown. The switch removes a copy from the device (flow 4).
- Changes from the phone, for a file on the phone in its current version (not one with an update available, which the computers would refuse) in a folder that takes them (a trusted computer shares it), with a name that has no control characters and no spaces at its ends, and for a folder whose every file is such a file (its row is On device):
  - Delete… asks "Delete “name”?" and says that the file, or the folder and everything in it, is deleted from this phone and from the computers; Delete queues the delete for every device.
  - Rename… asks for a new name in the same directory; Move… shows the folder's directories, with Up one level, and Move here; a folder cannot move into itself. A name a computer cannot create, or one taken in the destination ignoring case, is refused in the dialog and nothing is overwritten.
  - Each change is sent by the next Sync (flow 5) or automatic sync, before any download. Until a computer has it, the file stays on the phone and its row stays as it is with the change and its state under the name and a greyed switch; its menu offers Cancel deletion, Cancel rename or Cancel move in place of the changes; the On device group's Remove says it waits for a computer; a folder's files likewise, and their cancel cancels the folder's change. A line under the tabs counts every waiting change and opens Pending changes, which lists each with its folder, state and Cancel. A change once confirmed is applied to the phone too: the file or folder is renamed or moved with its selection, or deleted. A folder change that finds something new in the folder on a computer is dropped, and the event log says so.
  - When the queue of changes cannot be read, Files says so and offers Reset changes, which asks first: the changes no computer has are dropped, and files added on the phone stay in the app. Until then nothing is removed from the phone.
- Save to Downloads copies a file on the device to Download/Avoska in the phone's shared storage, where a file manager can open it, for example to install an APK. The copy is the user's own: sync does not track it, and the file in Avoska stays as it is. A name already taken gets a number, such as "Notes (1).pdf". A message says "Saved to Downloads/Avoska", or that the file could not be saved.
- Selection changes are saved at once. Newly selected files download by themselves on a network the levels allow (flow 5a); Download now in the bar starts them at once.

### 4. Deselecting

- A file that is not on the device: deselected at once.
- A file or folder that is on the device: the app asks to confirm deleting the local copy and shows the size it frees. On confirmation the copy is deleted at once.
- Partial downloads of deselected files are deleted too, without asking. A running Sync drops the file and goes on with the rest; a Download now of that file ends. Nothing comes back by itself: a restarted or resumed transfer leaves deselected files alone.
- A deletion that fails is retried at the next start, and the app says so.

### 5. Sync

The bottom bar shows only when there is work: the size to download or the number of changes to send, a line on what waits or why, and one small tonal button (36 dp, 48 dp to touch): Download now, Send now when only changes wait, or Try again after a failure. Before anything is chosen it shows the hint to turn on what to keep. The button starts the sync of selected content (flow 5a) at once in a user-initiated data transfer (UIDT) job on any network; the job has no app-imposed 10-minute limit. Where the work waits for its network, the button asks first: "Download 3.5 GB over mobile data?" (or while roaming, or over the internet for Local only; "Send changes over mobile data?" for changes alone), "This runs once on the current network. The setting stays as it is.", with Change setting, Cancel and Download. The answer holds for that Sync on the current network only. With no network the button is disabled and the bar says why.

1. The user presses Download now. On first use the app asks for the notification permission, unless an automatic sync already did. If it is refused, sync still runs, and the app explains that progress is visible only in the app.
2. If the pending download exceeds free space after counting staged bytes, sync does not start and the app says how much is missing.
3. The bottom bar becomes a progress bar with downloaded and total size, plus Pause and Stop. Rows show per-file progress. The bar and notification show the estimated time left after five seconds of rate measurement. The estimate smooths short changes in speed and disappears after 15 seconds without progress.
4. The user may leave the app. Sync continues.
5. On completion the bar returns to idle. The notification shows “Sync finished” for about 3 seconds while the app is visible. If Sync finishes in the background, the notification disappears after 30 seconds or when Avoska opens.

Without any network Sync pauses with “Waiting for an allowed network” and goes on when a network returns. If the network changes to one the levels do not allow, Sync ends without a message, and the automatic runs (flow 5a) take its work; the bar offers Download now again. Large files that wait while changes may go are left for their network, and the bar names their level ("Large files download on Wi-Fi").

Files that changed on other devices and are selected on the phone are downloaded again in the same sync.

An explicit deletion from another device hides the local copy. If a new name has the same hash and size during the session, the app moves the copy and keeps it selected if its old path was selected. Unmatched copies are removed when Syncthing stops.

### 5a. Automatic sync

Everything selected downloads without pressing Download now: newly selected files, files that failed earlier, new files in selected folders and new versions of files on the device.

1. When the app refreshes the list with a computer connected and something selected is not on the device, it queues WorkManager work. Only folders shared with a connected computer count. The work waits for the network the Changes level allows (any network for Local only, where the run looks for a computer itself), and for battery and storage to be above their low thresholds. The first such work asks for the notification permission.
2. The download continues after the app is closed. WorkManager can resume it across runs of about 10 minutes and after a network interruption. Large files wait for their own level. A computer on the same local network or the phone's hotspot is always synced, in a local-only session without mobile data. A run paused for its network says “Waiting for an allowed network” in the app, without a notification. Progress appears in each downloading row, in the bar like a Sync while the app is open, and in the notification.
3. Sync or Download now while the automatic sync works takes over; partial downloads are reused. When it ends with selected content left, the automatic sync is queued again, also with the app closed.
4. Stop ends it and its continuation; nothing starts by itself until the app opens again, the user starts a transfer, or the next background period. A sync or download the user paused stays paused until Resume, Stop or another transfer the user starts, also after the app restarts and when a period is due. With Background sync off nothing runs with the app closed.

Background sync checks for changes without opening the app, while the Background sync switch (flow 9) is on:

5. On charge, at most once an hour after the last probe, a check listens up to 10 seconds for a paired computer on the local network without starting Syncthing; a computer heard gets a local-only run of changes and large files. With none and 4 hours since the last finished sync, the run uses the internet on the networks the levels allow, first on the network the phone is on, then waiting for the Changes level's. Android decides when charging counts. A run on charge has up to 25 minutes, 9 minutes from the first time Android stops one for its time limit. On battery, 12 hours after the last finished sync, a run probes first and then uses the internet per the levels. A run waiting for its network gives way to the next check's run. A run that ends before its first pass on a network that meets its constraints ends until the next check; one that loses its network during a pass goes on when it returns; a local-only run on charge with no network waits for any and gives way to a run that may use the internet. From 24 hours a daily tick starts an expedited run of changes only; from 72 hours it also shows "Not synced for 3 days" with Sync now. Each finished sync starts these times again. Android may run them later. A check does nothing while nothing is selected and no change waits.
6. A run starts Syncthing and waits up to 2 minutes (1 minute for the daily expedited run), the start included, for a paired computer to connect and send its changes: once a computer's cluster configuration arrived on its present connection and no index arrived from it for 5 seconds, the run plans from that index; with several computers the first one is enough. With no computer connected after 2 minutes the run ends; a computer still sending its index by then is used as it is, and with a computer that sent none the run downloads the files it already knows. A run in which no computer sent its list is not a finished sync. With Background sync on it gets one more try 15 minutes later, also with the app closed; on charge the hourly check comes instead. The run downloads from the folders whose computers are connected and leaves the others, and a folder whose computers had nothing to send for 5 minutes, to a later run. When that computer is still connected, the files left get one more try 15 minutes later, also with the app closed. The app offers them at once when it opens, more is selected or another folder has files to fetch.
7. Android stops plain background work after about 10 minutes. At the end of its budget a run with work left stops its batch, keeps the partial downloads and queues a continuation with the same constraints, which starts at once and leaves the folders whose computers had nothing to send. A stop for a constraint (unplugged, network left) keeps WorkManager's own retry. When the process of a run dies, Android may restart that run soon; a delayed retry also starts it again, 15 minutes after the run's start at the earliest. Either reuses its partial downloads.
8. While a run downloads, the notification shows files and size done of the total, refreshed every 2 seconds, with Stop. A run that finds nothing to download shows nothing.
9. When the user restricted Avoska's background use in Android, no period runs. Leaving the app with selected files waiting and no transfer running shows “Update waiting”; Sync now opens the app and starts a Sync. On a network where that Sync could not start, the notice is not shown.

### 6. Downloading one file

- Download now on a file or folder selects it and downloads it at once, on any network and whatever the levels say. Where its content would wait for its network (a large file, or a folder), it asks first, as the bar does.
- Tapping a file that is not on the device starts its download on an unmetered network. On a metered network or when the network type is unknown, a dialog shows the size and asks first. If the file size changes, the dialog asks again with the updated size. While it downloads, “Downloading… opens when ready” offers Cancel, which stops that file’s download and clears its selection. The file opens when the download finishes while its Files screen is still visible.
- Download now also uses a UIDT job: same progress bar, notification, Pause and Stop, and it continues after the app is minimized.
- A completed Download now shows the same “Sync finished” notification as Sync.
- Nothing else that is selected is downloaded.

### 6a. Adding a file from another app

Avoska is a share target for one file or several, of any type, from any app (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`); text shared without a file is saved as a `.txt` file.

1. Add to Avoska opens over the sharing app. It waits for the file list, then shows the folder (a menu when several folders take files), the directories of the current directory with Up one level, and a name field per item, filled with the name the sharing app gives. A folder takes files when a trusted computer shares it; a folder shared only with untrusted devices does not. In Offline mode the screen asks to turn it off in Avoska first.
2. A name a computer cannot create (control characters, `/ \ : * ? " < > |`, a dot or a space at its end, a space at its start, a reserved device name) is refused under its field. So is a name taken by a file or directory in the chosen directory, ignoring case, by a queued change, or by another item of the share: the user picks another name; nothing is overwritten. Add stays off until every name can be used; it is refused when the phone has no room for the files.
3. Add queues the items as new files and copies them into the app one at a time, away from the main thread; the screen shows each copy's progress, then "Copied, waiting to be sent", and Done returns to the sharing app. Add first opens every shared item, so the copies go on after the screen is left and Android has ended the sharing app's read permission; the screen cannot be left until they are open, and an item that cannot be opened is said on the screen and nothing is added. A copy that fails is dropped and stays as a row of its directory and on Pending changes as "could not copy" until Dismiss; one that a stop of the app interrupted is dropped.
4. Each copied file asks for a Sync (flow 5), which sends changes from the phone before any download, on the networks the Changes level allows, or once after the user confirms, with the same job, notification, Pause and Stop. Meanwhile the Sync bar and the notification say "Sending changes from the phone" with the number of changes left. The bar offers Send now while changes wait, also with nothing to download, and an automatic sync (flow 5a) sends them too.
5. Until a computer has the file, Files shows it as a row of its directory, with the switch on and greyed: copying with its percentage, or "sent with the next Sync", and Cancel adding in its menu. Pending changes lists it too, with Cancel. Once a computer has it, the file is in the folder's list as a selected file on the phone.

### 7. Notification

| State | Content | Actions |
|---|---|---|
| Running | Progress bar, downloaded and total size. An automatic sync shows files and size done of the total. | Pause and Stop; an automatic sync has Stop |
| Paused | “Sync paused”, with progress. An automatic sync paused by the network shows none. | Resume for a user-started transfer, Stop |
| Finished | “Sync finished” and the number of files. Visible for about 3 seconds when Avoska is on screen. A background notification disappears after 30 seconds or when the app opens. | Tap opens the app |
| Failed | Connection lost, out of space, or “Sync failed”. An automatic sync reports only out of space. | Tap opens the app |

Tapping the notification opens Files. Stop removes the notification. Pause and Stop keep partial downloads. When a Pause or Stop cannot be saved, the download goes on and the app says so: in Files or the folder list, or in a short message after the notification's action.

If every device that shares a folder with files left stays disconnected for 10 minutes, or 5 in an automatic sync, the transfer stops and the notification reports connection lost. WorkManager retries an automatic sync later, without a notification.

### 8. Opening a file

- A video on the device: tap plays it full screen in the built-in player, from where it stopped last time, or from the beginning after it was watched to the end. Controls: play and pause, 10 seconds back and forward, the time bar, subtitles, audio track and speed. A double tap on the left or right third of the video seeks 5 seconds back or forward; each further quick tap there seeks 10 seconds more. Back closes the player and stops the video. While the controls show, Android's status and navigation bars show too, so the system Back, Home and Recents or the gesture bar work; when the controls hide, the player is full screen again.
- Playback goes on with the screen off and after Home. A media notification has play and pause and returns to the player. With "Keep playing with the screen off" turned off in Settings, the video pauses when the screen turns off.
- The phone cannot decode the video, or only its picture or sound: the player says so and offers Open with. A video that still plays in part keeps playing, and the message can be closed.
- Any other file on the device: tap opens it in an external app through `FileProvider`. If several apps can open it, the system chooser appears. Open with in the file menu does this for a video too.
- An app package (`.apk`), by tap or Open with: it opens in Android's package installer. Until the user allows Avoska to install apps, a dialog asks for it, and Open Settings shows Android's "Install unknown apps" screen for Avoska. Back from it with installs allowed, the installer opens; otherwise nothing more happens, and Open tries again. If Android closed Avoska meanwhile, the user taps the file again. Open with asks too instead of showing the chooser, because the installer picked there without the permission closes without a word.
- No app can open it: the app says so. For video it suggests installing VLC: a dialog opens VLC's store page, or VLC's web page when no store app is installed, or shows the address with Copy when neither opens.
- Subtitle files next to a video with the same base name show in the built-in player: the one in the phone's language, or else the first. The subtitles button switches between them or turns them off. They are also passed to an external player. VLC 3.7.2 does not show them.
- A file not on the device: tap downloads it and then opens it (flow 6).
- An outdated file on the device opens as is.

### 9. Settings

- Tap a device row to see its full selectable ID, connection or password state, and Remove
  device. Confirming keeps its folders and their data on the phone. Device removal requires
  a running Syncthing session. If Syncthing cannot save the removal, the app says so and
  the list shows Syncthing's running configuration.
- Tap a folder row to see its ID, connected and total device counts, and the space its copies
  and staged parts use. Open goes to the folder. Remove folder asks for confirmation with
  the amount to delete when it can be calculated. If that amount changes before confirmation,
  the app asks again. Removal hides the folder, clears its selection,
  stops its active transfer and deletes its copies, staged parts and catalogue entries. Local
  cleanup works in Offline mode. A journal finishes interrupted cleanup, including removal from
  Syncthing's configuration and deletion of the folder directory when a session starts again.
  Removing the last folder opens the wait screen if a computer remains, or Add a device otherwise.
  The computer can offer the folder again when it reconnects. That offer needs manual acceptance.
- This phone's device ID is available as a QR code and text. Share includes a line explaining where to paste the ID in Syncthing.
- Sync changes on and Download large files on: Local only (same network or hotspot), Wi-Fi (or another unlimited network), Wi-Fi + mobile (not while roaming), Everywhere (including roaming). Defaults: changes on Wi-Fi + mobile, large files on Wi-Fi; large files never wider than changes, so lowering changes lowers them. Large file size: 1, 5 (default), 20 or 100 MB. They apply to Sync, automatic sync and background sync.
- Background sync: a switch, on by default, with the hint “Syncs with Avoska closed: on charge, and every 12 hours otherwise”. Off cancels the background checks (flow 5a) with their waiting and running downloads; automatic sync while the app refreshes the list stays.
- Discovery and relays: Public servers (default), Off, or Your servers with lists of discovery, relay and STUN servers, up to eight each; redirects from your servers are followed. Public servers can show the addresses it uses, collapsed by default, to select, copy or open in the browser. Save checks them and confirms with "Saved"; with a transfer running the change waits for it to end. Leaving with changes not saved asks whether to discard them.
- Untrusted devices: the row says Untrusted device. Its sheet provides Folder password when a shared folder uses or needs it. A password problem shows in the row and as a banner on Files: Wrong folder password, Folder password needed, or Holds no encrypted data. Folder password never shows the stored password; typing replaces it, and a Show button reveals what is typed. After Save, the form shows Saved when Syncthing saves the password. A later password problem appears in the device row and on Files.
- Offline mode: a toggle. When on, the app uses no network.
- Storage shows space used by downloaded files and free space. It opens On device sorted by size, via the folder list when several folders are configured.
- Data used: approximate data received and sent while syncing, for this month and earlier months, over the local network and over the internet. Every 10 minutes during a transfer and when it ends, the app adds the growth of Syncthing's per-connection byte counters; relayed connections count as internet, connections Syncthing marks as LAN as local network.
- Video: "Keep playing with the screen off", on by default.
- Back up to Google: a switch, on by default. Android's backup keeps the computers, folders and settings, and this phone's ID. After a reinstall on the same phone everything comes back under the same ID and no computer has to accept it again; a folder with a password asks for it once. On another phone, or after a factory reset, the phone gets a new ID.
- Save backup…: writes a file with the computers, folders, selection and settings. With Include this phone's ID and folder passwords it also holds those and needs a password. Changes not sent yet are not in it. The ID and the folder passwords come from Syncthing, so with a folder password the dialog asks to turn Offline mode off first.
- Restore from backup…, also on the first screen: checks the whole file, then asks what to restore. A wrong password or a damaged file changes nothing. If the file holds an ID, the user chooses which one the phone has. Keep the previous ID is for a user who knows that no other phone uses it, because two phones with one ID keep disconnecting each other: the computers then connect without a question, computers already on the phone have to accept it again, and a running sync finishes before the phone changes its ID. The other choice restores everything else in the file, folder passwords included, and each added computer accepts the phone once. An ID that is damaged or belongs to one of the phone's computers is not offered; the dialog says that the phone keeps its own.
- About: version, open-source licences, View report and Send diagnostics, and View log: recent sync, automatic sync, connection and pairing events with their time and the reason of each error, newest first. For automatic sync this includes runs that did not start, left files for later or were stopped by Android.

Permissions are requested at the moment they are needed, following Android guidance: camera on Scan, notifications on the first download of selected content, automatic or with Sync, or the first Download now.

## Open questions

None.
