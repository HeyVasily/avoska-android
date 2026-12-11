---
title: Bridge API port bound in one step
priority: P0
assignee: agent
---

## Goal
Syncthing inside the app always starts its REST API on a loopback port that nothing else can take between choosing it and binding it.

## Steps
- [ ] Make choosing and binding the API port a single operation in `engine/bridge` and hand the bound address to the app. Today `freeLoopbackAddr` opens a socket on port 0, closes it and passes the number to Syncthing, which binds it later; another socket can take the port in between, and Syncthing fails with "address already in use" ([failed run](https://github.com/HeyVasily/avoska-android/actions/runs/48875846061)). Check: a deterministic test that occupies the chosen port in that gap and the start still succeeds.
