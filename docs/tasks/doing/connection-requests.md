---
title: Answer and notify about connection requests, rename a computer
priority: P1
assignee: agent
depends_on: []
touches: [app, docs]
---

## Goal

A user can add the phone on a computer by its ID and answer on the phone, as in Syncthing. A notification tells about the request, or about a newly shared folder, without opening Avoska first. A computer can have the user's own name on the phone. Does not block a release.

## Steps

1. Show a computer the phone does not know as a question: "<name> wants to connect", the start of its ID, Ignore and Add. It stands out at the top of the screen of pending actions and is also on Your computers. Nothing answers it by itself. After Add the computer's folders follow the rules of the setup.
2. At the end of every background run, read Syncthing's pending devices and folder offers. Notify about each new one once: "<name> wants to connect", "<name> shares <folder>". A tap opens the screen with the question. Nothing is accepted from the notification or by itself.
3. Several requests make one notification. An answered, ignored or withdrawn request removes it. No notification while Avoska is on screen.
4. Give these notifications their own channel, so the user can turn them off alone.
5. Measure how often an unknown computer reaches the phone during a short run, on the local network and over the internet. A local-only run and a run that ends at once may miss it. Do not make runs longer or more frequent for this without a decision.
6. Rename a computer in its settings. The name stays on the phone; an empty name returns the computer's own.
7. Update `docs/design/flows.md`, `docs/design/ui.md`, `docs/decisions.md` and the screenshots.

## Done

- A computer that added the phone by its ID is added, or ignored, from the question; a shared folder then follows.
- A folder shared by a paired computer, and a request that reached the phone during a background run, give one notification, also after the process ends.
- The same request never notifies twice.
- The user's name for a computer shows everywhere and survives a reconnect, a restart and a restore.

## State

- Steps 1-7 are in place. The behaviour is in [flow 7](../../design/flows.md#7-notification) and [ui.md](../../design/ui.md), the measurement in [decisions.md](../../decisions.md).
- Unit, engine and focused instrumented tests cover each rule. The end-to-end main scenario has a case for a folder shared while Avoska is closed.

## Next

Review, then the full instrumentation and end-to-end suites in CI.
