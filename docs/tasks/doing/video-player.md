---
title: Play videos in a built-in player
priority: P1
assignee: agent
depends_on: [open-with]
touches: [app/build.gradle.kts, gradle/, app/src/main/, app/src/test/, app/src/androidTest/, dev/e2e/, docs/]
---
## Goal
Tapping a downloaded video plays it in Avoska, fully offline, from where the user stopped last time, and it keeps playing with the screen off.
## Steps
- [ ] A built-in Media3 player opens a downloaded video when it is tapped. It reads the local file and needs no network. Other files open as before.
- [ ] The player remembers the playback position per file and resumes from it. A video watched to the end starts from the beginning.
- [ ] Playback goes on with the screen off or the app in the background. A foreground media service with a media notification (play/pause) runs while a video plays. The setting "Keep playing with the screen off" is on by default; when it is off, the video pauses with the screen off.
- [ ] Subtitle files with the same base name show in the player if Media3 supports their format.
- [ ] docs/decisions.md: the built-in player is the default for videos; "Open with" opens them in an external player.
- [ ] Check: JVM tests for the saved position; an instrumentation test that plays a local video with networking off, resumes from the saved position and keeps playing after the screen turns off.
## Design
- **Components.** Media3 1.11.1: `media3-exoplayer` (decoding), `media3-session` (session, service, notification) and `media3-ui` (`PlayerView`: controls, subtitles, audio track and speed menus, translated by Media3). New runtime dependencies are Apache-2.0 from Google Maven and Maven Central, without prebuilt native code or Google Play services, so they fit the licence list and F-Droid. No FFmpeg extension: it is not published as a library.
- **Player screen.** A separate, not exported `PlayerActivity` in `app.avoska.player`, so landscape, full screen and "screen stays awake while playing" end with it and the navigation stack is unchanged. `PlayerView` sits in Compose; messages use the app theme in light and dark.
- **Opening.** `FileOpener.open` starts `PlayerActivity` for a video and keeps `ACTION_VIEW` for other files. Open with always goes to the Android chooser. The activity gets the resolved file, name, subtitles and content ID of `OpenTarget`, so it needs neither the engine nor the network. The data source reads only `file:` URIs.
- **Service.** `PlaybackService : MediaSessionService`, `foregroundServiceType="mediaPlayback"`, not exported; `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (required from API 34) and `WAKE_LOCK`. Playback starts with the activity visible, so the foreground start is allowed. Media3 posts the notification on the app's own channel "Video playback"; media notifications need no notification permission. Only this app can put a file in the session.
- **End of playback.** Back closes the player and stops playback, and so does swiping the app away. Home and the screen turning off keep playing. The service leaves the foreground 10 minutes after a pause (Media3's limit, so a headset can resume), and Android then ends it. A paused player holds no wake lock.
- **Screen off.** The service listens for `ACTION_SCREEN_OFF` and pauses when "Keep playing with the screen off" is off, reading the setting at that moment. While nothing shows the picture, the video track is off, so only sound is decoded.
- **Saved positions.** `playback-positions.json` in app storage, written by the service every 5 seconds while playing, on pause and on a seek. The key is the content (`BlocksHash` and size from the catalogue), so a renamed file keeps its position, an updated file starts from the beginning and the store has no file names. A deleted file leaves one small entry; the newest 500 are kept. The position is dropped when the video ends or is within the last 5% (at most 10 seconds).
- **Subtitles.** The sidecars `OpenTarget` already lists are attached when Media3 can parse them: srt, vtt, ass, ssa. MicroDVD `.sub` is not supported. The one in the phone's language, or else the first, is on; the player's subtitle button switches. A sidecar that cannot be read is dropped and the video plays without it.
- **Formats the phone cannot decode.** No playable picture: a message with Open with. A picture without playable sound (for example DTS): the video plays with a note and Open with.
- **Existing checks.** The VLC scenario taps a clip Media3 cannot decode, so it goes from the player's Open with to VLC. The Resilience viewer step opens a file that is not a video.

## Done
Design above.
## Next
If the built-in player shows subtitles, close external-subtitles.
