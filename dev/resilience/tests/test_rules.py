"""The suite's synchronisation rules (docs/verification.md, "Resilience suite"), checked in its
source: only waits.py sleeps and starts processes, every subprocess call there has a timeout, and
adb is called only through device.py."""

import ast
import os
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOURCES = sorted(n for n in os.listdir(ROOT) if n.endswith(".py"))


def tree(name):
    with open(os.path.join(ROOT, name), encoding="utf-8") as f:
        return ast.parse(f.read(), name)


def calls(node):
    for n in ast.walk(node):
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute) and isinstance(n.func.value, ast.Name):
            yield n, f"{n.func.value.id}.{n.func.attr}"


class RulesTest(unittest.TestCase):
    def test_only_waits_sleeps_and_runs_processes(self):
        for name in SOURCES:
            if name == "waits.py":
                continue
            for n in ast.walk(tree(name)):
                if isinstance(n, (ast.Import, ast.ImportFrom)):
                    modules = [a.name for a in n.names] if isinstance(n, ast.Import) else [n.module]
                    self.assertNotIn("subprocess", modules, f"{name}:{n.lineno} imports subprocess")
            for n, name_ in calls(tree(name)):
                self.assertNotEqual("time.sleep", name_, f"{name}:{n.lineno} sleeps")

    def test_every_blocking_subprocess_call_has_a_timeout(self):
        found = 0
        for n, name in calls(tree("waits.py")):
            if name in ("subprocess.run", "subprocess.call", "subprocess.check_output", "subprocess.check_call"):
                found += 1
                self.assertIn("timeout", [k.arg for k in n.keywords], f"waits.py:{n.lineno} {name} without a timeout")
            if name.endswith(".wait") and name != "self.wait":
                self.assertIn("timeout", [k.arg for k in n.keywords], f"waits.py:{n.lineno} {name} without a timeout")
        self.assertGreater(found, 0)

    def test_adb_only_through_device(self):
        for name in SOURCES:
            if name == "device.py":
                continue
            for n in ast.walk(tree(name)):
                if isinstance(n, ast.List) and n.elts and isinstance(n.elts[0], ast.Constant) and n.elts[0].value == "adb":
                    self.fail(f"{name}:{n.lineno} calls adb directly")

    def test_the_model_changes_only_in_steps_and_after_a_passed_checkpoint(self):
        """run.py changes the expected selection in the steps (and the initial folder), and
        settles it only in `checkpoint`, after the last way that checkpoint can fail."""
        mutators = {"install", "delete", "rename", "select", "deselect", "settle", "phone_new", "phone_rename"}
        allowed = {"setup_peer": {"install"}, "step": mutators - {"settle"}, "select": {"select", "deselect"},
                   "checkpoint": {"settle"}}
        found = set()
        for fn in ast.walk(tree("run.py")):
            if not isinstance(fn, ast.FunctionDef):
                continue
            for n in ast.walk(fn):
                f = n.func if isinstance(n, ast.Call) else None
                if (isinstance(f, ast.Attribute) and isinstance(f.value, ast.Attribute) and f.value.attr == "model"
                        and f.attr in mutators):
                    self.assertIn(f.attr, allowed.get(fn.name, set()), f"run.py:{n.lineno} {fn.name} calls model.{f.attr}")
                    found.add(f.attr)
                    if f.attr == "settle":
                        raises = [r.lineno for r in ast.walk(fn) if isinstance(r, ast.Raise)]
                        self.assertGreater(n.lineno, max(raises), "settle comes after every failure of the checkpoint")
            # The run's own attributes of the model's state are read, never assigned.
            for n in ast.walk(fn):
                if isinstance(n, (ast.Assign, ast.AugAssign)):
                    for t in (n.targets if isinstance(n, ast.Assign) else [n.target]):
                        for a in ast.walk(t):
                            self.assertFalse(isinstance(a, ast.Attribute) and isinstance(a.value, ast.Attribute)
                                             and a.value.attr == "model", f"run.py:{n.lineno} assigns to the model")
        self.assertEqual(mutators, found)
        run_tree = tree("run.py")
        called = {id(n.func) for n in ast.walk(run_tree) if isinstance(n, ast.Call)}
        for n in ast.walk(run_tree):
            if isinstance(n, ast.Attribute) and isinstance(n.value, ast.Attribute) and n.value.attr == "model" and n.attr in mutators:
                self.assertIn(id(n), called, f"run.py:{n.lineno} passes model.{n.attr} around instead of calling it")


if __name__ == "__main__":
    unittest.main()
