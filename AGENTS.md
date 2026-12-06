This is public repository. We are building android app to sync files with user's computer and ability to watch videos on device offline.  
All information in repository files - in English.
Decisions and requirements are in `docs/`. Task format and working rules are in `docs/tasks/README.md`.
Before handing work over, run `bash dev/check.sh` (see `docs/ci.md`).
A pull request that changes the app links, after its screenshots, to the `avoska-debug-apk` artifact of its CI run and notes that the artifact is kept for 7 days.
Zero tolerance for flaky or failing tests. Find the root cause of every failure, including a check that passes on a second attempt; rerun a failed job only once its cause is known. A failing or flaky check on master or in a scheduled run takes priority over feature work: propose a priority task to the operator and fix the root cause in the app, the test harness or the environment.
Treat every defect you meet the same way, including one your change did not cause: find why it happens. Fix a small one in the current task; propose a larger one to the operator as a new task.
