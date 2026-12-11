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
- [ ] Publish `v0.0.1` from master to check the release flow end to end.
- [ ] Publish `v0.1.0` once `pairing-and-ux` is merged, with version code 2 and its own release notes.

## Done
- `app/build.gradle.kts` declares version name 0.0.1 and code 1. Release notes are in `docs/releases/v0.0.1.md`.
- The [manual dry run](https://github.com/HeyVasily/avoska-android/actions/runs/48254159761) compared two byte-identical unsigned APKs, passed the release checks, and uploaded the throwaway-key APK and its checksum. The downloaded APK's signature and checksum both verified.
- The `release` environment holds the signing key, accepts tags matching `v*` and checks the certificate SHA-256. Setup is documented in [CI](../../ci.md#one-time-operator-setup).

## Next
Push `v0.0.1` from master and check the published release. The Release workflow signs and publishes without manual approval.
