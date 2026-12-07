"""The model and the oracle against a small reference app that follows the app's selection rules.

The reference app has the three clocks of the real one, each running late at random points:
- `receive`: the phone's index (Syncthing's) takes the peer's current one; the app lists those names;
- `reconcile`: the app's folder read: a tombstoned copy moves to the new name of the same content
  when that name is kept, or when its old name is kept (then followMove keeps the new name);
  every kept name whose copy is missing or old is fetched;
- `complete`: fetched copies are published, also after the peer renamed them.
The session's end removes the tombstoned copies.

A plain rename of a settled copy must move the copy and its selection; in a race the new name may
arrive selected or not (docs/decisions.md, "Renames on the computer"). A correct app passes every
random scenario; an app that breaks one rule, leaves a copy without its selection, or loses a
settled copy fails."""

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
        self.moved_in = set()
        self.requested = set()  # every name passed to the native download bridge
        self.published = set()

    def select(self, path):
        self.rules[path] = True

    def deselect(self, path):
        # The generator selects files only, and no folder rule keeps them: the rule goes.
        self.rules.pop(path, None)
        self.library.pop(path, None)
        self.fetching.pop(path, None)

    def receive(self, index):
        self.known = dict(index)

    def may_move(self, old, new, copy):
        return is_kept(self.rules, new) or is_kept(self.rules, old)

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
                self.request(path, entry)

    def request(self, path, entry):
        self.requested.add(path)
        self.fetching[path] = entry

    def die(self):
        self.fetching.clear()

    def follow_move(self, old, new):
        # SelectionStore.followMove: the old name is kept, so the new name is kept too.
        if is_kept(self.rules, old) and not is_kept(self.rules, new):
            self.rules[new] = True

    def complete(self):
        for path, entry in sorted(self.fetching.items()):
            if is_kept(self.rules, path):
                self.library[path] = entry
                self.published.add(path)
        self.fetching.clear()

    def end_session(self):
        for path in [p for p in self.library if p not in self.known]:
            del self.library[path]


class MovesWithoutTheSelection(ReferenceApp):
    def follow_move(self, old, new):
        pass


class SelectsByItself(ReferenceApp):
    def reconcile(self):
        for path in self.known:
            self.rules[path] = True
        super().reconcile()


class DoesNotMove(ReferenceApp):
    def may_move(self, old, new, copy):
        return False


class DownloadsTheRenameAgain(ReferenceApp):
    """Drops the old copy, keeps the new name and downloads the same bytes again."""

    def reconcile(self):
        for old in sorted(p for p in self.library if p not in self.known):
            new = next((q for q, entry in sorted(self.known.items()) if entry == self.library[old]), None)
            if new is not None and is_kept(self.rules, old):
                del self.library[old]
                self.follow_move(old, new)
        super().reconcile()


class DropsAMovedSelectionAfterAnEdit(ReferenceApp):
    def reconcile(self):
        for path in sorted(self.moved_in & set(self.library)):
            if self.known.get(path, self.library[path]) != self.library[path]:
                self.rules.pop(path, None)
                self.library.pop(path)
                self.moved_in.discard(path)
        super().reconcile()


class Lost(Exception):
    """A settled copy was missing at a rename."""


class Harness:
    """The run's steps on the model, the peer's index and the reference app, without a device."""

    def __init__(self, seed, app):
        self.model = scenario.Model(seed)
        self.app = app
        self.reused = 0  # plain renames that a passed checkpoint during the session checked
        self.anchored = 0  # of those, the anchor's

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

    def rename(self, old, new):
        """As run.py: a settled copy must be there just before the rename."""
        copy = self.app.library.get(old)
        held = self.model.holds(old, copy[0] if copy else "")
        if self.model.must_hold(old) and not held:
            raise Lost(old)
        return self.model.rename(old, new, held)

    def delete(self, path):
        self.model.delete(path)

    def select(self, path):
        self.app.select(path)
        self.model.select(path)

    def deselect(self, path):
        self.app.deselect(path)
        self.model.deselect(path)

    def snapshot(self, ended):
        m, app = self.model, self.app
        return {
            "model": {"files": {p: {k: e[k] for k in ("size", "sha256", "mtime")} for p, e in m.files.items()},
                      "deleted": sorted(m.deleted), "history": m.history, "expected": m.expected_map(),
                      "moves": dict(m.moves)},
            "requested_renames": sorted(m.moves.keys() & app.requested),
            "peer_index": {p: {"size": e["size"], "mtime": e["mtime"]} for p, e in m.files.items()},
            "library": {"files": {p: {"size": size, "sha256": sha} for p, (sha, size) in app.library.items()},
                        "staging": [], "other": []},
            "app_files": ["catalogue.json", "selection.json"],
            "catalogue": {"version": 1, "folders": {scenario.FOLDER_ID: [
                {"name": p, "size": size, "modTime": "t", "version": "v", "blocksHash": "b"} for p, (_, size) in app.library.items()]}},
            "selection": {"version": 3, "folders": {scenario.FOLDER_ID: dict(app.rules)}, "manual": {}, "removing": {}},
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
        if not violations and not ended:
            self.reused += len(self.model.moves)
            self.anchored += self.model.anchor in self.model.moves
        if not violations:
            self.model.settle(set(self.app.library))
        return violations


def play_steps(h, steps, lag):
    for step in steps:
        op = step["op"]
        path = h.model.resolve(step) if op in PATH_STEPS else None
        if op == "create":
            h.create(h.model.new_path(step), step["content"], step["size"], step.get("select", False))
        elif path is None:
            pass
        elif op == "modify":
            h.modify(path, step["content"], step["size"])
        elif op == "rename":
            h.rename(path, h.model.new_path(step, path))
        elif op == "delete":
            h.delete(path)
        elif op in ("select", "reselect"):
            h.select(path)
        elif op == "deselect":
            h.deselect(path)
        for clock in (lambda: h.app.receive(h.index()), h.app.reconcile, h.app.complete):
            if lag.random() < 0.4:
                clock()


def play(seed, app, rounds=3, harness=None):
    """A generated scenario on the reference app, with each clock running late at random; (round,
    violations) of the first failure, or None. `harness` (a list) receives the harness."""
    s = scenario.generate(seed, rounds)
    h = Harness(seed, app)
    if harness is not None:
        harness.append(h)
    lag = random.Random(f"lag:{seed}")
    for f in s["initial"]:
        h.model.install(h.model.new_path(f), f["content"], f["size"])
    h.learn()
    for number, rnd in enumerate(s["plan"], 1):
        try:
            play_steps(h, rnd["kickoff"] + rnd["burst"], lag)
        except Lost as e:
            return number, [("complete", f"{e} lost its settled copy before a rename")]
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

    def test_every_round_from_the_second_checks_a_plain_rename(self):
        for rounds in (2, 3):
            for seed in range(200):
                out = []
                self.assertIsNone(play(seed, ReferenceApp(), rounds, out), f"seed {seed}")
                self.assertEqual(rounds - 1, out[0].anchored, f"seed {seed}, {rounds} rounds")
                self.assertGreaterEqual(out[0].reused, out[0].anchored)

    def test_no_other_step_hits_the_anchor(self):
        for seed in range(40):
            s = scenario.generate(seed, 3)
            m = scenario.Model(seed)
            for f in s["initial"]:
                m.install(m.new_path(f), f["content"], f["size"])
            for rnd in s["plan"]:
                for step in rnd["kickoff"] + rnd["burst"]:
                    if step["op"] in PATH_STEPS and not step.get("anchor"):
                        for active in ([], m.live()):
                            self.assertNotEqual(m.anchor, m.resolve(step, active), f"seed {seed}: {step}")
                    elif step.get("anchor"):
                        path = m.resolve(step)
                        if step["op"] == "rename":
                            m.rename(path, m.new_path(step, path), held=True)
                        else:
                            m.select(path)

    def settled_a(self, app=None):
        """A harness where A is selected, on the phone and confirmed by a passed checkpoint."""
        h = self.harness(app)
        h.create("A", select=True)
        h.create("other")
        self.assertEqual([], h.checkpoint())
        self.assertTrue(h.model.must_hold("A"))
        return h

    def test_a_plain_rename_moves_the_copy_and_its_selection(self):
        for app, want in ((ReferenceApp(), set()), (DoesNotMove(), {"selection", "complete", "reuse"}),
                          (DownloadsTheRenameAgain(), {"reuse"})):
            with self.subTest(app=type(app).__name__):
                h = self.settled_a(app)
                self.assertEqual(scenario.DUE, h.rename("A", "B"))
                self.assertEqual(want, invariants(h.checkpoint()))
        self.assertTrue([seed for seed in range(100) if play(seed, DoesNotMove())], "random plain renames")
        self.assertTrue([seed for seed in range(100) if play(seed, DownloadsTheRenameAgain())], "random plain renames")

    def test_races_with_a_rename_may_lose_the_new_name(self):
        def race(steps):
            for app in (ReferenceApp(), DoesNotMove()):
                h = self.harness(app)
                h.create("A", select=True)
                steps(h)
                self.assertEqual([], h.checkpoint(), type(app).__name__)
                self.assertEqual({}, h.model.carry)
        # The rename while the copy is still downloading.
        race(lambda h: (h.app.receive(h.index()), h.app.reconcile(), h.rename("A", "B"), h.app.complete()))
        # A chain, and a peer edit after a plain rename.
        def chain(h):
            self.assertEqual([], h.checkpoint())
            h.rename("A", "B")
            h.rename("B", "C")
        race(chain)
        def edit(h):
            self.assertEqual([], h.checkpoint())
            h.rename("A", "B")
            h.learn()
            h.modify("B", 5)
        race(edit)

    def test_requesting_a_rename_destination_fails_reuse_even_if_the_app_dies_before_publication(self):
        h = self.settled_a()
        self.assertEqual(scenario.DUE, h.rename("A", "B"))
        h.app.request("B", h.index()["B"])
        h.app.die()
        self.assertEqual({"reuse"}, invariants(h.checkpoint()))
        self.assertIn("B", h.app.library)
        self.assertNotIn("B", h.app.published)

    def test_a_settled_copy_lost_before_a_rename_fails(self):
        h = self.settled_a()
        h.app.library.pop("A")  # no deselect, no peer delete, no peer edit
        with self.assertRaises(Lost):
            h.rename("A", "B")
        h = self.settled_a()
        h.select("A")  # a repeated select makes the rename a race, and A must still be there
        h.app.library.pop("A")
        with self.assertRaises(Lost):
            h.rename("A", "B")
        h = self.settled_a()
        h.app.library.pop("A")
        h.modify("A", 9)  # a peer edit is a reason
        self.assertEqual(scenario.OPEN, h.rename("A", "B"))

    def test_an_app_that_loses_a_settled_copy_fails(self):
        h = self.harness()
        h.create("A", select=True)
        h.learn()
        h.rename("A", "B")
        self.assertEqual({"B": None}, h.model.expected_map())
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
                h.rename("A", "B")
                self.assertEqual([], h.checkpoint())
                h.modify("B", 2)
                self.assertEqual(want, invariants(h.checkpoint()))

    def test_an_app_that_selects_a_name_by_itself_fails(self):
        h = self.harness(SelectsByItself())
        h.create("A")
        self.assertEqual({"selection"}, invariants(h.checkpoint()))
        for seed in range(10):
            self.assertIsNotNone(play(seed, SelectsByItself()), f"seed {seed}")

    def test_an_app_that_leaves_a_moved_copy_without_its_selection_fails(self):
        h = self.harness(MovesWithoutTheSelection())
        h.create("A", select=True)
        h.learn()
        h.rename("A", "B")
        self.assertEqual({"selection"}, invariants(h.checkpoint()))
        self.assertTrue([seed for seed in range(100) if play(seed, MovesWithoutTheSelection())])

    def test_an_explicit_choice_of_a_name_never_renamed_is_exact(self):
        h = self.harness(DoesNotMove())
        h.create("A", select=True)
        h.create("C")
        self.assertEqual([], h.checkpoint())
        h.app.rules.pop("A")
        self.assertEqual({"selection"}, invariants(h.checkpoint()))

    def test_a_choice_racing_a_move_fails_without_the_restriction(self):
        h = self.harness()
        h.create("A", select=True)
        h.learn()
        h.rename("A", "B")
        h.app.receive(h.index())
        h.deselect("B")  # what the generator never does in the round of the rename
        self.assertEqual({"selection"}, invariants(h.checkpoint()), "followMove keeps B over the deselect")
        choosable = scenario.Model.choosable
        scenario.Model.choosable = lambda self, path: True
        try:
            failed = [seed for seed in range(300) if play(seed, ReferenceApp())]
        finally:
            scenario.Model.choosable = choosable
        self.assertTrue(failed, "without the restriction, random scenarios deselect a pending move")


if __name__ == "__main__":
    unittest.main()
