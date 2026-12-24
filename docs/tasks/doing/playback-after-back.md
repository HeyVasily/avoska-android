---
title: Keep a video playing after Back, with a bar in the app
priority: P1
assignee: agent
depends_on: []
touches: [app, docs]
---

## Goal

Back from the player no longer stops a video that plays: its sound goes on, and a bar at the bottom of Avoska controls it. The player's middle has one larger play and pause button and no seek buttons beside it.

## Steps

- [ ] Back while the video plays: the player closes and the sound goes on, as after Home. Back on a paused video closes it and saves its position, as before.
- [ ] A bar at the bottom of the app's screens while a video is open in the background: its name, play or pause, and a cross that stops it. A tap on the bar returns to the player at the same position.
- [ ] Another video opened from Files replaces the one that plays. Swiping the app away stops playback, and "Keep playing with the screen off" works as before.
- [ ] Remove the player's 10 seconds back and forward buttons: taps at the edges and the time bar seek. Make play and pause larger.
- [ ] Tests, screenshots in both themes, flows.md, ui.md and decisions.md.

## Done

- The bar also works when notifications are not allowed, so playback can always be stopped in the app.

## Next

The first step.
