---
title: Add exploratory checks to CI
priority: P1
assignee: agent
depends_on: []
touches: [.github/workflows, dev, engine, app/src/androidTest, docs/ci.md, docs/verification.md]
---

## Goal

CI looks for kinds of defects that today's checks cannot find. The exploratory runs do not block pull requests, and each failure can be replayed.

## Steps

- [ ] Upgrade: the last release's version with computers, folders, a selection, files and a waiting change is updated to the current one, and nothing is lost.
- [ ] The Go tests run with the race detector and in random order.
- [ ] A Resilience round proves that its fault really happened; stored cases of fixed harness failures are retired.
- [ ] Fuzz targets for input from outside and for the state of a partial download.
- [ ] Every debug scene opens, and a seeded random walk through the app checks that it does not crash and that Back always leads out.
- [ ] Schedules, one issue per failure signature, ci.md and verification.md.

## Done

## Next

The first step.
