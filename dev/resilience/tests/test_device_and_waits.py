"""Reads that must not certify what they could not see, and waits that keep their deadline."""

import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

import device  # noqa: E402
import run  # noqa: E402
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


class LogcatTest(unittest.TestCase):
    def test_checkpoint_uses_the_retained_publications_after_the_rename(self):
        lines = [
            "  1700000000.100  4242  4300 D AvoskaTransfers: Download published: Series/Clip 001.mkv",
            "  1700000000.200  4242  4242 I AvoskaResilience: resilience mark 1 rename 3",
            "  1700000000.300  4242  4300 D AvoskaTransfers: Download published: Series/Clip 011.mkv\r",
            "  1700000000.400  4242  4300 D AvoskaTransfers: Sync job transfer checks: 5",
        ]
        runner = run.Run.__new__(run.Run)
        runner.model = mock.Mock(moves={"Series/Clip 001.mkv": "before1", "Series/Clip 011.mkv": "before2"})
        runner.rename_marks = dict.fromkeys(runner.model.moves, "resilience mark 1 rename 3")
        with mock.patch.object(run, "adb", return_value=(0, "\n".join(lines))) as adb:
            self.assertEqual(["Series/Clip 011.mkv"], runner.republished())
        adb.assert_called_once_with("logcat", "-d", "-b", "main", "-v", "epoch", "-s", "AvoskaResilience:I", "AvoskaTransfers:D")
        with mock.patch.object(run, "adb", return_value=(0, lines[-1])):
            with self.assertRaisesRegex(run.Failure, "rename marker") as error:
                runner.republished()
        self.assertEqual("HARNESS", error.exception.kind)

    def test_a_correct_rename_remains_verifiable_after_old_entries_roll_out(self):
        runner = run.Run.__new__(run.Run)
        name, mark = "Series/Clip 011.mkv", "resilience mark 1 rename 3"
        runner.model = mock.Mock(moves={name: "before"})
        runner.rename_marks = {name: mark}
        entries = [
            "an older publication",
            f"1700000000.200 D AvoskaResilience: {mark}",
            "1700000000.300 D AvoskaTransfers: Sync job transfer checks: 5",
        ]
        with mock.patch.object(run, "adb", return_value=(0, "\n".join(entries[-2:]))):
            self.assertEqual([], runner.republished())
        with mock.patch.object(run, "adb", return_value=(0, entries[-1])):
            with self.assertRaisesRegex(run.Failure, "rename marker") as error:
                runner.republished()
        self.assertEqual("HARNESS", error.exception.kind)

    def test_crash_check_requires_coverage_even_after_a_successful_empty_dump(self):
        crash = "12-07 01:02:03.456 E AndroidRuntime: Process: app.avoska, PID: 123"
        other = "12-07 01:02:03.457 E AndroidRuntime: Process: other.app, PID: 234"
        stats = "13\nsize/num        crash      Total\nTotal     2048/8     2048/8\n"
        runner = run.Run.__new__(run.Run)
        runner.crash_cursor = (13, 0)
        attempts = [
            (0, f"{crash}\n{other}"),
            (0, other), (0, stats + "Now        2048/8    2048/8\n"),
            (0, other), (0, stats + "Now        512/2     512/2\n"),
            (1, ""),
        ]
        with mock.patch.object(device, "adb", side_effect=attempts) as adb:
            self.assertEqual([crash], runner.read_crashes())
            self.assertEqual([], runner.read_crashes())
            with self.assertRaisesRegex(run.Failure, "lost coverage") as error:
                runner.read_crashes()
            self.assertIsNone(runner.read_crashes())
        self.assertEqual("HARNESS", error.exception.kind)
        dumps = [call for call in adb.call_args_list if call.args[0] == "logcat"]
        self.assertEqual([mock.call("logcat", "-d", "-b", "crash")] * 4, dumps)


class WaitsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.w = waits.Waits(os.path.join(self.dir.name, "waits.jsonl"), scale=1)

    def tearDown(self):
        self.dir.cleanup()

    def wait_record(self):
        with open(self.w.log_path, encoding="utf-8") as f:
            return json.loads(f.readline())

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
        with mock.patch.object(waits.time, "sleep"):
            self.assertEqual((True, "true"), self.w.until(5, "answers", lambda: next(answers)))
        self.assertEqual(2, self.wait_record()["unknown"])

    def test_device_read_diagnostics_survive_a_successful_retry(self):
        args = ["adb", "shell", "dumpsys jobscheduler app.avoska"]
        attempts = [
            subprocess.CompletedProcess(args, 1, b"private stdout", b"error: device offline\n"),
            subprocess.TimeoutExpired(args, 1, stderr=b"partial error\n"),
            subprocess.CompletedProcess(args, 0, b"", b"dumpsys service error\n"),
            subprocess.CompletedProcess(args, 0, b"Active jobs:\n", b""),
        ]
        with mock.patch.object(waits.subprocess, "run", side_effect=attempts), mock.patch.object(waits.time, "sleep"):
            self.assertEqual((True, "true"), self.w.until(5, "jobs can be read", lambda: run.Run.equals(device.app_jobs(), [])))
        record = self.wait_record()
        self.assertEqual(3, record["unknown"])
        self.assertEqual([1, 2, 3], [o["poll"] for o in record["unknown_observations"]])
        errors = [o["failures"][0] for o in record["unknown_observations"]]
        self.assertTrue(all(error["command"] == "adb shell 'dumpsys jobscheduler app.avoska'" for error in errors))
        self.assertEqual("exit code 1", errors[0]["reason"])
        self.assertIn("timed out", errors[1]["reason"])
        self.assertIn("expected the Active jobs section", errors[2]["reason"])
        self.assertEqual(["error: device offline", "partial error", "dumpsys service error"],
                         [error["stderr"] for error in errors])
        summary = waits.summary(self.w.log_path)
        for error in errors:
            for value in error.values():
                self.assertIn(value, summary)
        self.assertNotIn("private stdout", str(record) + summary)

    def test_an_unknown_answer_after_the_deadline_is_recorded(self):
        with mock.patch.object(waits.time, "monotonic", side_effect=(0, 2)):
            self.assertEqual((False, "unknown"), self.w.until(1, "late read", lambda: None))
        self.assertEqual(1, self.wait_record()["unknown"])

    def test_phone_rest_logs_safe_transport_and_protocol_failures_as_unknown(self):
        key = "synthetic-test-api-key"
        config = f'<gui enabled="true"><address>127.0.0.1:1234</address><apikey>{key}</apikey></gui>'.encode()
        config_error = f"<apikey>{key}</apikey>".encode()
        header_error = f"X-API-Key: {key}".encode()
        trailer = b"\nAVOSKA-NC-DONE\n"
        attempts = [
            (1, b"", config_error),
            (0, config, config_error), (7, b"", header_error),
            (0, config, config_error), (0, b"not HTTP" + trailer, header_error),
            (0, config, config_error), (0, b"HTTP/1.1 404 Not Found\r\n\r\n" + trailer, header_error),
            (0, config, config_error), (0, b"HTTP/1.1 200 OK\r\n\r\n{}" + trailer, header_error),
        ]
        completed = [subprocess.CompletedProcess([], *attempt) for attempt in attempts]
        with mock.patch.object(waits.subprocess, "run", side_effect=completed) as process, mock.patch.object(waits.time, "sleep"):
            self.w.wait(10, "device is configured", lambda: device.phone_rest("GET", "/rest/config/devices/TEST"))
        record = self.wait_record()
        self.assertEqual((5, 3), (record["polls"], record["unknown"]))
        self.assertEqual([1, 2, 3], [poll["poll"] for poll in record["unknown_observations"]])
        errors = [poll["failures"][0]["reason"] for poll in record["unknown_observations"]]
        self.assertIn("exit code 1", errors[0])
        self.assertIn("exit code 7", errors[1])
        self.assertIn("HTTP status", errors[2])
        transport = process.call_args_list[2]
        self.assertIn("&& printf", transport.args[0][-1])
        self.assertIn(header_error, transport.kwargs["input"])
        with open(self.w.log_path, encoding="utf-8") as f:
            outputs = (f.read(), waits.summary(self.w.log_path))
        for text in outputs:
            self.assertNotIn(key, text)
            self.assertNotIn("X-API-Key", text)
            self.assertNotIn("<apikey>", text)
            self.assertIn("exit code 7", text)

    def test_adb_failure_cannot_certify_an_absent_process(self):
        args = ["adb", "shell", "pidof app.avoska || [ $? -eq 1 ]"]
        attempts = [
            subprocess.CompletedProcess(args, 1, b"", b"error: device offline"),
            subprocess.CompletedProcess(args, 0, b"", b""),
        ]
        with mock.patch.object(waits.subprocess, "run", side_effect=attempts), mock.patch.object(waits.time, "sleep"):
            self.w.wait(5, "process is gone", lambda: run.Run.equals(device.pid(), ""))
        record = self.wait_record()
        self.assertEqual((2, 1), (record["polls"], record["unknown"]))
        error, = record["unknown_observations"][0]["failures"]
        self.assertEqual("exit code 1", error["reason"])
        self.assertEqual("error: device offline", error["stderr"])

    def test_observer_exception_preserves_the_wait_diagnostics(self):
        def observer():
            if device.app_jobs() is None:
                return None
            waits.failure(["test-command"], "unexpected observer state")
            raise RuntimeError("observation failed")

        args = ["adb", "shell", "dumpsys jobscheduler app.avoska"]
        attempts = [
            subprocess.CompletedProcess(args, 1, b"", b"error: device offline"),
            subprocess.CompletedProcess(args, 0, b"Active jobs:\n", b""),
        ]
        with mock.patch.object(waits.subprocess, "run", side_effect=attempts), mock.patch.object(waits.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "observation failed"):
                self.w.until(5, "jobs can be read", observer)
        record = self.wait_record()
        self.assertEqual(("error", 2, 1), (record["result"], record["polls"], record["unknown"]))
        failed_read, = record["unknown_observations"]
        observer_error, = record["observer_errors"]
        self.assertEqual(1, failed_read["poll"])
        self.assertEqual(2, observer_error["poll"])
        self.assertEqual("error: device offline", failed_read["failures"][0]["stderr"])
        self.assertEqual("test-command", observer_error["failures"][0]["command"])
        summary = waits.summary(self.w.log_path)
        for text in ("0 timed out", "stderr: error: device offline", "observer raised RuntimeError", "unexpected observer state"):
            self.assertIn(text, summary)

    def test_checkpoint_retries_a_changing_snapshot_as_observed(self):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.out, runner.round = self.w, self.dir.name, 4
        runner.peer = mock.Mock(**{"index.return_value": {}})
        runner.model = mock.Mock(files={}, deleted=[], history={}, moves={},
                                 **{"expected_map.return_value": {}, "settle.return_value": []})
        before, after = {"boot": "first", "seq": 9}, {"boot": "second", "seq": 10}
        inventory = {"files": {}, "staging": [], "other": [], "app_files": []}
        with (mock.patch.object(device, "probe_snapshot", side_effect=[before, after, after, after]),
              mock.patch.object(device, "inventory", return_value=inventory),
              mock.patch.object(device, "read_json", return_value=(None, True)),
              mock.patch.object(device, "app_jobs", return_value=[]),
              mock.patch.object(runner, "read_crashes", return_value=[]) as crashes,
              mock.patch.object(run.oracle, "check", return_value=[]),
              mock.patch.object(waits.time, "sleep")):
            runner.checkpoint()
        crashes.assert_called_once_with()
        record = self.wait_record()
        self.assertEqual((2, 0), (record["polls"], record["unknown"]))
        change, = record["changed_observations"]
        self.assertEqual(1, change["poll"])
        for detail in (device.PROBE_STATE, "boot first -> second", "seq 9 -> 10"):
            self.assertIn(detail, change["detail"])
            self.assertIn(detail, waits.summary(self.w.log_path))

    def test_checkpoint_log_dumps_share_the_scaled_deadline(self):
        self.w.scale = 0.1
        runner = run.Run.__new__(run.Run)
        runner.w, runner.out, runner.round = self.w, self.dir.name, 4
        path, marker = "after", "resilience mark 1 rename 4"
        runner.model = mock.Mock(moves={path: "before"})
        runner.rename_marks = {path: marker}
        runner.snapshot = mock.Mock(return_value=({"library": {"files": {}}}, ""))
        clock, calls = [0.0], []

        def dump(args, *, timeout, **kwargs):
            calls.append((args[4], timeout))
            if args[4] == "main":
                clock[0] += 5
                return subprocess.CompletedProcess(args, 0, marker.encode(), b"")
            clock[0] += timeout + 0.1
            raise subprocess.TimeoutExpired(args, timeout)

        with (mock.patch.object(run.oracle, "check", return_value=[]),
              mock.patch.object(waits.time, "monotonic", side_effect=lambda: clock[0]),
              mock.patch.object(waits.subprocess, "run", side_effect=dump)):
            with self.assertRaisesRegex(run.Failure, "could not verify the checkpoint"):
                runner.checkpoint()
        self.assertEqual([("main", 9.0), ("crash", 4.0)], calls)
        self.assertEqual("timeout", self.wait_record()["result"])
        runner.model.settle.assert_not_called()

    def test_device_setup_uses_probe_and_rest_while_the_stream_is_empty(self):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.seed = self.w, 1
        runner.args = mock.Mock(apk="debug.apk", rounds=1)
        runner.probe = device.Probe()
        runner.logcat = mock.Mock(spec=["start"])
        runner.open_app, runner.setting, runner.log = mock.Mock(), mock.Mock(), mock.Mock()
        runner.command = mock.Mock(return_value=(True, ""))
        stopped = {"boot": "first", "seq": 0, "engine": {"running": False, "starts": 0}}
        started = {"boot": "first", "seq": 1, "engine": {"running": True, "starts": 1}}
        with (mock.patch.object(run, "shell", return_value="1"),
              mock.patch.object(run, "adb", return_value=(0, "")) as adb,
              mock.patch.object(device, "crash_log_cursor", return_value=(13, 0)),
              mock.patch.object(device, "probe_snapshot", side_effect=[stopped, started]) as probe,
              mock.patch.object(device, "phone_json", return_value=({"myID": "ABCD-EFGH"}, "")) as rest,
              mock.patch.object(waits.time, "sleep")):
            runner.setup_device()
        runner.logcat.start.assert_called_once_with()
        adb.assert_any_call("logcat", "-b", "main", "-G", "16M")
        adb.assert_any_call("logcat", "-b", "crash", "-G", "1M")
        rest.assert_called_once_with("/rest/system/status")
        self.assertEqual("ABCD-EFGH", runner.phone_id)
        self.assertEqual(2, probe.call_count)
        self.assertIn("/await?", probe.call_args.args[0])


if __name__ == "__main__":
    unittest.main()
