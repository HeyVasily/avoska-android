---
title: Submit the dependency graph through the repository's own workflow
priority: P1
assignee: agent
---

## Goal
The Gradle dependency graph reaches GitHub from a repository workflow that uses the CI dependency cache and Maven mirror, so a transient download failure no longer fails dependency submission.

## Steps
- [x] Add a workflow on pushes to `master` that reuses `.github/actions/gradle-dependencies` (cache and mirror), submits with a commit-pinned `gradle/actions/dependency-submission` and resolves with `--info`.
- [ ] Confirm the first run on `master` succeeds and the repository dependency graph lists Gradle dependencies from the submitted snapshot.

## Done
- `.github/workflows/dependency-submission.yml` restores CI's Gradle cache and uses the Maven mirror. Gradle resolves the graph with strict dependency verification, including checksums for the graph plugin.
- The shared action exports the repository retry settings on both cache hits and misses. Build jobs still use offline Gradle on an exact hit.
- Local graph generation resolved 331 entries, including OkHttp, ZXing and Compose UI tests. An isolated retry check recovered after a nine-second HTTP 503 outage with the shared retry settings.
- `bash dev/lint-workflows.sh` and `bash dev/check.sh` passed. A focused check confirmed both cache paths export the retry settings and only the exact hit sets the offline flag.
- GitHub returned HTTP 404 for the branch dispatch because the workflow must exist on the default branch.

## Next
Verification is blocked until the workflow reaches `master`. Check the first successful run's submission for the `master` SHA and confirm a known Gradle dependency such as OkHttp in the repository graph. Then ask the operator to turn off GitHub's automatic dependency submission for Gradle in the repository settings.
