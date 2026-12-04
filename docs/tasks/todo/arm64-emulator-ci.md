---
title: Test the app on ARM64 in CI
assignee: agent
depends_on: []
touches:
  - .github/workflows/
  - docs/ci.md
  - docs/decisions.md
---

## Goal
If a GitHub-hosted ARM64 runner can run an ARM64 Android emulator, an optional periodic CI job runs the app's instrumented tests on it. If it cannot, `docs/decisions.md` records that ARM64 testing is not planned and the task is closed.

## Steps
- [ ] Check whether a GitHub-hosted ARM64 Linux runner for public repositories provides hardware acceleration for the Android emulator and boots an `arm64-v8a` system image, with a run link as evidence.
- [ ] If it does: a weekly and on-demand job that does not block merges runs the instrumented tests on an `arm64-v8a` image; `docs/ci.md` describes it.
- [ ] If it does not: replace the ARM64 entry in `docs/decisions.md` with "ARM64 testing is not planned", citing the evidence.
- [ ] `bash dev/check.sh` passes.

## Done

## Next
Start with a throwaway workflow run on an ARM64 runner that checks `/dev/kvm` and boots the emulator.
