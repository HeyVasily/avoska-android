---
title: Setup sync on any network
priority: P1
assignee: agent
depends_on: []
touches: [app/src/main/java/app/avoska/engine/OneTimeAllowance.kt, app/src/test/java/app/avoska/engine/OneTimeAllowanceTest.kt, docs/decisions.md, docs/design/flows.md, docs/design/ui.md]
---

## Goal
While the user sets Avoska up, the first file list arrives on whatever network the phone is on.

- While Add a device or Connect folder is open and Avoska is visible, the Changes class (file list, deletes, files up to the large file size) may go on the current network, roaming included. No network-specific question.
- Large files follow "Download large files on" as usual.
- Background runs never get this exception. It ends when the setup screens close or the app leaves the foreground.

## Steps
- [x] Drop the roaming exclusion from the pairing hold; keep it foreground-only and user-run-only.
- [x] Update decisions.md, flows.md and ui.md.
- [x] Tests: the hold applies while roaming on setup screens, not to background runs, not to large files, and is released on close and on leaving the foreground.
- [x] Unit tests and `bash dev/check.sh` pass.
- [ ] PairingRecoveryTest and AppNavigationTest green in CI (Emulator workflow on the pushed head).

## Done
- `OneTimeAllowance.override` gives the setup screens' hold Changes on any network, roaming included, while Avoska is visible; automatic runs (`SyncKind.UPDATE`) and large files are unchanged. `AppContainer.kt` needed no change.
- `OneTimeAllowanceTest.aScreensHoldAllowsChangesOnAnyNetworkOnlyWhileAvoskaIsOnScreen` covers roaming, the automatic run, large files, leaving the foreground and closing the screens.
- decisions.md (Network levels), design/flows.md and design/ui.md describe the rule.
- Focused unit tests (OneTimeAllowanceTest, NetworkLevelsTest, TransfersTest) and `bash dev/check.sh` pass locally.

## Next
Push the branch, open the PR and run the Emulator workflow for PairingRecoveryTest and AppNavigationTest.
