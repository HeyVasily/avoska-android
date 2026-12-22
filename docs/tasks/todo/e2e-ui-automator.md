---
title: Drive the end-to-end screens with UI Automator
priority: P1
assignee: agent
depends_on: []
touches: [dev/e2e, dev/e2e-emulator.sh, dev/lint-e2e.sh, app/src/androidTest, settings.gradle.kts, .github/workflows/e2e-device.yml, docs/verification.md, docs/ci.md, docs/decisions.md]
---

Start after the next release.

## Goal
The end-to-end test finds, waits for, scrolls to and taps screen elements with UI Automator, Google's framework for tests that leave the app. Python keeps what runs outside the phone: the Syncthing peer, the network, process kills and the order of the steps. Today `dev/e2e/ui.py` parses `uiautomator dump` and taps coordinates through adb.

## Steps
- [ ] Pilot: a separate test APK with UI Automator, and the first pairing scenario moved to it. It must survive the app being killed, restarted and sent to the background, and adb commands running next to it.
- [ ] Compare the pilot with the current scenario: code size, run time and repeated CI runs. If it is neither simpler nor steadier, record that in decisions.md and stop.
- [ ] Move the remaining screen steps and delete `dev/e2e/ui.py`.
- [ ] Move scenarios that check only screens, such as Settings during the first run, to the instrumented tests. List each moved check and its new test, so no coverage is lost.
- [ ] Remove the navigation bar check if the device profile makes it unnecessary: the fault came from resizing the display at run time.
- [ ] Record the split between Python and UI Automator in decisions.md; update verification.md and ci.md.
- [ ] `bash dev/check.sh` and the Emulator workflow with repeats green; independent review.

Out of scope: the Resilience suite, which hardly uses the screen.

## Done

## Next
The pilot, after the release.
