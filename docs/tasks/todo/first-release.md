---
title: Publish the first release
priority: P0
assignee: together
depends_on: []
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
- [x] The operator creates the signing key and protects the `release` environment.
- [x] Keep F-Droid-readable version values in Gradle and reject a mismatched release tag.
- [x] Build, check, sign and verify the release APK in CI, with GitHub publication gated on signing.
- [x] Refuse to publish an APK whose signing certificate differs from the `RELEASE_CERT_SHA256` variable of the `release` environment.
- [x] Compare unsigned APKs from different checkout paths byte for byte.
- [x] Confirm the dry run and its unsigned APK reproducibility check in GitHub Actions.
- [x] Publish `v0.0.1` from master to check the release flow end to end.
- [x] Publish `v0.0.2` (version code 2) once the network resume and Files polish are merged.
- [ ] Publish `v0.1.0` (version code 3). Release notes are in `docs/releases/v0.1.0.md`.

## Done
- [v0.0.1](https://github.com/HeyVasily/avoska-android/releases/tag/v0.0.1) is published, signed with the release key and verified against `RELEASE_CERT_SHA256`.
- [v0.0.2](https://github.com/HeyVasily/avoska-android/releases/tag/v0.0.2) is published with version code 2, signed with the same release key. Release notes are in `docs/releases/v0.0.2.md`.
- The [manual dry run](https://github.com/HeyVasily/avoska-android/actions/runs/48254159761) compared two byte-identical unsigned APKs, passed the release checks, and uploaded the throwaway-key APK and its checksum. The downloaded APK's signature and checksum both verified.
- The `release` environment holds the signing key, accepts tags matching `v*` and checks the certificate SHA-256. Setup is documented in [CI](../../ci.md#one-time-operator-setup).

## Next
Publish `v0.1.0` (version code 3) from master. Release notes are in `docs/releases/v0.1.0.md`.
