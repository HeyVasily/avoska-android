---
title: Show external subtitles with videos
priority: P2
assignee: together
depends_on: []
touches:
  - app/src/main/java/app/avoska/open/
  - dev/e2e-emulator.sh
  - docs/decisions.md
  - docs/design/flows.md
---

## Goal
A video with a subtitle file next to it (same base name, for example `Movie.mkv` and `Movie.en.srt`) plays with those subtitles available, in VLC or in another way the user agrees to.

## Steps
- [ ] Research the options and pick one with the user:
  - VLC intent extras or a file path VLC can read;
  - another external player that accepts subtitle URIs, such as mpv-android with its `subs` extra;
  - a built-in player (Media3) that reads the app's files directly.
- [ ] Implement the chosen option.
- [ ] Extend the VLC stage of the end-to-end test so it checks for a visible subtitle cue, not just logs it as an observation.

## Done
- Subtitle files with the same base name are already sent to the player in the intent's `ClipData`.
- VLC 3.7.2 on the API 36 emulator shows them neither from `ClipData` nor from its `subtitles_location` extra; the end-to-end test measures no subtitle text in either case.
- Background research is in `docs/research/build-strategy.md`, in the section on external players and subtitles.

## Next
Low priority; not needed for the first release. Start with the research step.
