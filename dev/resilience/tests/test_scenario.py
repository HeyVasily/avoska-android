"""The generator is fixed by its seed, and its scenarios play on the model without a device."""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import scenario  # noqa: E402

OPS = set(scenario.PEER_STEPS) | set(scenario.APP_STEPS) | set(scenario.FAULT_STEPS) | {"wifi_on"}


class GeneratorTest(unittest.TestCase):
    def test_a_seed_gives_the_same_scenario(self):
        for seed in (1, 42, 987654321):
            self.assertEqual(scenario.generate(seed, 3), scenario.generate(seed, 3))

    def test_seeds_differ(self):
        self.assertNotEqual(scenario.generate(1, 3)["plan"], scenario.generate(2, 3)["plan"])

    def test_a_pinned_seed_keeps_its_steps(self):
        # A change of the generator changes this list: bump scenario.VERSION with it, since a seed
        # then names another scenario.
        burst = scenario.generate(7, 1)["plan"][0]["burst"]
        self.assertEqual(GOLDEN_SEED_7, [s["op"] for s in burst])

    def test_rounds_and_steps(self):
        s = scenario.generate(5, 4)
        self.assertEqual(4, len(s["plan"]))
        for rnd in s["plan"]:
            self.assertEqual(["create", "select", "sync"], [x["op"] for x in rnd["kickoff"]])
            self.assertTrue(rnd["kickoff"][0]["select"])
            self.assertGreaterEqual(rnd["kickoff"][0]["size"], scenario.LARGE[0])
            self.assertGreaterEqual(len(rnd["burst"]), 6)
            self.assertTrue({x["op"] for x in rnd["burst"]} <= OPS)

    def test_every_step_kind_occurs(self):
        seen = {x["op"] for seed in range(30) for rnd in scenario.generate(seed, 3)["plan"] for x in rnd["burst"]}
        self.assertEqual(OPS, seen)

    def test_wifi_comes_back_within_the_burst_or_at_the_heal(self):
        for seed in range(50):
            for rnd in scenario.generate(seed, 3)["plan"]:
                off = False
                for x in rnd["burst"]:
                    if x["op"] == "wifi_off":
                        self.assertFalse(off, f"seed {seed}: Wi-Fi off twice")
                        off = True
                    elif x["op"] == "wifi_on":
                        off = False

    def test_contents_are_unique(self):
        s = scenario.generate(3, 5)
        ids = [f["content"] for f in s["initial"]]
        ids += [x["content"] for rnd in s["plan"] for x in rnd["kickoff"] + rnd["burst"] if "content" in x]
        self.assertEqual(len(ids), len(set(ids)))
        self.assertNotEqual(scenario.content_bytes(3, 1, 64), scenario.content_bytes(3, 2, 64))
        self.assertEqual(scenario.content_bytes(3, 1, 64), scenario.content_bytes(3, 1, 64))


class ModelTest(unittest.TestCase):
    def setUp(self):
        self.carried_deselects = 0
        # Names, not bytes, matter here: a short stand-in for each content keeps the test fast.
        self.content_bytes = scenario.content_bytes
        scenario.content_bytes = lambda seed, content, size: f"{seed}:{content}:{size}".encode()

    def tearDown(self):
        scenario.content_bytes = self.content_bytes

    def play(self, seed, active_first=False):
        """Plays a scenario on the model alone; returns the model and the resolved steps. A rename
        sees a held copy for every other selected name, and a checkpoint finds the copy of every
        other carried name."""
        s = scenario.generate(seed, 3)
        m = scenario.Model(seed)
        for f in s["initial"]:
            m.install(m.new_path(f), f["content"], f["size"])
        resolved = []
        for rnd in s["plan"]:
            for step in rnd["kickoff"] + rnd["burst"]:
                op = step["op"]
                active = m.live()[:1] if active_first else []
                path = m.resolve(step, active) if op in ("modify", "rename", "delete", "select", "reselect", "deselect") else None
                if op == "deselect" and path in m.carry:
                    self.carried_deselects += 1
                if op == "create":
                    path = m.new_path(step)
                    self.assertNotIn(path, m.files)
                    self.assertNotIn(path, m.deleted, "a name is never reused")
                    m.install(path, step["content"], step["size"])
                    if step.get("select"):
                        m.select(path)
                elif path is None:
                    pass
                elif op == "modify":
                    m.install(path, step["content"], step["size"])
                elif op == "rename":
                    new = m.new_path(step, path)
                    self.assertNotIn(new, m.files)
                    self.assertNotIn(new, m.deleted, "a name is never reused")
                    m.rename(path, new, held=len(resolved) % 2 == 0)
                elif op == "delete":
                    m.delete(path)
                elif op in ("select", "reselect"):
                    m.select(path)
                elif op == "deselect":
                    m.deselect(path)
                if path is not None and op in ("select", "reselect", "deselect"):
                    self.assertIn(path, m.files, "selections name live files")
                    self.assertFalse(path.endswith("/") or path in ("", "Series"), "selections name files")
                resolved.append((op, path))
            m.settle({p for i, p in enumerate(sorted(m.carry)) if i % 2 == 0})
        return m, resolved

    def test_scenarios_play_on_the_model(self):
        for seed in range(40):
            m, resolved = self.play(seed, active_first=seed % 2 == 0)
            self.assertTrue(m.files, f"seed {seed} left no file")
            self.assertTrue(set(m.files).isdisjoint(m.deleted))
            for path, entry in m.files.items():
                self.assertEqual(entry["sha256"], m.history[path][-1])
            self.assertEqual(resolved, self.play(seed, active_first=seed % 2 == 0)[1])

    def test_after_settle_every_name_is_selected_or_not(self):
        for seed in range(40):
            m, _ = self.play(seed)
            self.assertEqual({}, m.carry)
            self.assertTrue(all(v in (True, False) for v in m.expected_map().values()), f"seed {seed}")
            self.assertTrue(m.selected <= set(m.files), f"seed {seed}: a selected name that is not live")

    def test_a_deselect_can_aim_at_a_renamed_name(self):
        for seed in range(40):
            self.play(seed)
        self.assertGreater(self.carried_deselects, 0, "the 40 seeds never deselect a name a rename carried")

    def test_selections_name_live_files_and_no_name_is_reused(self):
        # play() asserts both on every step of 40 seeds, with and without the file being downloaded.
        for seed in range(40):
            self.play(seed, active_first=True)

    def test_the_active_file_is_preferred(self):
        m = scenario.Model(1)
        for i, size in enumerate((10, 20, 30), 1):
            m.install(f"f{i}", i, size)
        m.select("f1")
        step = {"op": "modify", "target": "active", "pick": 0.0}
        self.assertEqual("f3", m.resolve(step, ["f3"]))
        self.assertEqual("f1", m.resolve(step, []), "without a download, a selected file")

    def model(self, *names):
        m = scenario.Model(1)
        for i, name in enumerate(names, 1):
            m.install(name, i, 10)
        return m

    def test_a_rename_gives_due_open_or_nothing(self):
        due, open_ = scenario.DUE, scenario.OPEN
        cases = [
            # (selected, carry of the old name, held) -> carry of the new name
            ((False, due, False), due),
            ((True, None, True), due),
            ((True, None, False), open_),
            ((False, open_, True), open_),
            ((False, open_, False), open_),
            ((False, None, True), None),
            ((False, None, False), None),
        ]
        for (selected, carry, held), want in cases:
            with self.subTest(selected=selected, carry=carry, held=held):
                m = self.model("A")
                if selected:
                    m.select("A")
                if carry:
                    m.carry["A"] = carry
                self.assertEqual(want, m.rename("A", "B", held))
                self.assertEqual(want, m.carry.get("B"))
                self.assertNotIn("A", m.selected)
                self.assertNotIn("A", m.carry)
                self.assertEqual({"B": {due: True, open_: None, None: False}[want]}, m.expected_map())

    def test_a_chain_of_renames_stays_due_without_new_evidence(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        m.rename("B", "C", held=False)
        self.assertEqual({"C": True}, m.expected_map())

    def test_a_copy_of_an_older_content_is_not_held(self):
        m = self.model("A")
        old = m.files["A"]["sha256"]
        self.assertTrue(m.holds("A", old))
        m.install("A", 2, 20)
        self.assertFalse(m.holds("A", old))
        self.assertFalse(m.holds("A", ""), "no copy")
        self.assertFalse(m.holds("B", old), "not a live name")
        m.select("A")
        m.rename("A", "B", m.holds("A", old))
        self.assertEqual({"B": None}, m.expected_map())

    def test_a_modify_makes_a_due_name_open(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        m.install("B", 2, 20)
        self.assertEqual({"B": None}, m.expected_map())

    def test_a_modify_keeps_a_settled_name_selected(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        self.assertEqual({"B": True}, m.settle({"B"}))
        m.install("B", 2, 20)
        self.assertEqual({"B": True}, m.expected_map())

    def test_an_explicit_select_survives_a_modify_of_a_carried_name(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        m.select("B")
        m.install("B", 2, 20)
        self.assertEqual(scenario.OPEN, m.carry["B"])
        self.assertEqual({"B": True}, m.expected_map())

    def test_a_deselect_drops_the_carry(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        m.deselect("B")
        self.assertEqual({}, m.carry)
        self.assertEqual({"B": False}, m.expected_map())

    def test_deselect_reselect_rename_without_a_copy_is_open(self):
        m = self.model("A")
        m.select("A")
        m.deselect("A")
        m.select("A")
        # The deselect removed the copy; the reselect has not fetched it yet.
        m.rename("A", "B", m.holds("A", ""))
        self.assertEqual({"B": None}, m.expected_map())

    def test_settle_selects_due_names_and_open_names_with_a_copy(self):
        m = self.model("A", "B", "C")
        for name in ("A", "B", "C"):
            m.select(name)
        m.rename("A", "A2", held=True)
        m.rename("B", "B2", held=False)
        m.rename("C", "C2", held=False)
        self.assertEqual({"A2": True, "B2": True, "C2": False}, m.settle({"A2", "B2"}))
        self.assertEqual({}, m.carry)
        self.assertEqual({"A2": True, "B2": True, "C2": False}, m.expected_map())

    def test_settle_changes_no_name_outside_the_carry(self):
        m = self.model("kept", "dropped", "other", "A")
        m.select("kept")
        m.select("A")
        m.rename("A", "B", held=False)
        before = {p: m.expected(p) for p in ("kept", "dropped", "other")}
        self.assertEqual({"B": False}, m.settle({"other"}))
        self.assertEqual(before, {p: m.expected(p) for p in ("kept", "dropped", "other")})
        self.assertEqual({"kept"}, m.selected)

    def test_a_deselected_name_renamed_again_stays_unselected(self):
        m = self.model("A")
        m.select("A")
        m.rename("A", "B", held=True)
        m.deselect("B")
        m.rename("B", "C", held=False)
        self.assertEqual({"C": False}, m.expected_map(), "the deselect holds through a chain")

    def test_kept_follows_the_nearest_rule(self):
        rules = {"Series": True, "Series/Clip 001.mkv": False}
        self.assertTrue(scenario.is_kept(rules, "Series/Clip 002.mkv"))
        self.assertFalse(scenario.is_kept(rules, "Series/Clip 001.mkv"))
        self.assertFalse(scenario.is_kept(rules, "Clip 003.mkv"))
        self.assertTrue(scenario.is_kept({"": True}, "a/b"))


GOLDEN_SEED_7 = ['modify', 'create', 'create', 'modify', 'kill', 'wifi_off', 'kill', 'wifi_on', 'resume', 'wifi_off']

if __name__ == "__main__":
    unittest.main()
