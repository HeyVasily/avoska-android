"""Host tests of the exploratory checks: what counts as a finding, and its signature."""

import contextlib
import io
import unittest

from dev.explore import findings, walk

RACE = """WARNING: DATA RACE
Read at 0x00c000123456 by goroutine 12:
  {first}()
      /src/a.go:177 +0x44
  other.caller()
      /src/b.go:1 +0x1

Previous write at 0x00c000123456 by goroutine 9:
  runtime.mapassign_faststr()
      /go/map.go:1 +0x1
  {second}()
      /src/a.go:90 +0x84

Goroutine 12 (running) created at:
  net/http.(*Server).Serve()
      /go/server.go:1 +0x1
==================
--- FAIL: TestSession (3.84s)
    testing.go:1712: race detected during execution of test
"""
KNOWN = RACE.format(**dict(zip(("first", "second"), sorted(findings.KNOWN_RACES)[0])))


def passes(*logs):
    """The log of the race job: what each pass printed, and its exit code."""
    return "".join(f"{log}race pass {n} exited {status}\n" for n, (log, status) in enumerate(logs, 1))


def races(*logs):
    """The kind, name and message of each finding, for one bad pass before two good ones."""
    logs += (("PASS\n", 0),) * (3 - len(logs))
    with contextlib.redirect_stdout(io.StringIO()):
        return [(item["kind"], item["invariant"], item["message"]) for item in findings.races(passes(*logs), 3)]


class FindingsTest(unittest.TestCase):
    def test_only_known_syncthing_races_pass(self):
        first, second = sorted(findings.KNOWN_RACES)[0]
        for names in ((first, second), (second, first)):
            self.assertEqual(races((RACE.format(first=names[0], second=names[1]) + "FAIL\n", 1)), [])
        ours = "github.com/HeyVasily/avoska-android/engine/bridge.(*session).stop"
        found = races((RACE.format(first=first, second=ours) + "FAIL\n", 1))
        self.assertEqual([kind for kind, _, _ in found], ["RACE"])
        self.assertIn(ours, found[0][1])

    def test_a_known_race_explains_only_itself(self):
        own = "    stop_test.go:9: still open\n"
        child = "--- FAIL: TestSession (3.84s)\n    --- FAIL: TestSession/one (1.00s)\n        testing.go:1712: race detected during execution of test\n"
        nested = KNOWN[:KNOWN.index("--- FAIL")] + child
        for log, expected in (
            (KNOWN + "--- FAIL: TestStop (1.00s)\n" + own, "TestStop"),
            (KNOWN + own, "TestSession"),
            (KNOWN + "--- FAIL: TestStop (1.00s)\n", "TestStop"),
            (nested + own, "TestSession"),
            (KNOWN[KNOWN.index("--- FAIL"):], "TestSession"),
        ):
            with self.subTest(log=log):
                self.assertEqual([(kind, name) for kind, name, _ in races((log + "FAIL\n", 1))], [("TEST", expected)])
        self.assertEqual(races((nested + "FAIL\n", 1)), [])

    def test_a_pass_that_did_not_end_is_found_beside_a_known_race(self):
        timeout = KNOWN + "panic: test timed out after 8m0s\n\trunning tests:\n\t\tTestStop (7m1s)\n"
        crash = KNOWN + ("--- FAIL: TestStop (0.01s)\npanic: runtime error: invalid memory address or nil pointer dereference [recovered]\n"
                         "[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x5]\n")
        self.assertEqual(races((timeout, 2)), [("RUN", "race", "panic: test timed out after 8m0s")])
        self.assertIn(("RUN", "race", "panic: runtime error: invalid memory address or nil pointer dereference [recovered]"), races((crash, 2)))
        # Ended early without a word, by its code or by the exit of Syncthing.
        self.assertEqual([kind for kind, _, _ in races((KNOWN, 1))], ["RUN"])
        self.assertEqual([kind for kind, _, _ in races(("", 0))], ["RUN"])

    def test_every_pass_must_run(self):
        good = ("PASS\n", 0)
        self.assertEqual(races(good), [])
        for log in ("", passes(good, good)):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual([item["kind"] for item in findings.races(log, 3)], ["RUN"])

    def test_a_fuzz_finding_keeps_its_input_and_one_signature(self):
        def log(value, case, lines='["a"]'):
            return (f"--- FAIL: FuzzPartialFile (0.30s)\n    --- FAIL: FuzzPartialFile (0.00s)\n"
                    f"        fuzz_test.go:80: block 3 of \"{value}\" is wrong in {lines}\n    \n"
                    f"    Failing input written to testdata/fuzz/FuzzPartialFile/{case}\n")
        one, two = (findings.fuzzing(log(*case)) for case in (("a b", "12ab"), ("c\\\"d", "34cd", '["x" "]" "*"]')))
        self.assertEqual([item["signature"] for item in one], [item["signature"] for item in two])
        self.assertEqual(len(one), 1)
        self.assertIn("FuzzPartialFile/12ab", one[0]["replay"])
        self.assertEqual(findings.fuzzing("PASS\nok  \tbridge\t91.2s\n"), [])

    def test_a_crash_is_named_by_its_cause_and_the_app_frame(self):
        prefix = "1766.1 100 100 E AndroidRuntime: "
        dump = "".join(prefix + line + "\n" for line in (
            "FATAL EXCEPTION: main", "Process: app.avoska, PID: 100", "java.lang.IllegalStateException: Clip 12",
            "\tat androidx.compose.Foo(Foo.kt:1)", "\tat app.avoska.ui.files.Files.open(Files.kt:12)"))
        self.assertEqual(walk.crash_message(dump), "java.lang.IllegalStateException at app.avoska.ui.files.Files.open")

    def test_the_scenes_come_from_the_debug_build(self):
        self.assertIn("setup-scanner", walk.scene_names())
        self.assertIn("store-share", walk.scene_names())


if __name__ == "__main__":
    unittest.main()
