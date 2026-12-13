"""The invariants on fixtures: the good snapshot holds, and each broken one fails on its own
invariant (the name says which: bad-<invariant>-<what>.json)."""

import json
import os
import subprocess
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

import oracle  # noqa: E402
import scenario  # noqa: E402

FIXTURES = os.path.join(HERE, "fixtures")


def load(name):
    with open(os.path.join(FIXTURES, name), encoding="utf-8") as f:
        return json.load(f)


class OracleTest(unittest.TestCase):
    def test_the_good_snapshot_holds(self):
        self.assertEqual([], oracle.check(load("good.json")))

    def test_every_broken_snapshot_fails_on_its_invariant(self):
        bad = sorted(n for n in os.listdir(FIXTURES) if n.startswith("bad-"))
        covered = set()
        for name in bad:
            expected = next(i for i in sorted(oracle.INVARIANTS, key=len, reverse=True) if name.startswith(f"bad-{i}"))
            with self.subTest(name):
                found = {i for i, _ in oracle.check(load(name))}
                self.assertEqual({expected}, found)
            covered.add(expected)
        self.assertEqual(set(oracle.INVARIANTS), covered, "every invariant has a fixture that must fail")

    def test_a_copy_of_a_deleted_file_must_be_a_whole_version(self):
        s = load("good.json")
        s["library"]["files"]["Clip 002.mkv"]["sha256"] = "0" * 64
        self.assertEqual(["copies"], [i for i, _ in oracle.check(s)])

    def test_a_deleted_files_part_waits_for_the_end_of_the_session(self):
        s = load("good.json")
        s["library"]["staging"] = [f"library/.avoska-parts-ab/{oracle.staged_stem('Clip 002.mkv')}.part"]
        self.assertEqual([], oracle.check(s))
        s["library"]["files"].pop("Clip 002.mkv")
        s["catalogue"]["folders"]["resilience"] = [r for r in s["catalogue"]["folders"]["resilience"] if r["name"] != "Clip 002.mkv"]
        s["session_ended"] = True
        s["probe"]["engine"]["running"] = False
        self.assertEqual(["staging"], [i for i, _ in oracle.check(s)])
        s["library"]["staging"] = []
        self.assertEqual([], oracle.check(s))

    def test_a_file_renamed_in_the_round_may_be_absent(self):
        self.assertEqual([], oracle.check(load("case-renamed-absent.json")))
        s = load("case-renamed-absent.json")
        s["library"]["files"]["Café 009.txt"] = dict(s["model"]["files"]["Café 009.txt"])
        del s["library"]["files"]["Café 009.txt"]["mtime"]
        s["catalogue"]["folders"]["resilience"].append({"name": "Café 009.txt", "size": 1500, "modTime": "t", "version": "v", "blocksHash": "b"})
        self.assertEqual(["selection"], [i for i, _ in oracle.check(s)], "present only while the app keeps it")
        s["selection"]["folders"]["resilience"]["Café 009.txt"] = True
        self.assertEqual([], oracle.check(s))
        s["library"]["files"].pop("Café 009.txt")
        s["catalogue"]["folders"]["resilience"].pop()
        self.assertEqual(["complete"], [i for i, _ in oracle.check(s)], "kept, so it must be there")

    def test_interrupted_snapshot_still_requires_the_anchor_and_whole_copies(self):
        s = load("good.json")
        pending = "Series/Clip 003.mkv"
        s["interrupted_required"] = ["Clip 001.mkv"]
        s.pop("probe")
        s["library"]["files"].pop(pending)
        s["catalogue"]["folders"]["resilience"] = [r for r in s["catalogue"]["folders"]["resilience"] if r["name"] != pending]
        s["library"]["staging"] = [f"library/.avoska-parts-ab/{oracle.staged_stem(pending)}.part"]
        self.assertEqual([], oracle.check(s))
        s["library"]["files"][pending] = load("good.json")["library"]["files"][pending]
        s["app_files"].append("catalogue.json.tmp")
        self.assertEqual([], oracle.check(s), "a new publication can precede the atomic catalogue flush")
        s["library"]["files"]["Clip 001.mkv"]["sha256"] = "0" * 64
        self.assertEqual(["copies"], [i for i, _ in oracle.check(s)])
        s["library"]["files"].pop("Clip 001.mkv")
        self.assertEqual({"complete", "catalogue"}, {i for i, _ in oracle.check(s)})

    def test_selection_values_load_as_the_app_loads_them(self):
        s = load("good.json")
        s["selection"]["folders"]["resilience"]["Clip 001.mkv"] = "false"
        self.assertEqual(["selection"], [i for i, _ in oracle.check(s)])
        s["selection"]["folders"]["resilience"]["Clip 001.mkv"] = "true"
        self.assertEqual([], oracle.check(s))
        s["selection"]["version"] = True
        self.assertIn("selection.json is not version 3", " ".join(m for _, m in oracle.check(s)))

    def test_selection_json_loads_as_the_app_loads_it(self):
        rules = {"a": True, "b": False}
        cases = [
            # (selection.json, the rules SelectionStore.load gives, whether the oracle reports it)
            ({"version": 3, "folders": {"resilience": rules}}, rules, False),
            ({"version": "3", "folders": {"resilience": rules}}, rules, False),
            ({"version": 3}, {}, False),
            ({"version": 3, "folders": {"resilience": {"a": "true", "b": 1, "c": None, "d": [True]}}}, {"a": True}, False),
            ({"version": 3, "folders": {"resilience": rules, "x": {}}, "manual": {"resilience": ["a", 1, None, True]}}, rules, False),
            ({"version": 3, "folders": {"resilience": rules}, "removing": {"resilience": []}}, rules, False),
            ({"version": 3, "folders": {"resilience": rules}, "removing": {"resilience": ["b"]}}, rules, True),
            (None, {}, True),
            ([], {}, True),
            ({"folders": {"resilience": rules}}, {}, True),
            ({"version": 2, "folders": {"resilience": rules}}, {}, True),
            ({"version": True, "folders": {"resilience": rules}}, {}, True),
            ({"version": 3.0, "folders": {"resilience": rules}}, {}, True),
            ({"version": 3, "folders": None}, {}, True),
            ({"version": 3, "folders": {"resilience": rules, "other": []}}, {}, True),
            ({"version": 3, "folders": {"resilience": rules, "other": True}}, {}, True),
            ({"version": 3, "folders": {"resilience": []}}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "manual": None}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "manual": {"other": "a"}}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "manual": {"other": [["a"]]}}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "removing": {"other": [{"a": 1}]}}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "removing": []}, {}, True),
            ({"version": 3, "folders": {"resilience": rules}, "unknown": None}, rules, False),
        ]
        for selection, want, reported in cases:
            with self.subTest(selection=selection):
                got, problem = oracle.load_selection(selection)
                self.assertEqual(want, got)
                self.assertEqual(reported, problem is not None, problem)

    def test_a_settled_destination_that_disappears_fails(self):
        s = load("good.json")
        m = scenario.Model(1)
        m.files = {p: dict(e) for p, e in s["model"]["files"].items()}
        m.select("Clip 001.mkv")
        m.carry.update({"Series/Clip 003.mkv": scenario.OPEN, "Café 009.txt": scenario.OPEN})  # renamed in a race
        s["model"]["expected"] = m.expected_map()
        self.assertEqual([], oracle.check(s))
        self.assertEqual({"Series/Clip 003.mkv": True, "Café 009.txt": True}, m.settle(set(s["library"]["files"])))
        s["model"]["expected"] = m.expected_map()
        s["library"]["files"].pop("Café 009.txt")
        s["catalogue"]["folders"]["resilience"] = [r for r in s["catalogue"]["folders"]["resilience"] if r["name"] != "Café 009.txt"]
        del s["selection"]["folders"]["resilience"]["Café 009.txt"]
        self.assertEqual({"selection", "complete"}, {i for i, _ in oracle.check(s)})

    def test_a_present_catalogue_must_load_and_an_absent_one_is_empty(self):
        s = load("good.json")
        s["catalogue"]["version"] = True
        self.assertEqual(["catalogue"], sorted({i for i, _ in oracle.check(s)}))
        empty = load("good.json")
        empty["library"]["files"] = {}
        empty["model"]["files"] = {}
        empty["model"]["expected"] = {}
        empty["peer_index"] = {}
        empty["selection"]["folders"] = {}
        empty["catalogue"] = None
        self.assertEqual(["catalogue"], [i for i, _ in oracle.check(empty)], "a present catalogue.json that is null")
        empty["app_files"].remove("catalogue.json")
        self.assertEqual([], oracle.check(empty))

    def test_check_command_exits_nonzero_on_a_broken_fixture(self):
        run = os.path.join(os.path.dirname(HERE), "run.py")
        good = subprocess.run([sys.executable, run, "--check", os.path.join(FIXTURES, "good.json")], capture_output=True, timeout=60)
        bad = subprocess.run([sys.executable, run, "--check", os.path.join(FIXTURES, "bad-copies-torn.json")], capture_output=True, timeout=60)
        self.assertEqual(0, good.returncode, good.stdout)
        self.assertEqual(1, bad.returncode, bad.stdout)
        self.assertIn(b"INVARIANT copies", bad.stdout)


if __name__ == "__main__":
    unittest.main()
