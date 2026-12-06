---
title: Show the open source licenses in the app
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/ui/settings/
  - app/src/main/res/values/strings.xml
  - app/build.gradle.kts
  - dev/
  - docs/ci.md
  - docs/requirements.md
---

## Goal
Every APK and bundle carries the licenses of the code it contains, and the app shows them: Syncthing under the Mozilla Public License 2.0 with a link to the source of the exact version built in, the Go modules and the Android libraries with their own licenses and copyright notices. The repository keeps its own code under MIT; Syncthing comes in as a pinned Go module at build time.

## Steps
- [x] Generate a license list at build time from `engine/go.mod` (every Go module linked into the bridge, with its license text) and from the app's release runtime classpath (Gradle dependencies, with their licenses).
- [x] An "Open source licenses" screen, reached from Settings, that lists each component with its version, license and notice, and for Syncthing a link to the source of the pinned version.
- [x] A check in `dev/check.sh` that fails when a bundled component has no license entry or a license outside an allowed list (MIT, BSD, Apache-2.0, ISC, MPL-2.0 and the like).
- [x] Screenshots of the screen, light and dark; JVM tests for the list; `docs/ci.md` describes the check.

## Next
Verify that the successful Emulator jobs publish the four license screenshots.
