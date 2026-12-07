---
title: Publish the first release
priority: P0
assignee: together
depends_on: [e2e-race-free, resilience-tests, pairing-and-ux]
touches:
  - .github/workflows/
  - app/build.gradle.kts
  - docs/
---

## Goal
Avoska's first release is published on GitHub Releases. The release flow also fits F-Droid, which builds from a tag and signs on its own.

## Steps
- [ ] Release signing: the operator creates the key; CI signs from a protected environment.
- [ ] Version name and code from the release tag.
- [ ] A release workflow builds the signed APK from a tag, runs the release checks and publishes a GitHub Release with the APK and notes.
- [ ] The build from a tag is reproducible from the source alone, as F-Droid's build needs.
- [ ] Publish the first release.

## Done

## Next
Starts when every other `P0` task is finished.
