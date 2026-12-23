---
title: Drive the end-to-end screens with UI Automator
priority: P1
assignee: agent
depends_on: []
touches: [dev/e2e, dev/e2e-emulator.sh, dev/lint-e2e.sh, app/src/androidTest, settings.gradle.kts, .github/workflows/e2e-device.yml, docs/verification.md, docs/ci.md, docs/decisions.md]
---

## Goal
The end-to-end test finds, waits for, scrolls to and taps screen elements with UI Automator, Google's framework for tests that leave the app. Python keeps what runs outside the phone: the Syncthing peer, the network, process kills and the order of the steps. Today `dev/e2e/ui.py` parses `uiautomator dump` and taps coordinates through adb.

## Steps
- [x] Pilot: a separate test APK with UI Automator, and the first pairing scenario moved to it. It must survive the app being killed, restarted and sent to the background, and adb commands running next to it.
- [ ] Compare the pilot with the current scenario: code size, run time and repeated CI runs. If it is neither simpler nor steadier, record that in decisions.md and stop.
- [ ] Move the remaining screen steps and delete `dev/e2e/ui.py`.
- [ ] Move scenarios that check only screens, such as Settings during the first run, to the instrumented tests. List each moved check and its new test, so no coverage is lost.
- [ ] Remove the navigation bar check if the device profile makes it unnecessary: the fault came from resizing the display at run time.
- [ ] Record the split between Python and UI Automator in decisions.md; update verification.md and ci.md.
- [ ] `bash dev/check.sh` and the Emulator workflow with repeats green; independent review.

Out of scope: the Resilience suite, which hardly uses the screen.

## Done
- The `:e2e` module is a self-instrumenting APK with UI Automator 2.4.1. `dev/e2e/screen.py` runs one step at a time with `am instrument`, and `Scenario.pair` uses it for its screens. Every other scenario uses `dev/e2e/ui.py`, in the same run.
- A waiting step survives three kills of the app (`kill -9` in the background, `am force-stop` on screen), Home and adb commands beside it, and finishes after the app restarts. `uiautomator dump` answers nothing while a step runs and works again after it, also after a step that failed or was cut off.
- Comparison on a local API 36 emulator, old and new in turn:

| | `dev/e2e/ui.py` | UI Automator |
|---|---|---|
| Non-blank lines for the moved screens | 104 of Python | 59 of Python, 88 of Kotlin, 41 of module setup |
| Moved steps, median | 199 s | 30 s |
| Whole pairing, median | 298 s | 121 s |
| Passed | 10 of 10 | 10 of 10 |
| Build and APK | none | about 30 more Gradle tasks, a few seconds; 5 MB |

- The moved steps take about 43 s in CI with `ui.py`, where a dump takes about 2 s instead of 8 s, so CI gains less.
- A key pressed while the keyboard starts is lost, and UI Automator is fast enough to hit that: one of three pairings failed until the step filled the field without focus and tapped Add device. The pairing scenarios on `ui.py` still cover Done on the keyboard.
- `dev/resilience/scale.py` also uses `ui.py`, so deleting that file needs the scale test moved too.

## Next
Decide whether to go on: UI Automator is much faster, but neither simpler nor measurably steadier. CI has not run the pilot yet.
