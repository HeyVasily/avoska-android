"""The model and the oracle against a small reference app that follows the app's selection rules.

The reference app has the three clocks of the real one, each running late at random points:
- `receive`: the phone's index (Syncthing's) takes the peer's current one; the app lists those names;
- `reconcile`: the app's folder read: a tombstoned copy moves to the new name of the same content
  when that name is kept, or when its old name is kept and the content is not declined (then
  followMove keeps the new name); every kept name whose copy is missing or old is fetched;
- `complete`: fetched copies are published, also after the peer renamed them.
A deselect of a listed name declines its content (docs/decisions.md, "A deselect wins over a
move"); the session's end removes the tombstoned copies and ends the declines.

A correct reference app passes every random scenario; an app with one broken rule fails."""

import os
import random
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import oracle  # noqa: E402
import scenario  # noqa: E402
from scenario import is_kept  # noqa: E402

PATH_STEPS = ("modify", "rename", "delete", "select", "reselect", "deselect")


class ReferenceApp:
    def __init__(self):
        self.known = {}  # the phone's index: path -> (sha256, size)
        self.rules = {}
        self.library = {}  # path -> (sha256, size)
        self.fetching = {}  # path -> (sha256, size), published by `complete`
        self.declined = {}  # path -> content
        self.moved_in = set()

    def select(self, path):
        self.rules[path] = True
        self.declined.pop(path, None)

    def deselect(self, path):
        # The generator selects files only, and no folder rule keeps them: the rule goes.
        self.rules.pop(path, None)
        self.library.pop(path, None)
        self.fetching.pop(path, None)
        if path in self.known:
            self.declined[path] = self.known[path]

    def receive(self, index):
        self.known = dict(index)

    def may_move(self, old, new, copy):
        return is_kept(self.rules, new) or (is_kept(self.rules, old) and copy not in self.declined.values())

    def reconcile(self):
        for old in sorted(p for p in self.library if p not in self.known):
            copy = self.library[old]
            new = next((q for q, entry in sorted(self.known.items()) if entry == copy and q not in self.library), None)
            if new is not None and self.may_move(old, new, copy):
                del self.library[old]
                self.library[new] = copy
                self.moved_in.add(new)
                self.follow_move(old, new)
        for path, entry in sorted(self.known.items()):
            if is_kept(self.rules, path) and self.library.get(path) != entry:
                self.fetching[path] = entry

    def follow_move(self, old, new):
        if is_kept(self.rules, old) and not is_kept(self.rules, new) and new not in self.declined:
            self.rules[new] = True

    def complete(self):
        for path, entry in sorted(self.fetching.items()):
            if is_kept(self.rules, path):
                self.library[path] = entry
        self.fetching.clear()

    def end_session(self):
        for path in [p for p in self.library if p not in self.known]:
            del self.library[path]
        self.declined.clear()


class TodaysFollowMove(ReferenceApp):
    """The app before the fix: a deselect declines nothing, and followMove keeps the new name."""

    def deselect(self, path):
        super().deselect(path)
        self.declined.pop(path, None)


class SelectsByItself(ReferenceApp):
    def reconcile(self):
        for path in self.known:
            self.rules[path] = True
        super().reconcile()


class DoesNotMove(ReferenceApp):
    def may_move(self, old, new, copy):
        return False


class DropsAMovedSelectionAfterAnEdit(ReferenceApp):
    def reconcile(self):
        for path in sorted(self.moved_in & set(self.library)):
            if self.known.get(path, self.library[path]) != self.library[path]:
                self.rules.pop(path, None)
                self.library.pop(path)
                self.moved_in.discard(path)
        super().reconcile()


class Harness:
    """The run's steps on the model, the peer's index and the reference app, without a device."""

    def __init__(self, seed, app):
        self.model = scenario.Model(seed)
        self.app = app
        self.skipped = 0

    def index(self):
        return {p: (e["sha256"], e["size"]) for p, e in self.model.files.items()}

    def learn(self):
        """The index arrives and the app reads the folder and finishes its downloads."""
        self.app.receive(self.index())
        self.app.reconcile()
        self.app.complete()

    def create(self, path, content=None, size=10, select=False):
        self.model.install(path, content or len(self.model.history) + 1000, size)
        if select:
            self.select(path)

    def modify(self, path, content, size=20):
        self.model.install(path, content, size)

    def rename(self, old, new, learn_between=False):
        copy = self.app.library.get(old)
        held = self.model.holds(old, copy[0] if copy else "")
        if learn_between:
            self.learn()  # the app moves on between the read and the rename
        return self.model.rename(old, new, held)

    def delete(self, path):
        self.model.delete(path)

    def select(self, path):
        self.app.select(path)
        self.model.select(path)

    def deselect(self, path, gate=True):
        """As run.py: a renamed name is deselected only once the phone lists it."""
        if gate and path in self.model.carry and path not in self.app.known:
            self.skipped += 1
            return False
        self.app.deselect(path)
        self.model.deselect(path)
        return True

    def snapshot(self, ended):
        m, app = self.model, self.app
        return {
            "model": {"files": {p: {k: e[k] for k in ("size", "sha256", "mtime")} for p, e in m.files.items()},
                      "deleted": sorted(m.deleted), "history": m.history, "expected": m.expected_map()},
            "peer_index": {p: {"size": e["size"], "mtime": e["mtime"]} for p, e in m.files.items()},
            "library": {"files": {p: {"size": size, "sha256": sha} for p, (sha, size) in app.library.items()},
                        "staging": [], "other": []},
            "app_files": ["catalogue.json", "selection.json"],
            "catalogue": {"version": 1, "folders": {scenario.FOLDER_ID: [
                {"name": p, "size": size, "modTime": "t", "version": "v", "blocksHash": "b"} for p, (_, size) in app.library.items()]}},
            "selection": {"version": 3, "folders": {scenario.FOLDER_ID: dict(app.rules)}, "manual": {}, "removing": {},
                          "declined": {scenario.FOLDER_ID: {p: f"{size}:{sha}" for p, (sha, size) in app.declined.items()}}},
            "probe": {"transfer": {"phase": "IDLE"}, "engine": {"running": not ended}, "session": {"holds": 0},
                      "reconcile": {"auto": {scenario.FOLDER_ID: 0}}},
            "active_jobs": [], "crashes": [], "session_ended": ended,
        }

    def converge(self):
        for _ in range(10):
            before = (dict(self.app.library), dict(self.app.rules))
            self.learn()
            if (self.app.library, self.app.rules) == before:
                return
        raise AssertionError("the reference app does not converge")

    def checkpoint(self, ended=False):
        """The converged checkpoint: every violation, and `settle` when there is none."""
        if ended:
            self.app.end_session()
        else:
            self.converge()
        violations = oracle.check(self.snapshot(ended))
        if not violations:
            self.model.settle(set(self.app.library))
        return violations


def play(seed, app, rounds=3, gate=True):
    """A generated scenario on the reference app, with each clock running late at random; (round,
    violations) of the first failed checkpoint, or None."""
    s = scenario.generate(seed, rounds)
    h = Harness(seed, app)
    lag = random.Random(f"lag:{seed}")
    for f in s["initial"]:
        h.model.install(h.model.new_path(f), f["content"], f["size"])
    h.learn()
    for number, rnd in enumerate(s["plan"], 1):
        for step in rnd["kickoff"] + rnd["burst"]:
            op = step["op"]
            path = h.model.resolve(step) if op in PATH_STEPS else None
            if op == "create":
                h.create(h.model.new_path(step), step["content"], step["size"], step.get("select", False))
            elif path is None:
                pass
            elif op == "modify":
                h.modify(path, step["content"], step["size"])
            elif op == "rename":
                h.rename(path, h.model.new_path(step, path), learn_between=lag.random() < 0.2)
            elif op == "delete":
                h.delete(path)
            elif op in ("select", "reselect"):
                h.select(path)
            elif op == "deselect":
                h.deselect(path, gate)
            for clock in (lambda: h.app.receive(h.index()), h.app.reconcile, h.app.complete):
                if lag.random() < 0.4:
                    clock()
        for ended in (False, True):
            violations = h.checkpoint(ended)
            if violations:
                return number, violations
    return None


def invariants(violations):
    return {i for i, _ in violations}


class ReferenceAppTest(unittest.TestCase):
    def setUp(self):
        # Names, not bytes, matter here: a short stand-in for each content keeps the test fast.
        self.content_bytes = scenario.content_bytes
        scenario.content_bytes = lambda seed, content, size: f"{seed}:{content}:{size}".encode()

    def tearDown(self):
        scenario.content_bytes = self.content_bytes

    def harness(self, app=None):
        return Harness(1, app or ReferenceApp())

    def test_a_correct_app_passes_every_random_scenario(self):
        for seed in range(300):
            self.assertIsNone(play(seed, ReferenceApp()), f"seed {seed}")

    def test_an_app_that_loses_a_settled_copy_fails(self):
        h = self.harness()
        h.create("A", select=True)
        # The phone has no copy when the harness looks, then fetches it before the rename.
        self.assertEqual(scenario.OPEN, h.rename("A", "B", learn_between=True))
        self.assertEqual([], h.checkpoint())
        self.assertEqual({"B": True}, h.model.expected_map(), "settled: the app moved the copy")
        h.app.rules.pop("B")
        h.app.library.pop("B")
        self.assertEqual({"selection", "complete"}, invariants(h.checkpoint()))

    def test_an_app_that_drops_a_moved_selection_after_a_peer_edit_fails(self):
        for app, want in ((ReferenceApp(), set()), (DropsAMovedSelectionAfterAnEdit(), {"selection", "complete"})):
            with self.subTest(app=type(app).__name__):
                h = self.harness(app)
                h.create("A", select=True)
                h.learn()
                self.assertEqual(scenario.DUE, h.rename("A", "B"))
                self.assertEqual([], h.checkpoint())
                h.modify("B", 2)
                self.assertEqual(want, invariants(h.checkpoint()))

    def test_an_app_that_selects_a_name_by_itself_fails(self):
        h = self.harness(SelectsByItself())
        h.create("A")
        self.assertEqual({"selection"}, invariants(h.checkpoint()))
        for seed in range(10):
            self.assertIsNotNone(play(seed, SelectsByItself()), f"seed {seed}")

    def test_an_app_that_does_not_move_a_held_copy_fails(self):
        h = self.harness(DoesNotMove())
        h.create("A", select=True)
        h.learn()
        self.assertEqual(scenario.DUE, h.rename("A", "B"))
        self.assertEqual({"selection", "complete"}, invariants(h.checkpoint()))
        self.assertTrue([seed for seed in range(40) if play(seed, DoesNotMove())], "some random scenario renames a held copy")

    def test_a_deselect_wins_over_a_pending_move_and_a_later_rename(self):
        for app, want in ((ReferenceApp(), set()), (TodaysFollowMove(), {"selection"})):
            with self.subTest(app=type(app).__name__):
                h = self.harness(app)
                h.create("A", select=True)
                h.learn()
                h.rename("A", "B")
                h.app.receive(h.index())  # listed, not yet moved
                self.assertTrue(h.deselect("B"))
                h.rename("B", "C")
                self.assertEqual({"C": False}, h.model.expected_map())
                self.assertEqual(want, invariants(h.checkpoint()))

    def test_a_deselect_wins_over_a_copy_published_after_it(self):
        h = self.harness()
        h.create("A", select=True)
        h.app.receive(h.index())
        h.app.reconcile()  # A is being fetched
        self.assertEqual(scenario.OPEN, h.rename("A", "B"))
        h.app.receive(h.index())
        self.assertTrue(h.deselect("B"))
        h.app.complete()  # A is published after the deselect
        h.rename("B", "C")
        self.assertEqual([], h.checkpoint())

    def test_a_move_over_a_deselect_fails(self):
        failed = [seed for seed in range(300) if play(seed, TodaysFollowMove())]
        self.assertTrue(failed, "random scenarios deselect a name before its move")
        self.assertIsNone(play(failed[0], ReferenceApp()))

    def test_a_deselect_of_a_name_not_listed_yet_need_not_win(self):
        h = self.harness()
        h.create("A", select=True)
        h.learn()
        h.rename("A", "B")
        self.assertFalse(h.deselect("B"), "the harness waits until the phone lists B")
        self.assertTrue(h.deselect("B", gate=False))
        self.assertEqual({"selection"}, invariants(h.checkpoint()), "unlisted, the deselect loses to the move")


if __name__ == "__main__":
    unittest.main()
