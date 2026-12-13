---
title: Send diagnostics by email
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/java/app/avoska/
  - app/src/main/res/
  - app/src/main/AndroidManifest.xml
  - app/src/test/
  - docs/
---

## Goal
A user can send what is needed to diagnose a problem in two taps, and sees exactly what is sent.

## Steps
- [ ] Settings > About > Send diagnostics builds one text file and opens an email draft through the share sheet to `avoska@heyvasily.com`, subject "Avoska diagnostics <version>", with the file attached through `FileProvider`. Nothing is sent until the user sends the email.
- [ ] The file holds: the app's own log for the last hours; app, Android and device versions; computers with device IDs shortened to 7 characters and their connection state; folders and their states with folder names; file names replaced by type and size; the current screen; network settings; recent sync errors; the last Go crash trace if any.
- [ ] It never holds keys, folder passwords or full device IDs. Check: a JVM test of the redaction.
- [ ] The app logs what diagnosis needs: navigation and its state, offers, connections, transfer decisions.

## Done

## Next
Implement; the address is confirmed.
