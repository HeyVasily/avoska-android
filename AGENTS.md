This is public repository. We are building android app to sync files with user's computer and ability to watch videos on device offline.  
All information in repository files - in English.
Decisions and requirements are in `docs/`. Task format and working rules are in `docs/tasks/README.md`.
Before handing work over, run `bash dev/check.sh` (see `docs/ci.md`).
A pull request that changes the app links, after its screenshots, to the `avoska-debug-apk` artifact of its CI run and notes that the artifact is kept for 7 days.
Zero tolerance for flaky or failing tests: find the root cause of every failure, including one that passes on rerun. A failing or flaky check on master or in a scheduled run takes priority over feature work: propose a priority task to the operator and fix the root cause in the app, the test harness or the environment. Any other defect you find: fix it in the current task if it is small, otherwise propose a task.
Edit no sources and start no other Gradle build in a worktree while a Gradle build runs there; run checks on a frozen candidate.
Run full end-to-end and complete instrumentation suites in GitHub CI (the Emulator workflow on the pushed head); locally run only the focused tests, lint and screenshot scenes for the change, and `bash dev/check.sh`. The local machine and its emulators are shared with other projects.
