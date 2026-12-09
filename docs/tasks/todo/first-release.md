---
title: Publish the first release
priority: P0
assignee: together
depends_on: [e2e-race-free, pairing-and-ux]
touches:
  - .github/workflows/
  - app/build.gradle.kts
  - settings.gradle.kts
  - dev/
  - docs/
---

## Goal
Avoska's first release is published on GitHub Releases. The release flow also fits F-Droid, which builds from a tag and signs on its own.

## Steps
- [ ] The operator creates the signing key and protects the `release` environment.
- [x] Keep F-Droid-readable version values in Gradle and reject a mismatched release tag.
- [x] Build, check, sign and verify the release APK in CI, with GitHub publication gated on signing.
- [x] Compare unsigned APKs from different checkout paths byte for byte.
- [ ] Confirm the dry run and its unsigned APK reproducibility check in GitHub Actions.
- [ ] Publish the first release.

## Done
- `app/build.gradle.kts` declares version name 0.1.0 and code 1. Release notes are in `docs/releases/v0.1.0.md`.
- Two local builds produced byte-identical unsigned APKs after fixing the checkout path embedded by gomobile.
- The Release workflow compares two clean builds before signing, checks the release APK, and keeps dry-run assets in Actions. Operator setup is documented in `docs/ci.md`.

## Next
Verify the dry run and unsigned APK comparison on the release branch. After the release prerequisites are complete, configure the protected environment and signing key before pushing the release tag.
