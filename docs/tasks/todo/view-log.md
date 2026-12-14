---
title: View the recent log on the phone
priority: P1
assignee: agent
depends_on: [send-diagnostics]
touches:
  - app/src/main/java/app/avoska/
  - app/src/main/res/
  - app/src/test/
  - app/src/androidTest/
  - docs/
---

## Goal
A user can see on the phone which errors happened recently, including those of automatic runs, which show no notification.

## Steps
- [ ] Settings > About > View log shows the app's recent diagnostic events as plain text, newest first: at least the last 7 days or 1000 entries.
- [ ] Each entry shows its time, what happened (Sync, automatic sync, connection, pairing) and the error reason.
- [ ] The diagnostics report's redaction applies.
- [ ] Every failure of an automatic run is logged with its reason.
- [ ] Check: a JVM test of retention and order; a Compose test that the screen shows a logged automatic-run error.

## Done

## Next
Implement after send-diagnostics merges; it reuses its event log and redaction.
