---
title: Submit the dependency graph through the repository's own workflow
priority: P1
assignee: agent
---

## Goal
The Gradle dependency graph reaches GitHub from a repository workflow that uses the CI dependency cache and Maven mirror, so a transient download failure no longer fails dependency submission.

## Steps
- [ ] Add a workflow on pushes to `master` that reuses `.github/actions/gradle-dependencies` (cache and mirror), submits with a commit-pinned `gradle/actions/dependency-submission` and resolves with `--info`. Check: a run on `master` succeeds and the repository dependency graph lists the Gradle dependencies.

## Next
After the workflow's first successful run on `master`, ask the operator to turn off GitHub's automatic dependency submission for Gradle in the repository settings.
