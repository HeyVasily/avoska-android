---
title: Player controls with system navigation and a large play button
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/player/
  - app/src/main/res/
  - app/src/debug/java/app/avoska/DebugHooks.kt
  - app/src/androidTest/java/app/avoska/player/
  - dev/screenshots.sh
  - docs/design/
  - docs/decisions.md
---

## Goal
While the player's controls show, Android's navigation (buttons or gesture bar) and status bar show too and the controls stay clear of them; once the controls hide, the player is full screen again. The video itself does not move. The play and pause button in the middle is large and easy to hit without looking, and taps at the edges still seek.

## Steps
- [ ] System bars follow the controls: shown with them, hidden with them, also while a message shows.
- [ ] The controls and the top bar are laid out inside the system bars' insets, measured whether the bars show or not, so nothing moves when the bars appear; the video keeps its place.
- [ ] Play and pause: a circular button of 84 dp with a 104 dp touch target, 52 dp icon, dark fill over the video; the seek buttons keep their size.
- [ ] Instrumented test: with the controls shown the system bars are visible and no control intersects the navigation bar or status bar; edge taps still seek (`PlaybackTest`).
- [ ] Debug scene `player` with the test clip, paused with the controls shown; screenshots in `docs/design/screenshots/`.
- [ ] Docs: `docs/design/ui.md`, `docs/design/flows.md`, `docs/decisions.md`, screenshots README.
- [ ] Checks: focused `PlaybackTest` on a broker emulator with 3-button and gesture navigation, portrait and landscape, a display cutout; the `player` screenshot scene; `bash dev/check.sh`.

## Acceptance
- Controls shown ⇒ status and navigation bars visible; controls hidden ⇒ both hidden, a swipe shows them for a moment.
- No player control intersects the navigation bar, status bar or a display cutout in portrait or landscape, with 3-button or gesture navigation.
- The existing `PlaybackTest` tests pass, including tap-seek.

## Done

## Next
Implement the steps in order.
