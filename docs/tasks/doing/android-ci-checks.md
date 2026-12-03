---
title: Add Android build checks to CI
assignee: agent
depends_on: []
touches:
  - .github/
  - dev/
  - docs/ci.md
  - docs/verification.md
  - app/build.gradle.kts
  - app/src/androidTest/
  - gradle/
---

## Goal
CI builds and checks the app once the Gradle project exists.

## Steps
- [x] Gradle wrapper validation (`gradle/actions/wrapper-validation`, pinned by SHA) in `ci.yml`.
- [x] Debug build, Android Lint and unit tests on every pull request and on `master`: `dev/check-android.sh`.
- [x] 16 KB checks from `docs/research/16kb-page-size.md`:
  - [x] ELF alignment of every 64-bit `.so`, libraries stored uncompressed, and `zipalign -c -P 16` on the APK: `dev/check-16kb.sh`.
  - [x] The same on the APKs that bundletool (pinned in `dev/pinned-tool.sh`) generates from the release App Bundle.
  - [x] Fails when `arm64-v8a` or `x86_64` has no `libgojni.so`, or when the debug APK or the release bundle is missing.
- [x] Gradle dependency verification (`gradle/verification-metadata.xml`) on: enforced by `dev/check-repo.sh`.
- [x] Dependabot covers `gradle` and `gomod` (enforced by `dev/check-repo.sh`); OSV-Scanner audits `go.mod` daily.
- [x] Audit reachable Go standard library and module vulnerabilities in the bridge with pinned `govulncheck`.
- [x] Release signing keys only as secrets of a protected environment, never in pull request workflows: `dev/lint-workflows.sh` reads the workflows as YAML and rejects a secret outside a job with an environment, secrets passed to a called workflow, and any secret, environment or remote called workflow in a workflow that runs for pull requests.
- [x] Instrumented tests on an emulator in CI: `.github/workflows/emulator.yml`, API 34 with 4 KB pages and API 36 with 16 KB pages.
- [x] Decided with the user: a check that dependencies are free software for F-Droid (`docs/decisions.md`).
- [ ] A weekly, non-blocking CI job runs `fdroid scanner` from a pinned fdroidserver and can also be started by hand.
- [ ] The end-to-end test with a Syncthing peer (`dev/e2e-emulator.sh`) runs on a GitHub-hosted emulator weekly and on demand.
- [x] The `android` job passes in CI on the real Gradle project.

## Done
- `android` job: debug APK with 4 64-bit libraries, release App Bundle with 4 64-bit libraries in 79 generated split APKs, all 16 KB-aligned and stored uncompressed. The bundle config has `PAGE_ALIGNMENT_16K`. The job takes about 6 minutes because of the release bundle (R8) and the test APK.
- `dev/check-16kb.sh` fails crafted APKs without `lib/x86_64/libgojni.so` (also when another `x86_64` library is left), with an x86-64 `libgojni.so` under `lib/arm64-v8a/`, with compressed libraries, and with a LOAD segment aligned to 4 KB; it also fails on a missing input file.
- `dev/lint-workflows.sh` scans entire strings containing `${{` and job or step `if` conditions for the case-insensitive word `secrets`, with an exemption for standalone `GITHUB_TOKEN` references. Pull request reviews, review comments and issue comments are covered by the pull request rules. `dev/check.sh` runs regression fixtures in `dev/testdata/lint-workflows/` for rejected and allowed workflows.
- [Emulator workflow on master](https://github.com/HeyVasily/avoska-android/actions/runs/44970760174): both API 34 and API 36 passed. The 16 KB image reports page size 16384. An executable mapping of `base.apk` lies inside `libgojni.so`. The app has `pageSizeCompat=0` and the 4 KB-aligned control APK gets 2. The tests also pass on an android-broker API 34 emulator.
- `dev/audit-deps.sh` runs `govulncheck` v1.10.0 on `engine/` with `-tags noassets` and the Go version from `engine/go.mod` (1.26.11).

## Next
Build the two CI jobs above, one pull request each, then move this task to review.
