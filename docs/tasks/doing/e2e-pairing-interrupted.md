---
title: End-to-end interrupted pairing
priority: P0
assignee: agent
depends_on: []
touches: ["dev/e2e/**", "dev/e2e-emulator.sh", ".github/workflows/e2e-device.yml", ".github/workflows/emulator.yml", "docs/verification.md", "docs/ci.md"]
---

## Goal
The end-to-end run pairs the app with a real Syncthing peer through interrupted paths and proves the user is never stuck: in every path the app reaches the folder's file list and a file arrives.

## Steps
- [ ] Scenario "leave and confirm later": add the computer, leave the wait screen (Back to Add a device, and Home), then accept the phone and share the folder on the peer; the app reaches Files by itself and the file downloads.
- [ ] Scenario "restart while pending": the peer offers the folder while the app process is killed; on the next start the app reaches Files.
- [ ] Scenario "Settings during first run": from each first-run screen Settings opens and shows the computer.
- [ ] Scenarios run in the existing Emulator end-to-end job (pull request dispatch, twice-daily master schedule) within its time budget; record the added time.

## Done
- The Syncthing harness runs fresh pairing fixtures for Back, Home, Back and Home, process death, and Settings. It records each outcome and the added run time.

## Next
Run the host checks and dispatch Emulator on the branch. Verify the existing scenarios and identify each interrupted pairing outcome on the app before the first-run navigation fix.
