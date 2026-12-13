---
title: Submit the dependency graph through the repository's own workflow
priority: P1
assignee: agent
---

## Goal
The Gradle dependency graph reaches GitHub from a repository workflow that uses the CI dependency cache and Maven mirror, so a transient download failure no longer fails dependency submission.

## Steps
- [x] Add a workflow on pushes to `master` that reuses `.github/actions/gradle-dependencies` (cache and mirror), submits with a commit-pinned `gradle/actions/dependency-submission` and resolves with `--info`.

## Done
- `.github/workflows/dependency-submission.yml` restores CI's Gradle cache and uses the Maven mirror. Gradle resolves the graph with strict dependency verification, including checksums for the graph plugin.

## Next
After the workflow's first successful run on `master`, verify the repository dependency graph lists the Gradle dependencies, then ask the operator to turn off GitHub's automatic dependency submission for Gradle in the repository settings.
