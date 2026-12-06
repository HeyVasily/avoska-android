"""Seeded scenarios and the harness's model of the peer folder. Pure: no device, no peer.

`generate(seed, rounds)` fixes every choice of a run: the steps of each round, their target
classes and draws, sizes and content IDs. Which concrete file a step hits is resolved at run time
from the model and, for "the file being downloaded", from the staging the phone shows; the run's
trace records the resolved value.
"""

import hashlib
import random

VERSION = 1
FOLDER_ID = "resilience"
FOLDER_LABEL = "Resilience"

# Step weights inside a burst.
PEER_STEPS = {"modify": 10, "rename": 8, "delete": 5, "create": 5}
APP_STEPS = {"select": 6, "deselect": 6, "reselect": 3, "sync": 6, "stop": 4, "resume": 4}
FAULT_STEPS = {"kill": 3, "wifi_off": 3}
TARGETS = {"active": 50, "selected": 25, "unselected": 15, "any": 10}

LARGE = (24_000_000, 48_000_000)
SMALL = (1_000, 600_000)
MTIME_BASE = 1_780_000_000


def content_bytes(seed, content, size):
    """The bytes of content `content` in run `seed`: unique per content, the same on replay."""
    return hashlib.shake_256(f"avoska-resilience:{seed}:{content}".encode()).digest(size)


def content_mtime(content):
    """A whole-second mtime unique per content."""
    return MTIME_BASE + content * 60


def name_for(name_id, kind, directory=""):
    """A file name: spaces, brackets, `#`, `!` and a non-ASCII letter, never `:` or a backslash."""
    stem = {
        "video": f"Clip {name_id:03d}.mkv",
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
    for _ in range(rounds):
        # The kick-off makes sure a large, unfetched, selected file is in flight when the burst starts.
        kickoff = [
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
            if op == "wifi_off":
                wifi_off_at = i
            elif op == "wifi_on":
                wifi_off_at = None
            # A Wi-Fi flap: the network comes back one to three steps later, or at the heal.
            if wifi_off_at is not None and i - wifi_off_at >= rng.randint(1, 3):
                burst.append({"op": "wifi_on"})
                wifi_off_at = None
        plan.append({"kickoff": kickoff, "burst": burst})
    return {"version": VERSION, "seed": seed, "rounds": rounds, "folder": FOLDER_ID, "initial": initial, "plan": plan}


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

    The expected selection is kept apart from the app's own and follows content, not names:
    - `explicit`: the user's last select or deselect of a name;
    - `published`: the contents the phone was seen to hold (`observe`);
    - `carried`: what a rename brought to a name: the expectation of the old name, True when that
      content was published (the app moves the copy and its selection), None (either) when it was
      not (docs/decisions.md, "Rename before the first copy"), False when the old name was not
      selected. A newer content at that name turns True into None: the obligation belongs to the
      published content.
    `expected(path)` is True (the content's copy must be there), False (no copy, not kept) or None.
    """

    def __init__(self, seed):
        self.seed = seed
        self.files = {}
        self.history = {}
        self.deleted = set()
        self.explicit = {}
        self.carried = {}
        self.published = set()
        self.by_sha = {}
        self.deselected = []

    def content(self, content, size):
        data = content_bytes(self.seed, content, size)
        return data, hashlib.sha256(data).hexdigest()

    def install(self, path, content, size):
        """Records content `content` at `path`; returns its bytes and mtime for the peer."""
        data, digest = self.content(content, size)
        self.files[path] = {"content": content, "size": size, "sha256": digest, "mtime": content_mtime(content)}
        self.history.setdefault(path, []).append(digest)
        self.by_sha[digest] = content
        self.deleted.discard(path)
        if self.carried.get(path) is True:
            # The obligation went with the published content, which the peer no longer indexes;
            # the newer version is optional until the user chooses this name.
            self.carried[path] = None
        return data, content_mtime(content)

    def observe(self, sha256):
        """The phone holds a whole copy with this digest: its content is published."""
        if sha256 in self.by_sha:
            self.published.add(self.by_sha[sha256])

    def expected(self, path):
        if path in self.explicit:
            return self.explicit[path]
        return self.carried.get(path, False)

    def expected_map(self):
        return {p: self.expected(p) for p in sorted(self.files)}

    def delete(self, path):
        self.files.pop(path)
        self.deleted.add(path)
        self.explicit.pop(path, None)
        self.carried.pop(path, None)

    def rename(self, old, new):
        was = self.expected(old)
        entry = self.files.pop(old)
        self.files[new] = entry
        self.history.setdefault(new, []).append(entry["sha256"])
        self.deleted.add(old)
        self.deleted.discard(new)
        self.explicit.pop(old, None)
        self.carried.pop(old, None)
        if was is False:
            self.carried[new] = False
        else:
            self.carried[new] = True if entry["content"] in self.published else None
        if old in self.deselected:
            self.deselected.remove(old)

    def select(self, path):
        self.explicit[path] = True
        if path in self.deselected:
            self.deselected.remove(path)

    def deselect(self, path):
        self.explicit[path] = False
        if path not in self.deselected:
            self.deselected.append(path)

    def selected(self):
        return sorted(p for p in self.files if self.expected(p) is True)

    def live(self):
        return sorted(self.files)

    def candidates(self, target, active=()):
        """The live paths of a target class; an empty class falls back to the next one: the file
        being downloaded, then selected files, then any file."""
        if target == "active":
            found = sorted(p for p in active if p in self.files)
            return found or self.candidates("selected")
        if target == "selected":
            return self.selected() or self.live()
        if target == "unselected":
            return [p for p in self.live() if self.expected(p) is not True] or self.live()
        return self.live()

    def resolve(self, step, active=()):
        """The live path a step hits, or None when there is no candidate."""
        if step["op"] == "reselect":
            found = [p for p in self.deselected if p in self.files]
            if found:
                return found[min(int(step["pick"] * len(found)), len(found) - 1)]
        found = self.candidates(step.get("target", "any"), active)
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
