# Tasks

Each task is one Markdown file. The folder holding the file is the task's status, so `ls docs/tasks/*` shows the state of the project. Everything an agent needs to resume after a stop is in the task file.

## Status folders

| Folder | Meaning |
|---|---|
| `todo/` | Not started |
| `doing/` | An agent is working on it |
| `blocked/` | Cannot continue; the task's `Next` section says why |
| `review/` | Finished, waiting for the user to accept |

## Task file

The file name is the task ID: a unique, descriptive kebab-case slug such as `app-design.md`. Slugs have no numbers, so parallel agents cannot collide on the next number.

```markdown
---
title: Short task title
priority: P0          # P0 | P1 | P2, see Priorities
assignee: agent        # agent | user | together
depends_on: []         # slugs of tasks that must be finished (file deleted)
touches: []            # paths or globs this task will edit
---

## Goal
What must be true when this task is finished.

## Steps
- [ ] A step or check that can be verified, with the command or method. Tick it when done.

## Done
- Current facts and evidence: what exists, where, which pull request, check results.

## Next
Where work stopped and the exact next action, so a new agent can continue.
```

## Priorities

| Priority | Meaning |
|---|---|
| `P0` | Before the first release; the `first-release` task depends on every other `P0` task and comes last |
| `P1` | Right after the first release |
| `P2` | After the `P1` tasks |

Work on the highest priority first.

## Working on a task

1. **Pick:** choose a task in `todo/` with `assignee: agent`, no `depends_on` task file left in `docs/tasks/`, and `touches` that do not overlap any task in `doing/`. Agents do not pick `user` or `together` tasks unless asked.
2. **Claim:** run `mv docs/tasks/todo/<slug>.md docs/tasks/doing/<slug>.md`. A rename is atomic, so one agent wins. If it fails, another agent got there first: pick a different task.
3. **Confirm:** check `doing/` again, and if `touches` now overlaps another task, move yours back to `todo/` and pick again.
4. **Checkpoint:** after every meaningful step, tick `Steps`, update `Done` and rewrite `Next`. Do this before starting anything long, because a stop can happen at any moment.
5. **Finish:** run the checks, record the evidence in `Done`, and move the file to `review/`. When the user accepts or drops a task, its file is deleted; git history keeps it. Only the user decides this, and an agent deletes the file only when asked.

If stuck, write the reason and the question in `Next` and move the file to `blocked/`. If new work appears, add a new file to `todo/` instead of growing the current task.

## Resuming after a stop

- **Your own interrupted task:** read the file and continue from `Next`. Check the working tree first, because the last step may be partly done.
- **Someone else's task:** take it over only if the user asks, or if the file has not changed for 2 hours (its modification time, or its last commit). Run `mv docs/tasks/doing/<slug>.md docs/tasks/todo/<slug>.md`, then claim it as usual. If the move fails, another agent took it first.

## Rules

- Only the agent that claimed a task edits its file.
- Parallel agents share one working tree on `master`, so non-overlapping `touches` are what keep them apart. Shared build output can still collide, so run builds that could interfere one at a time.
- Agents do not commit or push unless the user asks. The task files record progress on disk; they are protected from loss of the machine only once the user commits them.
- Claims work only for agents sharing the same filesystem.
- `Done` holds current facts, not a history: no names, no timestamps, no account of who said what. Rewrite it when a fact changes.
