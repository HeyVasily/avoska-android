---
title: End-to-end interrupted pairing
priority: P0
assignee: agent
depends_on: []
touches: ["dev/e2e/**", "dev/e2e-emulator.sh", "dev/resilience/peer.py", ".github/workflows/e2e-device.yml", ".github/workflows/emulator.yml", "docs/verification.md", "docs/ci.md"]
---

## Goal
The end-to-end run pairs the app with a real Syncthing peer through interrupted paths and proves the user is never stuck: in every path the app reaches the folder's file list and a file arrives.

## Steps
- [ ] Scenario "leave and confirm later": add the computer and leave Your computers with Back or Home. Accept the phone and share the folder on the peer, then reopen the app and verify Files and the download.
- [ ] Scenario "restart while pending": the peer offers the folder while the app process is killed; on the next start the app reaches Files.
- [ ] Scenario "Settings during first run": from each first-run screen Settings opens and shows the computer.
- [ ] Scenario "two computers": with both computers paired, a cold start with only the second online and sharing reaches Files. With both stopped, Your computers shows both offline and starting only the second leads to Files. Verify the downloaded bytes in both cases.
- [ ] Scenarios run in the existing Emulator end-to-end job (pull request dispatch, twice-daily master schedule) within its time budget; record the added time.

## Done
- Emulator reproduced the Back and Settings defects before the navigation fix. The harness now follows Your computers and uses two real peers for the cold-start and offline cases.
- On the rebased app, Back, Home, process death, and both two-computer cases passed on 4 KB and 16 KB pages. Settings opened from four screens. Folder password has no Settings action, and four instrumented PairingRecoveryTest cases still expect the previous navigation. [Emulator evidence](https://github.com/HeyVasily/avoska-android/actions/runs/49158553874)
- The 4 KB saved-share run exposed a focus race after force-stop in the existing Offline mode check. The harness now waits for launcher focus before relaunching. [Emulator evidence](https://github.com/HeyVasily/avoska-android/actions/runs/49158907981)

## Next
Verify both page sizes with the launcher-focus wait and the second computer's saved share. The app changes for Folder password Settings and the instrumented recovery tests remain with the app owner.
