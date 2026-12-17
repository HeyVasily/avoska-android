"""Seeded scenarios and the harness's model of the peer folder. Pure: no device, no peer.

`generate(seed, rounds)` fixes every choice of a run: the steps of each round, their target
classes and draws, sizes and content IDs. Which concrete file a step hits is resolved at run time
from the model and, for "the file being downloaded", from the staging the phone shows; the run's
trace records the resolved value.
"""

import hashlib
import random

VERSION = 5
FOLDER_ID = "resilience"
FOLDER_LABEL = "Resilience"

# Step weights inside a burst.
PEER_STEPS = {"modify": 10, "rename": 8, "delete": 5, "create": 5}
APP_STEPS = {"select": 6, "deselect": 6, "reselect": 3, "sync": 6, "stop": 4, "resume": 4}
FAULT_STEPS = {"kill": 3, "wifi_off": 3}
TARGETS = {"active": 50, "selected": 25, "unselected": 15, "any": 10}
# Half of the renames in a burst are followed by a deselect of the new name: a race with its move.
RENAME_DESELECT = 0.5

DUE, OPEN = "due", "open"

LARGE = (24_000_000, 48_000_000)
SMALL = (1_000, 600_000)
MTIME_BASE = 1_780_000_000


def content_bytes(seed, content, size):
    """The bytes of content `content` in run `seed`: unique per content, the same on replay."""
    return hashlib.shake_256(f"avoska-resilience:{seed}:{content}".encode()).digest(size)


def phone_bytes(seed, size):
    """The bytes of a file added on the phone: SHA-256 of "seed:0", "seed:1", … one after another,
    as the app's debug command `addFile` writes them (EngineCommands.kt)."""
    out = bytearray()
    block = 0
    while len(out) < size:
        out += hashlib.sha256(f"{seed}:{block}".encode()).digest()
        block += 1
    return bytes(out[:size])


def content_mtime(content):
    """A whole-second mtime unique per content."""
    return MTIME_BASE + content * 60


def name_for(name_id, kind, directory=""):
    """A file name: spaces, brackets, `#`, `!` and a non-ASCII letter, never `:` or a backslash."""
    stem = {
        "video": f"Clip {name_id:03d}.mkv",
        # Not a video: those open in the built-in player instead of the viewer app.
        "action": f"Action {name_id:03d}.pdf",
        "notes": f"Notes [{name_id}] #{name_id % 7} !.txt",
        "cafe": f"Café {name_id:03d}.txt",
    }[kind]
    return f"{directory}/{stem}" if directory else stem


def generate(seed, rounds=3):
    rng = random.Random(f"avoska-resilience:{VERSION}:{seed}")
    counter = {"content": 0, "name": 0}

    def next_id(key):
        counter[key] += 1
        return counter[key]

    def new_file(size_range, kind=None, directory=None):
        return {
            "name_id": next_id("name"),
            "kind": kind or rng.choice(["video", "notes", "cafe"]),
            "dir": directory if directory is not None else rng.choice(["", "", "Series"]),
            "size": rng.randint(*size_range),
            "content": next_id("content"),
        }

    initial = [new_file(LARGE, "video", "") for _ in range(2)]
    initial += [new_file(LARGE, "video", "Series")]
    initial += [new_file(SMALL) for _ in range(5)]

    def weighted(table):
        names = sorted(table)
        return rng.choices(names, weights=[table[n] for n in names])[0]

    def target():
        return {"target": weighted(TARGETS), "pick": round(rng.random(), 6)}

    plan = []
    for number in range(rounds):
        # The anchor: round 1 selects it; from round 2 on, each round starts with its plain rename.
        if number == 0:
            anchor = {"op": "select", "anchor": True}
        else:
            anchor = {"op": "rename", "anchor": True, "name_id": next_id("name"), "move": False}
        # The kick-off makes sure a large, unfetched, selected file is in flight when the burst starts.
        kickoff = [anchor] + [
            {"op": "create", **new_file(LARGE, "video"), "select": True},
            {"op": "select", "target": "unselected", "pick": round(rng.random(), 6)},
            {"op": "sync"},
        ]
        burst = []
        wifi_off_at = None
        length = rng.randint(6, 9)
        for i in range(length):
            group = rng.choices(["peer", "app", "fault"], weights=[45, 40, 15])[0]
            op = weighted({"peer": PEER_STEPS, "app": APP_STEPS, "fault": FAULT_STEPS}[group])
            if op == "wifi_off" and wifi_off_at is not None:
                op = "wifi_on"
            step = {"op": op}
            if op in ("modify", "delete", "deselect"):
                step.update(target())
            elif op == "rename":
                step.update(target())
                step["name_id"] = next_id("name")
                step["move"] = rng.random() < 0.3
            elif op == "create":
                step.update(new_file(SMALL if rng.random() < 0.6 else LARGE))
            elif op in ("select", "reselect"):
                step.update({"target": "unselected", "pick": round(rng.random(), 6)})
            if op == "modify":
                step["size"] = rng.randint(*(LARGE if rng.random() < 0.5 else SMALL))
                step["content"] = next_id("content")
            burst.append(step)
            if op == "rename" and rng.random() < RENAME_DESELECT:
                burst.append({"op": "deselect", "target": "renamed", "pick": 0.0})
            if op == "wifi_off":
                wifi_off_at = i
            elif op == "wifi_on":
                wifi_off_at = None
            # A Wi-Fi flap: the network comes back one to three steps later, or at the heal.
            if wifi_off_at is not None and i - wifi_off_at >= rng.randint(1, 3):
                burst.append({"op": "wifi_on"})
                wifi_off_at = None
        plan.append({"kickoff": kickoff, "burst": burst})
    storage = {"op": "create", **new_file(LARGE, "video", ""), "select": True}
    download = {"op": "create", **new_file((12_000_000, 12_000_000), "action", "")}
    opening = {"op": "create", **new_file((LARGE[1], LARGE[1]), "action", ""), "select": True}
    rearm = {"op": "create", **new_file(LARGE, "video", ""), "select": True}
    # Changes from the phone, with a kill and a Wi-Fi flap during the switch: drawn last, so the
    # draws above stay as they were.
    phone = {"new": new_file((200_000, 600_000), "notes", "Series"), "rename_id": next_id("name"),
             "kill": round(rng.random(), 6), "delete": round(rng.random(), 6)}
    return {"version": VERSION, "seed": seed, "rounds": rounds, "folder": FOLDER_ID, "initial": initial,
            "plan": plan, "storage": storage, "download": download, "opening": opening, "rearm": rearm,
            "phone": phone}


def is_kept(rules, path):
    """SelectionStore.isKept: the nearest rule at or above the path decides."""
    p = path
    while True:
        if p in rules:
            return bool(rules[p])
        if p == "":
            return False
        p = p.rsplit("/", 1)[0] if "/" in p else ""


class Model:
    """The peer folder as the harness wrote it, and the selection the app must hold.

    `files` maps each live path to its content (a unique id per write, with its own mtime);
    `history` lists every content ever installed at a path, so a copy can be checked to be one
    whole version; `deleted` holds tombstoned paths.

    The expected selection is kept apart from the app's own (docs/verification.md, "Resilience
    suite"; docs/decisions.md, "Renames on the computer"):
    - `selected`: the names the app must keep: it acknowledged a select, or a passed checkpoint
      showed the copy of a renamed name (`settle`);
    - `settled`: selected names whose copy the last passed checkpoint confirmed and that no peer
      edit, deselect or delete has changed since: the phone must hold that copy;
    - `renamed`: every name a rename produced in this round; the generator selects none of them
      until the round's checkpoint, and deselects one only once the phone lists it (run.py);
    - `carry`: DUE when the phone held the current copy of a selected or carried name just before
      its rename, or the name was DUE and not edited since: the copy moves with its selection; a
      peer edit once the harness saw the move completed keeps the name DUE (`edited`), and the new
      content must arrive; OPEN for any other selected or carried name: absent and not kept, or
      present, kept and whole;
    - `moves`: {new name: old name} of this round's DUE renames, for the reuse check;
    - `old_rules`: selected names renamed before the phone held their copy: the app still keeps
      their rule, with which a copy published after the rename moves.
    - `anchor`: the file the generator's anchor steps hit: round 1 selects it, and each later
      round starts with its plain rename, so every run of two or more rounds checks `reuse`; no
      other step hits it.
    `expected(path)` is True (the copy must be there), False (no copy, not kept) or None (either).
    """

    def __init__(self, seed):
        self.seed = seed
        self.files = {}
        self.history = {}
        self.deleted = set()
        self.selected = set()
        self.settled = set()
        self.renamed = set()
        self.latest = None  # the name the latest rename produced, for the deselect that may follow it
        self.old_rules = set()
        self.edited = set()  # DUE names edited after their move: their content moves no more
        self.carry = {}
        self.moves = {}
        self.deselected = []  # for "reselect": names the user deselected, oldest first
        self.anchor = None  # the file of the anchor steps, which no other step touches

    def content(self, content, size):
        data = content_bytes(self.seed, content, size)
        return data, hashlib.sha256(data).hexdigest()

    def install(self, path, content, size, moved=False):
        """Records content `content` at `path`; returns its bytes and mtime for the peer. `moved`:
        the phone held the copy of a DUE `path` just before, so its move with the selection is done."""
        data, digest = self.content(content, size)
        self.files[path] = {"content": content, "size": size, "sha256": digest, "mtime": content_mtime(content)}
        self.history.setdefault(path, []).append(digest)
        self.deleted.discard(path)
        self.settled.discard(path)
        self.moves.pop(path, None)  # the new content downloads
        if path in self.carry and not (self.carry[path] == DUE and moved):
            self.carry[path] = OPEN  # a peer edit before the move races with it
        elif path in self.carry:
            self.edited.add(path)
        return data, content_mtime(content)

    def holds(self, path, sha256):
        """Whether a phone copy with this digest is the current content of `path`."""
        return path in self.files and sha256 == self.files[path]["sha256"]

    def must_hold(self, path):
        """Whether the phone must hold the current copy of `path` now: it is settled."""
        return path in self.settled

    def expected(self, path):
        if path in self.selected or self.carry.get(path) == DUE:
            return True
        return None if path in self.carry else False

    def expected_map(self):
        return {p: self.expected(p) for p in sorted(self.files)}

    def delete(self, path):
        self.files.pop(path)
        self.deleted.add(path)
        self.selected.discard(path)
        self.settled.discard(path)
        self.carry.pop(path, None)
        self.moves.pop(path, None)
        self.edited.discard(path)

    def rename(self, old, new, held):
        """The peer renames `old` to `new`; `held`: the phone has a catalogued copy of `old`'s
        current content, read just before the rename. Returns the carry of `new`."""
        chosen = old in self.selected or old in self.carry
        if (held and chosen) or (self.carry.get(old) == DUE and old not in self.edited):
            value = DUE
        elif chosen:
            value = OPEN
        else:
            value = None
        if old in self.selected and not held:
            self.old_rules.add(old)
        entry = self.files.pop(old)
        self.files[new] = entry
        self.history.setdefault(new, []).append(entry["sha256"])
        self.deleted.add(old)
        self.deleted.discard(new)
        for names in (self.selected, self.settled):
            names.discard(old)
        self.carry.pop(old, None)
        self.moves.pop(old, None)
        self.edited.discard(old)
        self.renamed.add(new)
        self.latest = new
        if old == self.anchor:
            self.anchor = new
        if value:
            self.carry[new] = value
        if value == DUE:
            self.moves[new] = old
        if old in self.deselected:
            self.deselected.remove(old)
        return value

    def select(self, path):
        self.selected.add(path)
        if path in self.deselected:
            self.deselected.remove(path)

    def deselect(self, path):
        self.selected.discard(path)
        self.settled.discard(path)
        self.carry.pop(path, None)
        self.moves.pop(path, None)
        self.edited.discard(path)
        if path not in self.deselected:
            self.deselected.append(path)

    def choosable(self, path):
        """A name a rename produced in this round is not selected before the round's checkpoint:
        a select races the move. A deselect may aim at it; run.py issues one once the phone lists
        the rename."""
        return path not in self.renamed

    def settle(self, present):
        """After a passed checkpoint: each carried name not selected becomes selected when its copy
        is on the phone (`present`, the library's paths), and every selected name on the phone is
        settled. Returns {carried name: selected}."""
        decided = {}
        for path in sorted(set(self.carry) - self.selected):
            decided[path] = path in present
            if decided[path]:
                self.selected.add(path)
        self.carry.clear()
        self.moves.clear()
        self.renamed.clear()
        self.old_rules.clear()
        self.edited.clear()
        self.settled = {p for p in self.selected if p in present}
        return decided

    def phone_new(self, path, data):
        """A file the phone added: once a computer has it, the peer holds it with the phone's
        modification time, which the harness does not set (None: any), and the phone keeps it."""
        digest = hashlib.sha256(data).hexdigest()
        self.files[path] = {"content": None, "size": len(data), "sha256": digest, "mtime": None}
        self.history.setdefault(path, []).append(digest)
        self.deleted.discard(path)
        self.select(path)

    def phone_rename(self, old, new):
        """The phone renamed `old`: the peer moves its file, and the phone keeps the new name."""
        entry = self.files.pop(old)
        self.files[new] = entry
        self.history.setdefault(new, []).append(entry["sha256"])
        self.deleted.add(old)
        self.deleted.discard(new)
        for names in (self.selected, self.settled):
            names.discard(old)
        self.select(new)
        if old in self.deselected:
            self.deselected.remove(old)

    def selected_paths(self):
        return sorted(p for p in self.files if self.expected(p) is True)

    def live(self):
        return sorted(self.files)

    def candidates(self, target, active=()):
        """The live paths of a target class; an empty class falls back to the next one: the file
        being downloaded, then selected files, then any file; the name the latest rename of this
        round produced (not the anchor), then unselected files."""
        if target == "active":
            found = sorted(p for p in active if p in self.files)
            return found or self.candidates("selected")
        if target == "selected":
            return self.selected_paths() or self.live()
        if target == "renamed":
            latest = self.latest
            if latest in self.renamed and latest in self.files and latest != self.anchor:
                return [latest]
            return self.candidates("unselected")
        if target == "unselected":
            return [p for p in self.live() if self.expected(p) is not True] or self.live()
        return self.live()

    def resolve(self, step, active=()):
        """The live path a step hits, or None when there is no candidate. An anchor step hits the
        anchor, first the smallest initial file; no other step does."""
        if step.get("anchor"):
            if self.anchor is None:
                self.anchor = min(self.live(), key=lambda p: (self.files[p]["size"], p))
            return self.anchor
        if step["op"] == "reselect":
            found = [p for p in self.deselected if p in self.files and self.choosable(p) and p != self.anchor]
            if found:
                return found[min(int(step["pick"] * len(found)), len(found) - 1)]
        found = [p for p in self.candidates(step.get("target", "any"), active) if p != self.anchor]
        if step["op"] in ("select", "reselect"):
            found = [p for p in found if self.choosable(p)]
        if not found:
            return None
        return found[min(int(step["pick"] * len(found)), len(found) - 1)]

    def new_path(self, step, old=None):
        """The path a create or rename writes: a fresh name in the step's or the old directory."""
        if old is None:
            return name_for(step["name_id"], step["kind"], step["dir"])
        directory = old.rsplit("/", 1)[0] if "/" in old else ""
        if step.get("move"):
            directory = "" if directory else "Series"
        kind = "video" if old.endswith(".mkv") else ("cafe" if "Caf" in old.rsplit("/", 1)[-1] else "notes")
        return name_for(step["name_id"], kind, directory)
