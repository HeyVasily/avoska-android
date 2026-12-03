---
title: Make the logo the app icon
assignee: agent
depends_on: []
touches:
  - app/src/main/res/
  - app/src/main/AndroidManifest.xml
  - docs/design/logo/
---

## Goal
The launcher shows the Avoska logo as a proper Android adaptive icon, with a monochrome layer for themed icons, and the store icon for Google Play and F-Droid exists.

## Steps
- [ ] Foreground and background layers of the adaptive icon; the basket fits the 66 dp safe zone and is not cropped by circle, squircle or square masks.
- [ ] A monochrome layer for themed icons.
- [ ] A clean source of the logo in `docs/design/logo/`, preferably a vector redraw, and a 512 × 512 store icon exported from it.
- [ ] Screenshots of the launcher icon on the emulator with the default, dark and themed icon styles, attached to the pull request.
- [ ] `bash dev/check.sh` passes.

## Done
- The logo is `docs/design/logo/avoska-logo.png`: a 1254 × 1254 raster PNG on an opaque light background.

## Next
Start with the adaptive icon layers. The logo is raster with a baked-in light background, so the foreground needs that background removed, ideally by redrawing the logo as a vector.
