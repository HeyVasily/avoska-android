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
        # Names, not bytes, matter here: a short stand-in for each content keeps the test fast.
        self.content_bytes = scenario.content_bytes
        scenario.content_bytes = lambda seed, content, size: f"{seed}:{content}:{size}".encode()

    def tearDown(self):
        scenario.content_bytes = self.content_bytes

    def play(self, seed, active_first=False):
        """Plays a scenario on the model alone; returns the resolved steps."""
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
                    if seed % 3 == 0:
                        m.observe(m.files[path]["sha256"])
                    m.rename(path, new)
                elif op == "delete":
                    m.delete(path)
                elif op in ("select", "reselect"):
                    m.select(path)
                elif op == "deselect":
                    m.deselect(path)
                resolved.append((op, path))
        return m, resolved

    def test_scenarios_play_on_the_model(self):
        for seed in range(40):
            m, resolved = self.play(seed, active_first=seed % 2 == 0)
            self.assertTrue(m.files, f"seed {seed} left no file")
            self.assertTrue(set(m.files).isdisjoint(m.deleted))
            for path, entry in m.files.items():
                self.assertEqual(entry["sha256"], m.history[path][-1])
            self.assertEqual(resolved, self.play(seed, active_first=seed % 2 == 0)[1])

    def test_the_active_file_is_preferred(self):
        m = scenario.Model(1)
        for i, size in enumerate((10, 20, 30), 1):
            m.install(f"f{i}", i, size)
        m.select("f1")
        step = {"op": "modify", "target": "active", "pick": 0.0}
        self.assertEqual("f3", m.resolve(step, ["f3"]))
        self.assertEqual("f1", m.resolve(step, []), "without a download, a selected file")

    def test_a_rename_carries_the_selection_of_a_published_content_only(self):
        m = scenario.Model(1)
        for i, name in enumerate(("a", "b", "c"), 1):
            m.install(name, i, 10)
        m.select("a")
        m.select("b")
        m.observe(m.files["a"]["sha256"])
        m.rename("a", "a2")
        m.rename("b", "b2")
        m.rename("c", "c2")
        self.assertEqual({"a2": True, "b2": None, "c2": False}, m.expected_map())

    def test_a_chain_of_renames_keeps_a_published_contents_obligation(self):
        m = scenario.Model(1)
        m.install("A", 1, 10)
        m.select("A")
        m.observe(m.files["A"]["sha256"])
        m.rename("A", "B")
        m.rename("B", "C")
        self.assertEqual({"C": True}, m.expected_map())

    def test_a_newer_content_renamed_before_it_is_published_is_optional(self):
        m = scenario.Model(1)
        m.install("A", 1, 10)
        m.select("A")
        m.observe(m.files["A"]["sha256"])
        m.install("A", 2, 20)
        m.rename("A", "B")
        self.assertEqual({"B": None}, m.expected_map())

    def test_a_newer_content_after_a_rename_is_optional(self):
        m = scenario.Model(1)
        m.install("A", 1, 10)
        m.select("A")
        m.observe(m.files["A"]["sha256"])
        m.rename("A", "B")
        m.install("B", 2, 20)
        self.assertEqual({"B": None}, m.expected_map())

    def test_an_explicit_choice_wins_over_a_carried_one(self):
        m = scenario.Model(1)
        m.install("A", 1, 10)
        m.select("A")
        m.observe(m.files["A"]["sha256"])
        m.rename("A", "B")
        m.deselect("B")
        self.assertEqual({"B": False}, m.expected_map())

    def test_kept_follows_the_nearest_rule(self):
        rules = {"Series": True, "Series/Clip 001.mkv": False}
        self.assertTrue(scenario.is_kept(rules, "Series/Clip 002.mkv"))
        self.assertFalse(scenario.is_kept(rules, "Series/Clip 001.mkv"))
        self.assertFalse(scenario.is_kept(rules, "Clip 003.mkv"))
        self.assertTrue(scenario.is_kept({"": True}, "a/b"))


GOLDEN_SEED_7 = ['sync', 'deselect', 'modify', 'modify', 'rename', 'create']

if __name__ == "__main__":
    unittest.main()
