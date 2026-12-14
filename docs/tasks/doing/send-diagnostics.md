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
  - app/src/androidTest/
  - engine/bridge/diagnostics*.go
  - dev/instrumented-tests.sh
  - docs/
---

## Goal
A user can send what is needed to diagnose a problem in two taps, and sees exactly what is sent.

## Steps
- [x] Settings > About > Send diagnostics builds one text file and opens an email draft through the share sheet to `avoska@heyvasily.com`, subject "Avoska diagnostics <version>", with the file attached through `FileProvider`. Nothing is sent until the user sends the email.
- [x] The file holds: the app's own log for the last hours; app, Android and device versions; computers with device IDs shortened to 7 characters and their connection state; folders and their states with folder names; file names replaced by type and size; the current screen; network settings; recent sync errors; the last Go crash trace if any.
- [x] It never holds keys, folder passwords or full device IDs. Check: a JVM test of the redaction.
- [x] The app logs what diagnosis needs: navigation and its state, offers, connections, transfer decisions.

## Design

- About prepares one UTF-8 report off the main thread. The screen is Settings > About at
  the tap. Record the reconciled back stack using its diagnostic route names so the report
  also explains which state-derived navigation led there, without names from file routes.
- Use Android's `logcat -d` for the app UID and the last six hours. Export app-authored
  diagnostic events with explicitly chosen fields. Discard arbitrary native and exception
  messages, REST response bodies, config dumps, server URLs, passwords and keys. Include
  network policies and server mode and counts. Keep shared-folder labels, shorten device
  IDs to seven characters, including when a label embeds an ID, and describe transfer
  files by type and byte size. Record
  recent sync failures by operation and error class or HTTP status.
- Keep the newest complete log lines within 128 KiB and bound the whole report to 256 KiB,
  with a visible truncation marker. Preserve a bounded, sanitized prefix of the last Go
  stack trace across restarts in app-private storage. Keep fatal classification and
  stack frames while dropping raw panic arguments, file paths and arbitrary messages.
  If a source is unavailable, the rest of the report is still available.
- Use a dedicated cache directory and non-exported `${applicationId}.diagnostics` FileProvider
  with a per-URI read grant in both ClipData and the chooser. Never write an unsanitized
  export. Give each draft its own attachment and remove cache files older than one day
  on a later request. About can show the same report before sharing. If Android
  cannot find an email app, keep the preview available and show a readable message.

## Done

- About shares a previewable UTF-8 report through a private, read-only attachment URI.
- The report uses redacted diagnostic messages, a current state snapshot and the latest
  saved Go stack. Focused JVM and Compose tests cover the export and chooser contract.
- The focused JVM checks and `ANDROID_NDK_HOME`-configured `bash dev/check.sh` passed,
  including Android lint, debug and release builds and the instrumented APK build.
- The API 34 Compose checks passed and the About dialog was captured in both themes.
- The original candidate's Android panic produced a file with only the panic message.
  The bridge now requests at least the crashing goroutine, and the host regression test
  starts Go with tracebacks disabled to exercise that behavior. The focused host and
  JVM tests and `bash dev/check.sh` pass on the corrected candidate.
- The [Emulator workflow runs for this branch](https://github.com/HeyVasily/avoska-android/actions/workflows/emulator.yml?query=branch%3Asend-diagnostics)
  hold the full instrumentation and end-to-end receipts.

## Next
Check the updated head in the Emulator workflow and review the diagnostics change.
Rebase onto `origin/master` when PR #114 merges.
