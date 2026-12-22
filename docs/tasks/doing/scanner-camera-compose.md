---
title: Show the QR scanner preview with camera-compose
priority: P2
assignee: agent
depends_on: [session-restarts]
touches: [app/src/main/java/app/avoska/ui/pairing/DeviceQrScanner.kt, gradle/libs.versions.toml, app/build.gradle.kts, gradle/verification-metadata.xml, docs/decisions.md]
---

## Goal
The QR scanner uses CameraX's Compose viewfinder. `camera-view` goes, and with it `androidx.fragment` 1.1.0, which Google Play reports as outdated, `appcompat` and `camera-video`. The user sees no difference.

## Steps
- [ ] Replace `camera-view` with `camera-compose` 1.5.3 and `PreviewView` with `CameraXViewfinder`. Keep CameraX at 1.5.3 (decisions.md, Pairing QR scanner).
- [ ] Keep the behaviour: the whole camera image fits the view, focus is triggered at the centre once the preview streams, dismissal and camera errors work as before.
- [ ] Check that `fragment`, `appcompat` and `camera-video` are gone from `releaseRuntimeClasspath` and that the new dependencies' licences fit the policy.
- [ ] Update decisions.md, the dependency verification metadata and the licence list in About.
- [ ] Unit tests, `bash dev/check.sh` and the Emulator workflow green; light and dark screenshots of the scanner.
- [ ] The operator scans a code once with a real phone: the emulator does not prove autofocus.

## Done

## Next
Start after session-restarts merges.
