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


def judge(judge_log, log):
    with contextlib.redirect_stdout(io.StringIO()):
        return judge_log(log)


class FindingsTest(unittest.TestCase):
    def test_only_known_syncthing_races_pass(self):
        first, second = sorted(findings.KNOWN_RACES)[0]
        for names in ((first, second), (second, first)):
            found, explained = judge(findings.races, RACE.format(first=names[0], second=names[1]))
            self.assertEqual((found, explained), ([], True))
        ours = "github.com/HeyVasily/avoska-android/engine/bridge.(*session).stop"
        found, _ = judge(findings.races, RACE.format(first=first, second=ours))
        self.assertEqual([item["kind"] for item in found], ["RACE"])
        self.assertIn(ours, found[0]["invariant"])

    def test_a_failure_beside_a_known_race_is_found(self):
        first, second = sorted(findings.KNOWN_RACES)[0]
        log = RACE.format(first=first, second=second) + "--- FAIL: TestStop (1.00s)\n    stop_test.go:9: still open\n"
        found, _ = judge(findings.races, log)
        self.assertEqual([(item["kind"], item["invariant"]) for item in found], [("TEST", "TestStop")])

    def test_a_fuzz_finding_keeps_its_input_and_one_signature(self):
        def log(value, case, lines='["a"]'):
            return (f"--- FAIL: FuzzPartialFile (0.30s)\n    --- FAIL: FuzzPartialFile (0.00s)\n"
                    f"        fuzz_test.go:80: block 3 of \"{value}\" is wrong in {lines}\n    \n"
                    f"    Failing input written to testdata/fuzz/FuzzPartialFile/{case}\n")
        one, two = (findings.fuzzing(log(*case))[0] for case in (("a b", "12ab"), ("c\\\"d", "34cd", '["x" "]" "*"]')))
        self.assertEqual([item["signature"] for item in one], [item["signature"] for item in two])
        self.assertEqual(len(one), 1)
        self.assertIn("FuzzPartialFile/12ab", one[0]["replay"])
        self.assertEqual(findings.fuzzing("PASS\nok  \tbridge\t91.2s\n"), ([], False))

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
