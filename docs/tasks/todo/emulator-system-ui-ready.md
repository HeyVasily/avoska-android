---
title: Test harnesses wait for a ready System UI
priority: P0
assignee: agent
---

## Goal
Screenshot capture and end-to-end runs act only once the emulator's System UI is ready, and never capture or assert through a system dialog.

## Steps
- [ ] The capture and end-to-end harnesses wait until System UI has started and no system dialog is shown before acting. On a fresh broker emulator, System UI can report "isn't responding" during boot under CPU contention, without Avoska installed (its `KeyguardService` start waited 20 s while the guest CPU was saturated). A dialog that appears later, such as this ANR or a Wi-Fi alert, is dismissed or fails the run with the dialog named, instead of being captured or covering the element under test. Check: a capture with an injected System UI dialog fails with that reason; a normal capture passes.
