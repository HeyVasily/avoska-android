---
title: Rename the app and repository to Avoska
assignee: together
depends_on: []
touches:
  - docs/design/mockups/first-launch.html
  - docs/research/build-strategy.md
  - engine/go.mod
  - engine/ignorepattern.go
---

## Goal
Before the first release, the app is named "Avoska" everywhere and the repository is `avoska-android`. No "Syncbox" is left in the repository or the store listing.

## Steps
- [x] "Avoska" is checked against Google Play search and the USPTO, EUIPO and WIPO trademark registers (classes 9 and 42); nothing blocking is found.
- [x] An `applicationId` is chosen and recorded in `docs/decisions.md`. It cannot be changed after the first Google Play release, unlike the display name.
- [x] The app label, package names, docs and mockups use "Avoska": `git grep -i syncbox` prints nothing, apart from this task file.
- [x] The user has renamed the GitHub repository to `avoska-android`, and `git remote -v` shows the new URL.
- [ ] `bash dev/check.sh` passes.
- [ ] CI, CodeQL and Dependabot work under the new repository name.

## Done
- The app name is "Avoska" and the `applicationId` is `app.avoska`, as recorded in `docs/decisions.md`.
- The app label, package names, documentation, mockups and engine comments use Avoska. `git grep -i syncbox` matches only this task file.
- The GitHub repository is `HeyVasily/avoska-android`; the remote, Go module path and documentation links use it.
- `bash dev/check.sh`: secrets, repository rules, workflow lint and its self-test pass. Android fails because `ANDROID_NDK_HOME` is unset (NDK 30.0.16248370 is required); the APK and AAB are consequently missing for the 16 KB check. Android verification relies on pull request CI.

## Next
Wait for the rename pull request CI and use its Android result to cover the missing local NDK. Verify CI, CodeQL and Dependabot under the new repository name; repository-service verification remains open until supported by CI evidence. Keep the local workspace folder as is.
