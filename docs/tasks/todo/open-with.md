---
title: Open a file with a chosen app
priority: P1
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/, app/src/main/res/, app/src/test/, app/src/androidTest/, docs/]
---
## Goal
The user can open any downloaded file in any app on the phone that handles its type, for example a video in VLC.
## Steps
- [ ] The file's ⋮ menu has "Open with", which shows the Android app chooser every time (no remembered default), with the same read grant and subtitle ClipData as the normal open.
- [ ] Without a matching app, the same VLC offer as the normal open.
- [ ] Check: a Compose test of the menu item; the VLC end-to-end stage opens the video through "Open with".
## Done
## Next
