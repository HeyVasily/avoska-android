---
title: Setup sync on any network
priority: P1
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/transfer/OneTimeAllowance.kt, app/src/main/java/app/avoska/AppContainer.kt, docs/decisions.md, docs/flows.md, docs/ui.md]
---

## Goal
While the user sets Avoska up, the first file list arrives on whatever network the phone is on.

- While Add a device or Connect folder is open and Avoska is visible, the Changes class (file list, deletes, files up to the large file size) may go on the current network, roaming included. No network-specific question.
- Large files follow "Download large files on" as usual.
- Background runs never get this exception. It ends when the setup screens close or the app leaves the foreground.

## Steps
- [ ] Drop the roaming exclusion from the pairing hold; keep it foreground-only and user-run-only.
- [ ] Update decisions.md, flows.md and ui.md.
- [ ] Tests: the hold applies while roaming on setup screens, not to background runs, not to large files, and is released on close and on leaving the foreground.
- [ ] Unit tests and `bash dev/check.sh` pass; PairingRecoveryTest and AppNavigationTest green in CI.

## Done
- Nothing yet.

## Next
Implement the first step.
