"""Reads that must not certify what they could not see, and waits that keep their deadline."""

import os
import sys
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

import device  # noqa: E402
import waits  # noqa: E402

LIB = "resilience-0123456789ab"
GOOD = "\n".join([
    "== list",
    f"regular file|5|library/{LIB}/a.mkv",
    "regular empty file|0|library/.avoska-parts-ff/aa.part",
    "== rc 0",
    "== sha",
    f"{'1' * 64}  library/{LIB}/a.mkv",
    "== rc 0",
    "== files",
    "catalogue.json",
    "== rc 0",
    "== end",
])


class InventoryTest(unittest.TestCase):
    def test_a_full_read(self):
        got = device.parse_inventory(GOOD, LIB)
        self.assertEqual({"a.mkv": {"size": 5, "sha256": "1" * 64}}, got["files"])
        self.assertEqual(["library/.avoska-parts-ff/aa.part"], got["staging"], "staging by name, without its bytes")

    def test_a_failed_listing_is_unknown(self):
        self.assertIsNone(device.parse_inventory(GOOD.replace("== rc 0", "== rc 1", 1), LIB))
        self.assertIsNone(device.parse_inventory(GOOD.rsplit("== end", 1)[0], LIB))
        self.assertIsNone(device.parse_inventory(None, LIB))
        self.assertIsNone(device.parse_inventory("== end\n", LIB), "no listing is no inventory")
        without_sha = GOOD.replace(f"== sha\n{'1' * 64}  library/{LIB}/a.mkv\n== rc 0\n", "")
        self.assertIsNone(device.parse_inventory(without_sha, LIB))

    def test_a_file_that_was_not_hashed_is_unknown(self):
        self.assertIsNone(device.parse_inventory(GOOD.replace(f"{'1' * 64}  library/{LIB}/a.mkv\n", ""), LIB))


class PublishedTest(unittest.TestCase):
    def test_publications_after_a_mark(self):
        lines = [
            "  1700000000.100  4242  4300 D AvoskaTransfers: Download published: Series/Clip 001.mkv",
            "  1700000000.200  4242  4242 I AvoskaResilience: resilience mark 1 rename 3",
            "  1700000000.300  4242  4300 D AvoskaTransfers: Download published: Series/Clip 011.mkv\r",
            "  1700000000.400  4242  4300 D AvoskaTransfers: Sync job transfer checks: 5",
        ]
        with tempfile.TemporaryDirectory() as d:
            log = device.Logcat(os.path.join(d, "logcat.txt"))
            with open(log.path, "w", encoding="utf-8") as f:
                f.write("\n".join(lines) + "\n")
            self.assertEqual({"Series/Clip 011.mkv"}, log.published_after("resilience mark 1 rename 3"))
            self.assertEqual(set(), log.published_after("resilience mark 9 missing"))


class WaitsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.w = waits.Waits(os.path.join(self.dir.name, "waits.jsonl"), scale=1)

    def tearDown(self):
        self.dir.cleanup()

    def test_an_answer_after_the_deadline_is_a_timeout(self):
        def slow():
            waits.run([sys.executable, "-c", "import time; time.sleep(3)"], timeout=60)
            return True
        start = time.monotonic()
        ok, last = self.w.until(1, "a slow observation", slow)
        self.assertFalse(ok)
        self.assertIn("after the deadline", last)
        self.assertLess(time.monotonic() - start, 2.9, "the subprocess was cut to the wait's remaining time")

    def test_no_call_starts_after_the_deadline(self):
        calls = []

        def two_calls():
            for _ in range(2):
                calls.append(waits.run([sys.executable, "-c", "import time; time.sleep(3)"], timeout=60))
            return True
        start = time.monotonic()
        self.assertFalse(self.w.until(0.5, "two slow calls", two_calls)[0])
        self.assertLess(time.monotonic() - start, 1.5, "the second call did not start")
        self.assertEqual((None, ""), calls[1])
        self.assertEqual(7, waits.budget(7), "outside a wait, a call keeps its own limit")

    def test_unknown_is_retried_until_it_holds(self):
        answers = iter([None, None, True])
        self.assertEqual((True, "true"), self.w.until(5, "answers", lambda: next(answers)))


if __name__ == "__main__":
    unittest.main()
