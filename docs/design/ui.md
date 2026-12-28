# Visual style and control layout

Status: approved by the user on 2026-11-14.

## Mockups

Standalone HTML files in [mockups/](mockups/), each showing three screens in the light theme and the same three in the dark theme. Open them in a browser. UI text, file names and sizes in them are examples.

| File | Screens |
|---|---|
| `files.html` | All files, On device tab, syncing |
| `files-states.html` | File menu, remove confirmation, offline mode |
| `settings.html` | Settings, network levels, my device ID |
| `first-launch.html` | An earlier Add device and folder offer, notification states |

## Style

- Plain Material 3 with standard components.
- Light and dark themes, both required on every screen. The app follows the system theme.
- One accent colour (blue in the mockups). File state is shown by text under the file name, with colour as a second cue.

## Motion

Screens change with Material's shared axis Z, shortened to 220 ms. Opening a screen, such as a
folder, zooms in: the old screen fades out in the first 70 ms while growing slightly, and the new
one fades in while growing from 92 %. Back is the mirror and zooms out. The predictive back gesture
shrinks the screen over the one beneath as the finger moves, and fades it out in the second half.
Otherwise the two screens never show through each other. The system's Remove animations setting
turns the motion off. A parent folder keeps its scroll position and list on return.

## Folder list

With several shared folders, Avoska opens a list with a folder icon, name, "Synced … ago" (or
"List from … ago", as on Files) and device count on each row. Its top bar shows the app name, connection state, Search and Settings. The list shares
the offline and offer banners and the global Sync bar with Files.

Search on the folder list opens a search screen of its own: the search field over the "All files"
and "On device" tabs, the results and the Sync bar. It starts on All files, or on On device when
it is opened from the storage list, in Offline mode or without a network. Back or the field's back arrow returns to
the folder list.

## Files screen

From top to bottom:

1. Top bar: folder name, the status line with a small chevron, under it "Synced … ago", or "List from … ago" while no computer of the folder has confirmed the list on its current connection, then Search, Sort and Settings. The back arrow appears in a subfolder or when the folder list is beneath Files.
2. Tabs: "All files" and "On device" with the size kept on the device, then the line of pending changes while any waits or a computer asks to connect.
3. File rows: type icon, name, size and state, a "keep on device" switch, a menu button.
4. Bottom bar: size waiting for download, free space and Sync. With no selection or local copies it says "Turn on what you want on this phone. It downloads by itself." During a sync, started with Sync or by itself, it shows progress, Pause and Stop. While the sync sends changes from the phone, it says "Sending changes from the phone" over the number of changes left; until it has files to download, "Starting sync…".

The status line is green with nothing to solve, "2 of 3 connected", and counts the computers of
the folder; on the folder list, every computer. When something holds the sync back it names the
first reason instead, in the warning colour: "Waiting for Wi-Fi", "No computer found", "Folder is
paused", "Not enough space", "Sync failed". "Offline mode" and "Connecting…" are grey. The title and
the status are one touch target that opens a sheet: the reason as a headline, one or two sentences,
one button that solves it or leads there, then every computer with "Connected", "Last seen 3 h ago",
"Never connected", "Not accepted yet" or its password problem. While Background sync is off, or
Android limits Avoska in the background, a last row says that files sync while Avoska is open and
opens that setting. The sheet scrolls when it does not fit. Which reason shows first is in
[flows.md](flows.md#2-opening-the-app).

Below 1.5 times the usual text size the top bar grows with its lines, and the status and the age take
up to three lines where the buttons leave them too little room.

The detail line of the Sync bar uses the words of the status line and opens the same sheet. It says
more where it has room: "1.8 GB more space needed", "No computer could send a file". Large files
that wait for their network are named only there.

The top bar, banners and tabs form one header that scrolls away as the file list scrolls down
and comes back as soon as it scrolls up; a fling takes it fully away or back. A drag on the
header moves it too, so a long header, such as several banners in landscape, can be pushed
away. The status bar area stays covered. The header stays while the list is too short to
scroll, in search, and over a message.

With text at 1.5 times its size or larger, the connection status takes one line of its own under
the title and the title stays on one line, smaller if it needs that and then cut short, the On device tab leaves out the size, and the transfer bar has
less space around it, so a 320 dp screen with text at twice its size still shows a
whole file row while a sync runs. The status line has 48 dp there, and the sheet has the age.

Pulling the list down, on either tab or on a message such as "Connect …", shows Material's pull to
refresh indicator under the tabs until a computer of the folder sent its list, or for 30 seconds. The
folder list has the same gesture under its top bar. Search has none.

Sort opens a menu headed "Sort by" with Name, Size and Date; the chosen order has a check mark.

Search replaces the top bar with a back arrow, a "Search files" field with the keyboard open, Clear once text is typed, and Sort. The tabs stay under it and choose what is searched. Every shared folder is searched, whichever screen the search starts on. Results are file rows with their place in the secondary colour under the name: the shared folder's label, "Movies" at its root and "Movies · Series / Season 1" below it. While some folders cannot be searched yet, a line above the results says "Some folders are not searched yet". With no match the list says "No files match “…”". Back closes the search.

Each tab has half the width. The label is centred and can wrap within its tab. The Sync bar
puts the buttons below the text when the row is too narrow. Offline, offer and password
banners also move their actions below the message when space runs short.

An empty All files tab shows a spinner while Syncthing starts or while a connected computer's
first index is due. Without a connected folder peer, it asks the user to connect that computer.
Offline mode, an unavailable list and a removed folder each have their own message.
A successful empty browse shows "This folder is empty" after an index arrives or 30 seconds with a connected folder peer.

Row menu actions are Download now, Open, Open with, Share…, Save to Downloads, Rename…, Move…, Delete…, the cancel of a change and Details.
Open, Open with, Share… and Save to Downloads appear for files with a copy on the device. Rename…, Move… and
Delete… appear for such files, and for folders shown On device, in a folder that takes changes from
the phone, unless the file or something in the folder has a change no computer has confirmed or its
name has control characters or spaces at its ends. A folder's Delete… says that the folder and
everything in it are deleted; its Move… does not list the folder itself. The
switch removes a copy from the device; the On device group keeps its Remove. The menu scrolls when its
lines do not fit, as on a small screen with large text.

A change from the phone that no computer has confirmed shows in its row. The row keeps its name
and its switch is greyed; under the name, what happens takes the place of the size, cut in the middle
when the names are long ("Deleting everywhere", "Renaming to …", "Moving to Movies / Courses"), and
the state follows in the accent colour: "sent with the next Sync", "sent", "copying… 40%", or in the error colour "could
not copy" and "not sent: not enough space", "not sent: not confirmed" or "not sent: storage error"
after a failed try. A file inside a folder with such a change says "Deleting with Series",
"Renaming with Series" or "Moving with Series". A file added from another app is a row of its
directory before any computer has it, with the switch on and greyed and "Adding from this phone";
a tap opens its menu. Once the tab lists that name, also in another case, its listed row shows the change. On the
On device tab, a group of added files alone has no Remove. The menu has Cancel deletion, Cancel rename, Cancel move or Cancel adding
where Rename…, Move… and Delete… were, Dismiss for a failed copy, and none once a computer has
the change; a file inside a changed folder cancels the folder's change.

While any change waits, a single line under the tabs, and at the top of the folder list, counts
every folder's changes: "3 changes wait for the next Sync" when all are in one state, or a count
per state, such as "1 sent · 1 waits for the next Sync", with a chevron. Changes that were not sent
come first, "1 not sent · 2 wait for the next Sync", in the error colour. Tapping it opens Pending
changes in a container transform: the line grows into the screen, and Back, also the predictive
gesture, shrinks the screen into the line. Pending changes lists every change, a failed copy first and then those not sent:
the change on up to two lines ("Renaming A to B"), its folder and directory ("Movies · Series"), its
state, and Cancel or Dismiss. The state of a change that was not sent has the whole reason: "not sent: 3.1 GB of free space needed, 1.2 GB is free". With nothing left it says "No change from this phone waits for a
computer."; while the queue cannot be read it says so instead of listing. An unreadable queue of
changes shows a banner with Reset changes on Files, which asks first, in place of the line. After the selection was lost, a banner on Files and on the
folder list says that the files on the phone stay and asks to turn on what else to keep; Done ends it.
The top bar, banners, tabs and the line share the screen
background, so the list never shows between them.

While a computer asks to connect, the line stands out in the primary container colour and says "1
computer wants to connect" in semibold, over the count of changes if any waits. Pending changes then
has the question on top, a card in the same colour: "“Office PC” wants to connect", "Its device ID
starts with MFZWI3D. Add it only if this is your computer.", Ignore and a filled Add, which wrap at
large text. A name has at most 64 characters.

Folder rows show the full size. A partly selected folder shows “2.9 of 8.4 GB selected”.
Files with an older local copy show “Update available” in the row and details.

Tapping a remote file starts its download on an unmetered network. On a metered or unknown network, the confirmation dialog shows the file size. A change in size requires confirmation again. The download message offers Cancel until the file is ready to open.

Tapping a row opens the file, a video in the built-in player, or downloads and then opens it if it is not on the device.

“Sync finished” shows for about 3 seconds when Avoska is on screen. A background completion disappears after 30 seconds or when Avoska opens. Tapping the notification opens Avoska.

An automatic sync's notification reads “Syncing · N%” over “3 of 12 files · 120 of 800 MB”, with Stop. While a sync sends changes from the phone, its notification reads “Sending changes from the phone” over “2 changes left”. The sync bar shows only when there is work, with one small tonal button (Download now, Send now, Try again) beside the size or the number of changes and a line on what waits. Where the levels keep the work off the network, the button first asks “Download 3.5 GB over mobile data?” with Change setting, Cancel and Download; with a send waiting too, “Download 3.5 GB and send 50 MB over mobile data?” with Sync, under a bar that says “3.5 GB to download · 1 change to send”. “Not synced for 3 days” offers Sync now. “Update waiting” says “Android limits Avoska in the background. Tap Sync now to download the selected files.” with Sync now; opening Avoska removes it.

## Other screens

Settings puts the value below its title when the two would exceed the row width.
Background sync and Offline mode are switch rows with a hint, under Sync changes on, Download large files on and Large file size.
The Backup section, before About, has the Back up to Google switch with the date of the last
backup under it, or the reason there is none (no screen lock, backup not encrypted, off), then
Save backup… and Restore from backup…. Save opens a dialog with the switch Include this phone's ID
and folder passwords, off by default, and a password field: optional, or at least 8 characters
with the switch on. It says that a forgotten password cannot be recovered, and warns when changes
are not sent yet. Restore checks the file first, asks for the password of an encrypted one, and
confirms with the computers it adds by name and the number of folders. For a file with a device ID
the dialog adds two choices, neither preselected: Keep the previous ID, where the user vouches
that no other phone uses it, or Keep this phone's ID, which reads Create a new ID on the first screen.
On a phone with computers the first choice adds that they have to accept the phone again. For an ID
that is damaged or belongs to one of the computers there is no choice, only a line that the phone
keeps its own. Restore waits for the choice. While a backup is encrypted or opened, Cancel stops it;
a restore goes on to its end. A save that needs Syncthing for the ID or the folder passwords says
why it cannot: Offline mode, Syncthing is starting or could not start, or a sync has to finish
before a restored ID goes in. After a restore that leaves computers which do not know the phone's
ID, a one-time dialog says each has to accept the phone once, with Show my device ID.
The first screen has Restore from backup… beside Show my device ID.
Reset Avoska… is the last row, after Privacy policy. Its first dialog puts the warning about changes
not sent yet on top, in the error colour, and ends with a Save backup… button; Continue opens the
second, with Reset. Both scroll, and their buttons stay in view on a 320 dp screen with text at twice
its size.
Tapping a device or folder in Settings opens a bottom sheet with the item name, icon, ID and
state. The device ID is selectable. Folder sheets show how much data is on the phone and
have an Open action. Remove opens a confirmation dialog. For a folder, the dialog gives the
amount to delete when known. A device confirmation says its folders stay on the phone.

Your computers without a computer is titled Add a device: an intro line, a filled Scan QR code
button, the ID field with Paste, Advanced, an outlined Add device, nearby computers with Add in
the row, and Restore from backup… and Show my device ID at the bottom. "Needs Syncthing on your
computer" has a Share action for the download link.

With computers, from top to bottom:

- Requests to connect, as the card of Pending changes, and offers that need an answer, as banners
  like on Files.
- "How to approve this phone", a card that opens and closes: the phone's name, its full ID and
  the three steps. It is open while a computer may still have to accept the phone, until the user
  closes it. When a computer is not found it closes, unless the user opened it, so that the card with
  what to check is in view under the rows. While another computer waits for approval it stays open and
  that card stands above it. For someone who has scrolled down by then, nothing above moves.
- Computers, with "2 of 3 ready" at the end of the heading. A row has a computer icon, or the
  identicon and the first seven characters while the name is not known, the state under the name
  in the status colour once connected, and at the end a spinner, a check mark or Try again, then
  the cross. Name and state are one item for a screen reader, and only the count is announced.
  A computer looked for in vain for a minute says "Not found yet", without a network "No network".
- "Check on the computer", a card while a computer is not found yet: it is on and online with
  Syncthing running, its ID starts with the characters shown, this phone is not paused or ignored
  there. "Avoska keeps looking while this screen is open." Look again gives every computer another minute.
- Folders, "added as your computers share them": the label over the names of its computers, a
  check mark or a spinner, and the cross. Under them "Nothing is downloaded until you turn on files
  or folders."
- Add more: Scan another and Paste IDs, which wrap at large text; the report of the last Paste;
  Enter an ID by hand, which opens the field with Advanced; nearby computers.
- A filled button fixed at the bottom: Open files, or a disabled "Waiting for your computers…"
  while there is no folder.

Undo is a snackbar, "3 computers added". The screen does not ask about the network: while it is
open, the file list comes on any network, roaming included. As the home screen it has the Settings
gear and no back arrow; above Files or Settings it has a back arrow and no gear. Files and the
folder list show "1 computer is not ready yet." with Finish setup as a banner.

Requests to connect show the same card on Your computers, My device ID and in the Devices section
in Settings. Files shows the one-time introducer offer as a banner.
A device sheet shows the Introducer switch, the name of the device that introduced it and Rename…,
whose dialog says "The name on this phone. Leave it empty for the computer's own name." Under it is
one line per folder whose offer was ignored, "Stop ignoring “Videos”"; the sheet scrolls when they need it.
On My device ID, Share sends the device ID with the line “In Syncthing choose Add Remote
Device and paste this ID”. Copy copies the ID alone.

Screens without a mockup follow the Sync changes on screen of `settings.html`:

- Discovery and relays: an intro line, three radio rows (Public servers, Off, Your servers) with a hint each. Your servers shows three multi-line fields (Discovery servers, Relays, STUN servers) with "One per line, up to 8" or the problem under each. Save is a filled button, enabled when something changed; under it "Saved" after a successful save, until the next change, and a waiting change says so. With Public servers, a collapsed "Show addresses" row with a chevron follows Save; it expands Syncthing's public discovery, relay pool and STUN addresses, where long-press selects an address, web addresses open in the browser, and each address has a Copy button. Back, from the arrow or the system, with changes not saved asks "Discard changes?" with Discard and Keep editing.
- Open source software: a Settings row under This phone with the subtitle “Components Avoska uses and their licenses” opens a scrollable list of components with their version and license. Each row opens the full license and notices, with a View source link for Syncthing. View source opens the link in a browser or displays a selectable URL.
- Privacy policy: the last row under About, after About and licences, opens the privacy policy page (`docs/privacy.md` on GitHub) in the browser. Without a browser, a message gives its address.
- Folder password: a line naming the device and folder, a hint, a password field with Show or Hide at its end, the save result under it in the status colours, and a filled Save, or Accept when it accepts an offer.
- The scanner: a full-screen CameraX preview under "Point the camera at each device ID QR code in
  turn", then the last result with the count of added computers, and a filled Done. The phone
  vibrates when a computer was added. Results name the ID by its first seven characters, or say
  that the code is this phone's own or not a device ID.
- Files shows a password problem as a banner like the offer banner, with a Fix action.
- Video player: full screen on black in both themes, with Media3's standard controls and one button in the middle: a large round play and pause (112 dp circle, 128 dp touch target; smaller where it would reach the edge thirds, the top bar or the time bar). Back and the file name are at the top and show with the controls or a message that is not closed, under the status bar. The status and navigation bars show with the controls and hide with them; the controls stay clear of both bars and of a display cutout in portrait and landscape, with buttons or gesture navigation. A message about a video the phone cannot fully play is a card in the theme's colours under them, with Open with. When nothing can play, only the name, Back and the card show. Taps at the left or right edge that seek show how far the series has moved so far, such as “−15 s” or “+25 s”, in white over a light shade that bulges from that edge across a third of the video, with a ripple from each tap; it goes 300 ms after the series ends.
- Bar of a video whose player closed: at the bottom of every screen of the app, above Android's navigation and under the transfer bar, on the same surface with a thin line on top. The name on one line in the main text colour, then Pause or Play and a cross, each a 48 dp touch target; the bar is as low as they are. On a phone on its side the transfer bar and this one share one row, three to two, with 8 dp above and below.
- No player for a video opened with Open with: a dialog with Get VLC, and the address with Copy when no app opens it.

## Rejected layouts

Bottom navigation tabs, a selection mode on long-press, a floating Sync button, a sync card at the top, a home dashboard, a separate sync screen.
