"""Invariants at a round's checkpoint, as pure functions over one snapshot (no device).

A snapshot (JSON) holds:
- `model`: the harness's peer folder: `files` {path: {size, sha256, mtime}}, `deleted` [paths],
  `history` {path: [sha256 of every content installed there]}, `expected` {path: true, false
  or null}: the selection the app must hold, kept by the harness apart from the app's own
  (scenario.Model); a path missing there is not selected; `moves` {new: old}: this round's
  renames whose copy must move; and `old_rules` [paths]: selected names renamed before the phone
  held their copy, whose rule the app keeps;
- `requested_renames`: the plain-rename destinations the app requested for download,
  or null while evidence is incomplete;
- `peer_index`: {path: {size, mtime}} of the peer's indexed files (REST `/rest/db/browse`); the
  mtime, unique per content, binds the index to the content the harness wrote; a file the phone
  added has the phone's mtime, which the model leaves open (null);
- `library`: `files` {path: {size, sha256}} under files/library/<folder>/, `staging` [files under
  files/library/.avoska-parts-*], `other` [anything else that is not a directory];
- `catalogue` and `selection`: the app's JSON files (null when absent or unreadable), and
  `app_files`: the names directly in files/, for leftover `.tmp` files;
- `probe`: the state probe's snapshot; `active_jobs`: the app's JobScheduler jobs that run or
  wait to run (`active: …` or `pending: …`);
- `crashes`: crash-buffer lines of the app, or null until a covered crash read succeeds;
- `session_ended`: true for the check after the app left the screen and Syncthing stopped.

While the browsing session runs, a file deleted on the peer may keep its copy and its staged part:
the final reconciliation at the end of the session removes them (docs/decisions.md, "Index
completeness"). After the session, neither may be left.

`check` returns every violation as (invariant, message); none means the checkpoint holds.
"""

import hashlib
import os
import re

from scenario import FOLDER_ID, is_kept

INVARIANTS = {
    "peer-index": "the peer has indexed exactly the folder the harness wrote",
    "copies": "every file on the phone is the peer's indexed version, or, while the session runs, one whole version of a file deleted on the peer",
    "complete": "every selected, indexed file is on the phone",
    "reuse": "a due rename moves the local copy: no download request for the new name, no copy left at the old one",
    "selection": "the app's selection and its copies are the expected selection",
    "catalogue": "catalogue rows are loadable and match the files one to one",
    "staging": "staging is empty, but for parts of files deleted on the peer while the session runs",
    "idle": "nothing is stuck: transfer idle, no failure, no hold, nothing to fetch, no app job running or pending",
    "crash": "the app did not crash",
}


def as_int(value):
    """JsonPrimitive.intOrNull: a number or a string of digits, never a boolean."""
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str) and re.fullmatch(r"-?\d+", value):
        return int(value)
    return None


def as_bool(value):
    """JsonPrimitive.booleanOrNull: true or false, also as a string; anything else is no value."""
    if isinstance(value, bool):
        return value
    return {"true": True, "false": False}.get(value) if isinstance(value, str) else None


def is_content(value):
    """JsonPrimitive.contentOrNull is not null: any JSON primitive but null."""
    return isinstance(value, (str, int, float, bool))


def staged_stem(path):
    """The bridge's staging name of a file without its suffix (engine/bridge/partial.go)."""
    return hashlib.sha256(f"{FOLDER_ID}\0{path}".encode()).hexdigest()


def is_primitive(value):
    """A JsonPrimitive, JsonNull included: not an object or an array."""
    return not isinstance(value, (dict, list))


def load_selection(selection):
    """SelectionStore.load on a present selection.json: (this run's folder's rules, None), or
    ({}, why) where the app falls back to the empty selection, or (rules, why) where it loads but
    journals unfinished removals."""
    def fail(why):
        return {}, f"selection.json {why}: {str(selection)[:200]}"
    if not isinstance(selection, dict):
        return fail("is not a JSON object")
    if as_int(selection.get("version")) != 3:
        return fail("is not version 3")
    folders = selection.get("folders", {})
    if not isinstance(folders, dict) or not all(isinstance(r, dict) for r in folders.values()):
        return fail("has folders that are not objects of rules")
    lists = {}
    for key in ("manual", "removing"):
        value = selection.get(key, {})
        if not isinstance(value, dict) or not all(isinstance(paths, list) and all(map(is_primitive, paths)) for paths in value.values()):
            return fail(f"has a {key!r} that is not an object of lists of paths")
        lists[key] = {folder: paths for folder, paths in value.items() if paths}
    cancelled = selection.get("cancelled", {})
    if not isinstance(cancelled, dict) or not all(isinstance(c, list) for c in cancelled.values()):
        return fail("has a 'cancelled' that is not an object of lists")
    raw = folders.get(FOLDER_ID, {})
    rules = {p: as_bool(k) for p, k in raw.items()}
    rules = {p: k for p, k in rules.items() if k is not None}
    if lists["removing"]:
        return rules, f"selection.json has pending removals: {lists['removing']}"
    return rules, None


def check(s, *, require_evidence=True):
    v = []
    ended = bool(s.get("session_ended"))
    model = s["model"]
    live = model["files"]
    deleted = set(model["deleted"])
    history = model["history"]

    # The peer's index is the harness's folder: names, sizes and mtimes.
    index = s["peer_index"]
    for path, entry in sorted(live.items()):
        got = index.get(path)
        if got is None:
            v.append(("peer-index", f"the peer has not indexed {path!r}"))
        elif got.get("size") != entry["size"] or (entry["mtime"] is not None and got.get("mtime") != entry["mtime"]):
            v.append(("peer-index", f"the peer indexed {path!r} with {got}, not size {entry['size']} and mtime {entry['mtime']}"))
    for path in sorted(set(index) - set(live)):
        v.append(("peer-index", f"the peer indexed {path!r}, which the harness did not write"))

    # selection.json as SelectionStore loads it; an absent file is the empty selection.
    app_files = s.get("app_files", [])
    rules, problem = load_selection(s.get("selection")) if "selection.json" in app_files else ({}, None)
    if problem:
        v.append(("selection", problem))
    interrupted_required = s.get("interrupted_required")
    temporary = ("selection.json.tmp", "catalogue.json.tmp") if interrupted_required is None else ("selection.json.tmp",)
    for name in temporary:
        if name in app_files:
            v.append(("selection" if name.startswith("selection") else "catalogue", f"{name} is left in files/"))

    # The expected selection against the app's selection and its copies.
    library = s["library"]["files"]
    expected = model.get("expected", {})
    for path in sorted(live):
        want = expected.get(path, False)
        kept = is_kept(rules, path)
        present = path in library
        if want is True:
            if not kept:
                v.append(("selection", f"{path!r} is selected, but the app does not keep it"))
            if not present and (interrupted_required is None or path in interrupted_required):
                v.append(("complete", f"{path!r} is selected and indexed but not on the phone"))
        elif want is False:
            if kept:
                v.append(("selection", f"{path!r} is not selected, but the app keeps it"))
            elif present:
                v.append(("selection", f"{path!r} is on the phone but not selected"))
        elif present and not kept:
            v.append(("selection", f"{path!r} is on the phone, but the app does not keep it"))
        elif kept and not present:
            v.append(("complete", f"{path!r} is kept, but not on the phone"))
    for path in model.get("old_rules", []):
        if not is_kept(rules, path):
            v.append(("selection", f"{path!r}, selected and renamed before its first copy, lost its rule"))
    cancelled = (s.get("selection") or {}).get("cancelled", {}) if "selection.json" in app_files and not problem else {}
    if ended and any(cancelled.values()):
        v.append(("selection", f"selection.json keeps cancelled moves after the session: {cancelled}"))

    # A due rename reuses the local copy.
    requests = s.get("requested_renames", s.get("republished"))  # replay the original publication-based format
    if require_evidence and model.get("moves") and not isinstance(requests, list):
        v.append(("evidence", "download request evidence is incomplete"))
    requested = set(requests) if isinstance(requests, list) else set()
    for new, old in sorted(model.get("moves", {}).items()):
        if new in requested:
            v.append(("reuse", f"{new!r}, a due rename of {old!r}, was requested for download"))
        if old in library:
            v.append(("reuse", f"{old!r} is still on the phone after its due rename to {new!r}"))

    # Copies on the phone.
    for path, copy in sorted(library.items()):
        if path in live:
            if copy["sha256"] != live[path]["sha256"]:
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

    # The catalogue: rows Catalogue.load accepts, one per copy, in this run's folder only.
    catalogue = s.get("catalogue")
    rows = []
    if "catalogue.json" not in app_files:
        pass
    elif not isinstance(catalogue, dict) or as_int(catalogue.get("version")) != 1 or not isinstance(catalogue.get("folders"), dict):
        v.append(("catalogue", f"catalogue.json is not a version 1 catalogue: {str(catalogue)[:200]}"))
    else:
        for folder, folder_rows in sorted(catalogue["folders"].items()):
            if not isinstance(folder_rows, list):
                v.append(("catalogue", f"the rows of folder {folder!r} are not a list"))
            elif folder != FOLDER_ID:
                v.append(("catalogue", f"{len(folder_rows)} rows for folder {folder!r}, which this run never shared"))
            else:
                rows = folder_rows
    by_name = {}
    for row in rows:
        if not isinstance(row, dict):
            v.append(("catalogue", f"a catalogue row is not an object: {str(row)[:100]}"))
            continue
        name = row.get("name")
        missing = [k for k in ("name", "modTime", "version", "blocksHash") if not is_content(row.get(k))]
        size = as_int(row.get("size"))
        if size is None or size < 0:
            missing.append("size")
        if missing:
            v.append(("catalogue", f"the row of {name!r} cannot be loaded: no valid {', '.join(missing)}"))
        if name in by_name:
            v.append(("catalogue", f"two catalogue rows for {name!r}"))
        by_name[name] = row
        if "from" in row:
            v.append(("catalogue", f"the row of {name!r} is a pending local move from {row['from']!r}"))
    for name in sorted(set(by_name) - set(library), key=str):
        v.append(("catalogue", f"a catalogue row for {name!r}, which is not on the phone"))
    # Native publication can precede the catalogue flush. A new copy with the right bytes may wait
    # for recovery, while a copy settled before the interruption must still have its durable row.
    required_rows = set(library) if interrupted_required is None else set(interrupted_required)
    for name in sorted((set(library) & required_rows) - set(by_name)):
        v.append(("catalogue", f"{name!r} is on the phone without a catalogue row"))
    for name in sorted(set(library) & set(by_name)):
        if as_int(by_name[name].get("size")) != library[name]["size"]:
            v.append(("catalogue", f"the row of {name!r} says {by_name[name].get('size')} bytes, the file has {library[name]['size']}"))

    allowed_stems = {staged_stem(p) for p in deleted}
    if interrupted_required is not None:
        allowed_stems.update(staged_stem(p) for p in live if expected.get(p) is True)
    for path in s["library"].get("staging", []):
        stem = os.path.basename(path).split(".", 1)[0]
        if not ended and stem in allowed_stems:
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
        v.append(("idle", f"an app job runs or waits to run: {job}"))

    crashes = s.get("crashes")
    if isinstance(crashes, list):
        v.extend(("crash", line) for line in crashes)
    elif require_evidence:
        v.append(("evidence", "crash buffer evidence is incomplete"))
    return v if interrupted_required is None else [(name, msg) for name, msg in v if name != "idle"]
