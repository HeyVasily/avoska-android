---
title: Batch reviewed Dependabot updates
assignee: agent
depends_on: []
touches: [.github/workflows/, gradle/libs.versions.toml, gradle/verification-metadata.xml, docs/decisions.md]
---

## Goal
Review and batch Dependabot PRs #26, #27 and #28, refresh dependency verification and toolchain documentation, and open a validated pull request without merging or closing the original PRs.

## Steps
- [x] Review all three diffs, release notes and CI results.
- [x] Refresh AGP dependency checksums and run local checks.
- [x] Commit, push and open the batch PR.
- [ ] Confirm the latest PR CI results before merge.

## Done
Actions updates retain full SHA pins. Both Actions PRs have green CI. AGP's PR fails strict dependency verification because its new artifacts are absent from verification metadata. No version holds apply. AGP release notes do not yet describe 9.5.3-specific fixes.

Local `bash dev/check.sh`: secrets, repository, workflows and workflow self-tests pass. Android is blocked by missing NDK 30.0.16248370 / ANDROID_NDK_HOME, with missing debug APK and release AAB consequently failing the 16 KB checks. Gradle generated SHA-256 metadata for AGP 9.5.3 and its tooling dependencies. Additional dependency-resolution attempts cannot build without the bridge AAR.

PR: https://github.com/HeyVasily/avoska-android/pull/31. CI receipts are available on the PR. The initial Android job hit HTTP 429 downloading Maven dependencies and was retried.

## Next
Review the batch PR and its latest CI receipts. Merge and disposition of the original Dependabot PRs remain operator actions.
