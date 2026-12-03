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
- [ ] The colour foreground layer is raster, made from the logo on a transparent background; the monochrome layer is a vector silhouette, or made from a monochrome version of the logo.
- [ ] A 512 × 512 store icon exported from the logo.
- [ ] Screenshots of the launcher icon on the emulator with the default, dark and themed icon styles, attached to the pull request.
- [ ] `bash dev/check.sh` passes.

## Done
- The logo is `docs/design/logo/avoska-logo.png`: a 1254 × 1254 raster PNG on an opaque light background. Redrawing the colour logo as a vector is not planned: it would lose the gradients and soft shading.

## Next
Waits for the user to add two versions of the logo to `docs/design/logo/`: the colour logo on a transparent background and a monochrome version. Without the transparent version the light background would have to be cut out by script, which leaves a light fringe on dark wallpapers.
