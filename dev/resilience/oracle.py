"""Invariants at a round's checkpoint, as pure functions over one snapshot (no device).

A snapshot (JSON) holds:
- `model`: the harness's peer folder: `files` {path: {size, sha256}}, `deleted` [paths],
  `history` {path: [sha256 of every content installed there]}, `intent` {path: selected|deselected};
- `peer_index`: {path: size} of the peer's indexed files (REST `/rest/db/browse`);
- `library`: `files` {path: {size, sha256}} under files/library/<folder>/, `staging` [files under
  files/library/.avoska-parts-*], `other` [anything else that is not a directory];
- `catalogue` and `selection`: the app's JSON files (null when absent or unreadable), and
  `app_files`: the names directly in files/, for leftover `.tmp` files;
- `probe`: the state probe's snapshot; `active_jobs`: the app's executing JobScheduler jobs;
- `crashes`: crash-buffer lines of the app since the run began;
- `session_ended`: true for the check after the app left the screen and Syncthing stopped.

While the browsing session runs, a file deleted on the peer may keep its copy and its staged part:
the final reconciliation at the end of the session removes them (docs/decisions.md, "Index
completeness"). After the session, neither may be left.

`check` returns every violation as (invariant, message); none means the checkpoint holds.
"""

import hashlib
import os

from scenario import FOLDER_ID, is_kept

INVARIANTS = {
    "peer-index": "the peer has indexed exactly the folder the harness wrote",
    "copies": "every file on the phone is the peer's indexed version, or, while the session runs, one whole version of a file deleted on the peer",
    "complete": "every selected, indexed file is on the phone",
    "selection": "only selected files are on the phone, and explicit selections hold",
    "catalogue": "catalogue rows and files match one to one",
    "staging": "staging is empty, but for parts of files deleted on the peer while the session runs",
    "idle": "nothing is stuck: transfer idle, no failure, no hold, nothing to fetch, no app job running",
    "crash": "the app did not crash",
}


def staged_stem(path):
    """The bridge's staging name of a file without its suffix (engine/bridge/partial.go)."""
    return hashlib.sha256(f"{FOLDER_ID}\0{path}".encode()).hexdigest()


def check(s):
    v = []
    ended = bool(s.get("session_ended"))
    model = s["model"]
    live = model["files"]
    deleted = set(model["deleted"])
    history = model["history"]

    # The peer's index is the harness's folder: names and sizes.
    index = s["peer_index"]
    for path, entry in sorted(live.items()):
        if path not in index:
            v.append(("peer-index", f"the peer has not indexed {path!r}"))
        elif index[path] != entry["size"]:
            v.append(("peer-index", f"the peer indexed {path!r} with {index[path]} bytes, not {entry['size']}"))
    for path in sorted(set(index) - set(live)):
        v.append(("peer-index", f"the peer indexed {path!r}, which the harness did not write"))

    selection = s.get("selection")
    rules = {}
    if not isinstance(selection, dict) or selection.get("version") != 3:
        v.append(("selection", f"selection.json is not a version 3 selection: {str(selection)[:200]}"))
    else:
        rules = selection.get("folders", {}).get(FOLDER_ID, {})
        if selection.get("removing"):
            v.append(("selection", f"selection.json has pending removals: {selection['removing']}"))
    app_files = s.get("app_files", [])
    for name in ("selection.json.tmp", "catalogue.json.tmp"):
        if name in app_files:
            v.append(("selection" if name.startswith("selection") else "catalogue", f"{name} is left in files/"))

    # Copies on the phone.
    library = s["library"]["files"]
    for path, copy in sorted(library.items()):
        if path in live:
            if not is_kept(rules, path):
                v.append(("selection", f"{path!r} is on the phone but not selected"))
            elif copy["sha256"] != live[path]["sha256"]:
                version = "an older version" if copy["sha256"] in history.get(path, []) else "bytes the peer never had at that path"
                v.append(("copies", f"{path!r} on the phone is {version}, not the indexed one"))
        elif path in deleted:
            # A copy of a deleted file stays until the browsing session ends; it must be whole.
            if ended:
                v.append(("copies", f"{path!r}, deleted on the peer, is still on the phone after the session ended"))
            elif copy["sha256"] not in history.get(path, []):
                v.append(("copies", f"{path!r}, deleted on the peer, holds bytes the peer never had at that path"))
        else:
            v.append(("copies", f"{path!r} is on the phone but was never indexed at that path"))
    for path in s["library"].get("other", []):
        v.append(("copies", f"{path!r} under files/library is neither a file nor a directory"))
    for path in sorted(live):
        if is_kept(rules, path) and path not in library:
            v.append(("complete", f"{path!r} is selected and indexed but not on the phone"))
    for path, action in sorted(model.get("intent", {}).items()):
        if path in live and is_kept(rules, path) != (action == "selected"):
            v.append(("selection", f"{path!r} was explicitly {action}, but the app has it {'kept' if is_kept(rules, path) else 'not kept'}"))

    # The catalogue.
    catalogue = s.get("catalogue")
    if not isinstance(catalogue, dict) or catalogue.get("version") != 1:
        if library:
            v.append(("catalogue", f"catalogue.json is not a version 1 catalogue: {str(catalogue)[:200]}"))
        rows = []
    else:
        rows = catalogue.get("folders", {}).get(FOLDER_ID, [])
    by_name = {}
    for row in rows:
        if row.get("name") in by_name:
            v.append(("catalogue", f"two catalogue rows for {row.get('name')!r}"))
        by_name[row.get("name")] = row
        if "from" in row:
            v.append(("catalogue", f"the row of {row.get('name')!r} is a pending local move from {row['from']!r}"))
    for name in sorted(set(by_name) - set(library)):
        v.append(("catalogue", f"a catalogue row for {name!r}, which is not on the phone"))
    for name in sorted(set(library) - set(by_name)):
        v.append(("catalogue", f"{name!r} is on the phone without a catalogue row"))
    for name in sorted(set(library) & set(by_name)):
        if by_name[name].get("size") != library[name]["size"]:
            v.append(("catalogue", f"the row of {name!r} says {by_name[name].get('size')} bytes, the file has {library[name]['size']}"))

    deleted_stems = {staged_stem(p) for p in deleted}
    for path in s["library"].get("staging", []):
        stem = os.path.basename(path).split(".", 1)[0]
        if not ended and stem in deleted_stems:
            continue
        v.append(("staging", f"staged data is left: {path}"))

    probe = s.get("probe") or {}
    transfer = probe.get("transfer", {})
    if transfer.get("phase") != "IDLE":
        v.append(("idle", f"the transfer is {transfer.get('phase')}, not IDLE"))
    if transfer.get("failure"):
        v.append(("idle", f"the transfer reports the failure {transfer['failure']}"))
    session = probe.get("session", {})
    if probe.get("engine", {}).get("running", False) == ended:
        v.append(("idle", f"Syncthing is {'running' if ended else 'stopped'} {'after' if ended else 'during'} the session"))
    if session.get("holds", 0) != 0:
        v.append(("idle", f"the engine has {session.get('holds')} holds"))
    auto = probe.get("reconcile", {}).get("auto", {}).get(FOLDER_ID)
    if auto != 0:
        v.append(("idle", f"the last folder read leaves {auto} files for the next update"))
    for job in s.get("active_jobs", []):
        v.append(("idle", f"an app job is still running: {job}"))

    for line in s.get("crashes", []):
        v.append(("crash", line))
    return v
