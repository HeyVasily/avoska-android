---
title: Lint crashes in combined Gradle runs
priority: P0
assignee: agent
---

## Goal
Android Lint runs reliably when it shares a Gradle run with other tasks, so `bash dev/check.sh` and any combined task list give the same result every time.

## Steps
- [ ] Reproduce the internal Kotlin analysis crash (PSI, FIR or UAST, for example `AsyncExecutionService.getService` returning null) in a Gradle run that combines lint with other tasks, and find its cause.
- [ ] Fix the cause in the build, the lint setup or the tool versions. Check: the combined command that crashed passes 20 times in a row.

## Next
Start with the reproduction.
