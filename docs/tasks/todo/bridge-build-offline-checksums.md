---
title: Bridge build without checksum-database lookups
priority: P0
assignee: agent
---

## Goal
The Go bridge build verifies modules against `engine/go.sum` and the module cache alone, so a network error at `sum.golang.org` cannot fail a build.

## Steps
- [ ] Find which step of `dev/build-bridge.sh` (`gomobile bind` runs `go mod tidy`) queries the checksum database although `engine/go.sum` pins every module, and make the build use the pinned sums without that lookup, keeping checksum verification.
- [ ] Check: the bridge builds with the checksum database unreachable, and a changed `engine/go.sum` entry still fails the build.

## Next
Start with the first step.
