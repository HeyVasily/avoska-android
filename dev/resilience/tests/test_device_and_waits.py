"""Reads that must not certify what they could not see, and waits that keep their deadline."""

import json
import os
from pathlib import Path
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
REST_PROBE = {"boot": "boot", "engine": {"apiAddress": "127.0.0.1:1234", "running": True, "starts": 1}}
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


class StorageOpenedTest(unittest.TestCase):
    def test_a_boot_counts_when_any_of_its_processes_opened_the_storage(self):
        for current, recorded, expected in (("7", "6", False), ("7", "7", True), (None, "7", None), ("7", None, None)):
            with self.subTest(current=current, recorded=recorded), \
                    mock.patch.object(device, "field", side_effect=lambda command, _: current if "boot_count" in command else recorded):
                self.assertIs(expected, device.storage_opened())


class EvidenceTest(unittest.TestCase):
    def test_dump_marker_cannot_validate_an_old_file_if_the_writer_fails(self):
        guest_path = "/data/local/tmp/avoska-resilience-ui.xml"
        with tempfile.TemporaryDirectory() as output:
            stale = Path(output) / "old.xml"
            stale.write_text('<?xml version="1.0"?><hierarchy><node text="Download now" '
                             'package="app.avoska" bounds="[30,40][50,60]"/></hierarchy>')

            def shell(command):
                # The writer prints success without replacing the old tree. The shell's
                # removal stub leaves the old file in place, even though it exits successfully.
                script = f'function rm() {{ :; }}\nfunction uiautomator() {{ echo "UI hierchary dumped to: {stale}"; }}\n'
                rc, out = waits.run(["bash", "-c", script + command.replace(guest_path, str(stale))], timeout=5)
                return out.replace(str(stale), guest_path) if rc == 0 else None

            with mock.patch.object(device, "shell", side_effect=shell):
                self.assertIsNone(device.ui_positions(("Download now",)))

    def test_opening_row_is_revealed_from_behind_the_toolbar_before_tapping(self):
        path = "Action 019.pdf"
        runner = run.Run.__new__(run.Run)
        runner.device_command = mock.Mock()
        # Edges: the tab row ends at 162, Pause is centred at 574.
        bars = {"All files": (0, 114, 76, 162), "Pause": (150, 550, 224, 598)}

        def until(_, __, observe):
            self.assertFalse(observe()[0])
            self.assertTrue(observe())

        runner.wait = until
        # A row centred in the lower half of the tab row is still behind the toolbar.
        with mock.patch.object(device, "ui_positions", side_effect=[dict(bars, **{path: (16, 130, 210, 170)}),
                                                                  dict(bars, **{path: (16, 210, 210, 266)})]):
            runner.tap_opening_row(path)
        self.assertEqual(runner.device_command.call_args_list, [mock.call("input swipe 38 265 38 471 300"),
                                                                mock.call("input tap 113 238")])

    def test_ui_positions_use_enabled_nodes_in_avoska_and_reject_a_truncated_dump(self):
        state = """UI hierchary dumped to: /data/local/tmp/avoska-resilience-ui.xml
<?xml version="1.0"?>
<hierarchy>
  <node text="Download now" package="android" bounds="[10,20][30,40]"/>
  <node text="Download now" package="app.avoska" enabled="true" bounds="[30,40][50,60]"/>
  <node package="app.avoska" clickable="true" enabled="false">
    <node text="Download now" package="app.avoska" enabled="true" bounds="[20,30][40,50]"/>
  </node>
</hierarchy>
"""
        with mock.patch.object(device, "shell", return_value=state):
            self.assertEqual({"Download now": (40, 50)}, device.ui_positions(["Download now"]))
        with mock.patch.object(device, "shell", return_value=state.split("</hierarchy>")[0]):
            self.assertIsNone(device.ui_positions(["Download now"]))
        stale = "ERROR: could not get idle state.\n" + state.split("\n", 1)[1]
        with mock.patch.object(device, "shell", return_value=stale):
            self.assertIsNone(device.ui_positions(["Download now"]))

    def test_mobile_transport_is_from_the_matching_default_network(self):
        state = ("Active default network: 105\n"
                 "  NetworkAgentInfo{network{104} nc{[ Transports: WIFI Capabilities: INTERNET]}}\n"
                 "  NetworkAgentInfo{network(105) nc{[ Transports: CELLULAR Capabilities: INTERNET]}}\n")
        self.assertEqual("CELLULAR", device.parse_default_transport(state))
        self.assertEqual("WIFI", device.parse_default_transport(state.replace("network: 105", "network: 104")))
        self.assertEqual("none", device.parse_default_transport(state.replace("network: 105", "network: none")))
        self.assertIsNone(device.parse_default_transport(state.replace("network: 105", "network: 106")))

    def test_rename_uses_probe_history_across_a_boot_change(self):
        runner = run.Run.__new__(run.Run)
        old, new = "Series/Clip 001.mkv", "Series/Clip 011.mkv"
        runner.model = mock.Mock(moves={new: old})
        runner.request_history_id = "same journal"
        history = {"id": "same journal", "names": [old]}
        probe = {"boot": "restarted", "downloads": {"history": history}}
        self.assertEqual([], runner.requested_renames(probe))
        history["names"].append(new)
        self.assertEqual([new], runner.requested_renames(probe))
        history["id"] = "replaced journal"
        with self.assertRaisesRegex(run.Failure, "lost download request journal coverage") as error:
            runner.requested_renames(probe)
        self.assertEqual("HARNESS", error.exception.kind)

    def test_crash_check_accepts_rotation_of_reviewed_records_and_rejects_a_gap(self):
        other = "12-07 01:02:03.457 E AndroidRuntime: Process: other.app, PID: 234"
        runner = run.Run.__new__(run.Run)
        cursor = device.CrashLogCursor
        runner.crash_cursor = cursor(13, 0, 0)
        samples = [cursor(13, 8, 0), cursor(13, 9, 0),
                   cursor(13, 10, 4), cursor(13, 11, 5),
                   cursor(13, 13, 10), cursor(13, 13, 11)]
        with (mock.patch.object(device, "adb", return_value=(0, other)) as adb,
              mock.patch.object(device, "crash_log_cursor", side_effect=samples)):
            self.assertEqual([], runner.read_crashes())
            self.assertEqual(cursor(13, 8, 0), runner.crash_cursor)
            self.assertEqual([], runner.read_crashes())
            self.assertEqual(cursor(13, 10, 4), runner.crash_cursor)
            with self.assertRaisesRegex(run.Failure, "lost coverage") as error:
                runner.read_crashes()
        self.assertEqual("HARNESS", error.exception.kind)
        self.assertEqual([mock.call("logcat", "-d", "-b", "crash")] * 3, adb.call_args_list)

    def test_crash_cursor_parses_logd_totals(self):
        stats = "13\nsize/num   crash   Total\nTotal     2048/8 2048/8\nNow        512/2  512/2\n"
        with mock.patch.object(device, "shell", return_value=stats):
            self.assertEqual(device.CrashLogCursor(13, 8, 6), device.crash_log_cursor())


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
        self.enterContext(mock.patch.object(device, "probe_snapshot",
                                            return_value=REST_PROBE))
        key = "synthetic-test-api-key"
        config = f'<gui enabled="true"><address>127.0.0.1:0</address><apikey>{key}</apikey></gui>'.encode()
        config_error = f"<apikey>{key}</apikey>".encode()
        header_error = f"X-API-Key: {key}".encode()
        trailer = b"\nAVOSKA-NC-DONE\n"
        attempts = [
            (1, b"", config_error),
            (0, config, config_error), (7, b"", header_error),
            (0, config, config_error), (0, b"not HTTP" + trailer, header_error),
            (0, config, config_error), (0, b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n" + trailer, header_error),
            (0, config, config_error), (0, b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}" + trailer, header_error),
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
        self.assertIn("nc -w 10 127.0.0.1 1234", transport.args[0][-1])
        self.assertIn("&& printf", transport.args[0][-1])
        self.assertIn(header_error, transport.kwargs["input"])
        with open(self.w.log_path, encoding="utf-8") as f:
            outputs = (f.read(), waits.summary(self.w.log_path))
        for text in outputs:
            self.assertNotIn(key, text)
            self.assertNotIn("X-API-Key", text)
            self.assertNotIn("<apikey>", text)
            self.assertIn("exit code 7", text)

    def test_phone_rest_discards_credentials_when_the_api_rebinds(self):
        rebound = {**REST_PROBE, "engine": {**REST_PROBE["engine"], "apiAddress": "127.0.0.1:2345"}}
        config = '<gui enabled="true"><apikey>synthetic-key</apikey></gui>'
        with (mock.patch.object(device, "probe_snapshot", side_effect=[REST_PROBE, rebound]),
              mock.patch.object(device, "shell", return_value=config),
              mock.patch.object(waits, "run") as transport):
            status, reason = device.phone_rest("GET", "/rest/system/status")
        self.assertIsNone(status)
        self.assertEqual("REST session changed during the config read", reason)
        transport.assert_not_called()

    def test_phone_accepts_only_complete_framed_success_and_not_found(self):
        self.enterContext(mock.patch.object(device, "probe_snapshot",
                                            return_value=REST_PROBE))
        key = "synthetic-test-api-key"
        config = f'<gui enabled="true"><address>127.0.0.1:0</address><apikey>{key}</apikey></gui>'
        trailer = b"\nAVOSKA-NC-DONE\n"
        malformed = [
            (b"Content-Length: 4", b"{}", "body length"),
            (b"Content-Length: 1", b"{}", "body length"),
            (b"Content-Length: 2\r\nprivate-malformed-header", b"{}", "malformed HTTP header"),
            (b"Content-Length: 2\r\nContent-Length: 2", b"{}", "expected one"),
        ]
        for line in (b"HTTP/1.0 200 OK", b"HTTP/1.0 404 Not Found"):
            for headers, body, problem in malformed:
                with self.subTest(line=line, headers=headers):
                    response = line + b"\r\n" + headers + b"\r\n\r\n" + body + trailer
                    with (mock.patch.object(device, "shell", return_value=config),
                          mock.patch.object(waits, "run", return_value=(0, response))):
                        status, detail = device.phone_rest("GET", "/rest/config/devices/TEST")
                    self.assertIsNone(status)
                    self.assertIn(problem, detail)
                    self.assertNotIn("private-malformed-header", detail)
        body = "é".encode()
        with (mock.patch.object(device, "shell", return_value=config),
              mock.patch.object(waits, "run", return_value=(0, b"HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n" + body + trailer))):
            self.assertEqual((True, "é"), device.phone_rest("GET", "/rest/config/devices/TEST"))

    def test_phone_accepts_only_complete_objects_without_content_length(self):
        self.enterContext(mock.patch.object(device, "probe_snapshot",
                                            return_value=REST_PROBE))
        config = '<gui enabled="true"><address>127.0.0.1:0</address><apikey>synthetic-key</apikey></gui>'
        trailer = b"\nAVOSKA-NC-DONE\n"
        head = b"HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n"
        body = b'{"value":"' + b"x" * (2833 - len(b'{"value":""}\n')) + b'"}\n'
        expected = json.loads(body)
        self.assertEqual(2833, len(body))

        def rest(response):
            with mock.patch.object(waits, "run", return_value=(0, response + trailer)):
                return device.phone_rest("GET", "/rest/system/status")

        with mock.patch.object(device, "shell", return_value=config):
            answer, text = rest(head + body)
            self.assertTrue(answer)
            self.assertEqual(expected, json.loads(text))
            for length in range(len(body)):
                sliced = body[:length]
                answer, text = rest(head + sliced)
                if answer is not None:
                    self.assertTrue(answer, length)
                    self.assertEqual(expected, json.loads(text), length)
            for invalid in (b"27", b"[]", b"not JSON", b'{"value":NaN}'):
                self.assertIsNone(rest(head + invalid)[0])
            self.assertIsNone(rest(b"HTTP/1.0 404 Not Found\r\n\r\n{}")[0])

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

    def test_a_deselect_of_a_rename_waits_until_the_phone_lists_it(self):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.progress = waits.Waits(os.path.join(self.dir.name, "gate.jsonl"), scale=0.05), None
        runner.peer = mock.Mock(device_id="PEER", **{"status.return_value": {"sequence": 7}})
        for status, want in (({"remoteSequence": {"PEER": 7}}, "listed"), ({"remoteSequence": {"PEER": 6}}, "delayed"),
                             (None, "unavailable")):
            with mock.patch.object(device, "phone_json", return_value=(status, "detail")):
                self.assertEqual(want, runner.phone_lists_peer_index())
        behind_then_lost = [({"remoteSequence": {"PEER": 6}}, "")] + [(None, "no answer")] * 100
        with mock.patch.object(device, "phone_json", side_effect=behind_then_lost):
            self.assertEqual("delayed", runner.phone_lists_peer_index(), "a read succeeded")

    def test_catalogued_reads_the_rows_a_download_added(self):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.progress = self.w, None
        catalogue = {"version": 1, "id": "now", "folders": {run.FOLDER: [{"name": "old"}, {"name": "moves", "from": "old"}]}}

        def files(added):
            return lambda path: (added if path.endswith("-added.jsonl") else catalogue, True)
        rows = '\n{"name": "new", "folder": "f"}\n{"name": "cut'
        for added, expected in ((None, ["old"]), ({"id": "now"}, ["old"]), ('{"id": "now"}' + rows, ["old", "new"]), ('{"id": "before"}' + rows, ["old"])):
            with mock.patch.object(device, "read_json", side_effect=files(added)):
                self.assertEqual(expected, [n for n in ("old", "moves", "new", "cut") if runner.catalogued(n)], added)

    def test_checkpoint_retries_a_changing_snapshot_as_observed(self):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.out, runner.round = self.w, self.dir.name, 4
        runner.peer = mock.Mock(**{"index.return_value": {}})
        runner.model = mock.Mock(files={}, deleted=[], history={}, moves={}, old_rules=set(),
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

    def test_checkpoint_crash_evidence_shares_the_scaled_deadline(self):
        self.w.scale = 0.1
        runner = run.Run.__new__(run.Run)
        runner.w, runner.out, runner.round = self.w, self.dir.name, 4
        runner.model = mock.Mock(moves={})
        runner.snapshot = mock.Mock(return_value=({"library": {"files": {}}, "probe": {}}, ""))
        clock, calls = [0.0], []

        def dump(args, *, timeout, **kwargs):
            calls.append((args[1], timeout))
            if args[1] == "shell":
                clock[0] += 5
                return subprocess.CompletedProcess(args, 0, b"13\nTotal 0/0 0/0\nNow 0/0\n", b"")
            clock[0] += timeout + 0.1
            raise subprocess.TimeoutExpired(args, timeout)

        with (mock.patch.object(run.oracle, "check", return_value=[]),
              mock.patch.object(waits.time, "monotonic", side_effect=lambda: clock[0]),
              mock.patch.object(waits.subprocess, "run", side_effect=dump)):
            with self.assertRaisesRegex(run.Failure, "could not verify the checkpoint"):
                runner.checkpoint()
        self.assertEqual([("shell", 9.0), ("logcat", 4.0)], calls)
        self.assertEqual("timeout", self.wait_record()["result"])
        runner.model.settle.assert_not_called()

    def fixture(self, name):
        with open(os.path.join(HERE, "fixtures", name + ".json"), encoding="utf-8") as f:
            return json.load(f)

    def checkpoint_with_fixtures(self, *names):
        runner = run.Run.__new__(run.Run)
        runner.w, runner.out, runner.round = self.w, self.dir.name, 4
        runner.model = mock.Mock(moves={}, **{"settle.return_value": []})
        runner.snapshot = mock.Mock(side_effect=[(self.fixture(name), "") for name in names])
        return runner

    def test_checkpoint_rejects_known_bad_copies_before_retrying_missing_evidence(self):
        runner = self.checkpoint_with_fixtures("bad-copies-never-indexed", "good")
        runner.read_crashes = mock.Mock(side_effect=[None, []])
        with self.assertRaises(run.Failure) as error:
            runner.checkpoint()
        self.assertEqual(("INVARIANT", "copies"), (error.exception.kind, error.exception.invariant))
        runner.snapshot.assert_called_once()
        runner.read_crashes.assert_not_called()
        runner.model.settle.assert_not_called()
        saved_path = os.path.join(self.dir.name, "checkpoint-round4.json")
        with open(saved_path, encoding="utf-8") as f:
            saved = json.load(f)
        self.assertIsNone(saved["crashes"])
        self.assertIn(("evidence", "crash buffer evidence is incomplete"), run.oracle.check(saved))
        with mock.patch.object(sys, "argv", ["run.py", "--check", saved_path]), mock.patch("builtins.print") as output:
            self.assertEqual(1, run.main())
        output.assert_any_call("INVARIANT evidence: crash buffer evidence is incomplete")

    def test_checkpoint_retries_only_missing_evidence_on_the_quiet_snapshot(self):
        runner = self.checkpoint_with_fixtures("good")
        runner.read_crashes = mock.Mock(side_effect=[None, []])
        with mock.patch.object(waits.time, "sleep"):
            runner.checkpoint()
        runner.snapshot.assert_called_once()
        self.assertEqual(2, runner.read_crashes.call_count)
        self.assertEqual(1, self.wait_record()["unknown"])
        runner.model.settle.assert_called_once()

    def test_device_setup_uses_probe_and_rest_while_the_stream_is_empty(self):
        runner = run.Run.__new__(run.Run)
        runner.progress = None
        runner.w, runner.seed = self.w, 1
        runner.args = mock.Mock(apk="debug.apk", rounds=1, profile="rounds", trace=None)
        runner.servers = None
        runner.probe = device.Probe()
        runner.logcat = mock.Mock(spec=["start"])
        runner.open_app, runner.setting, runner.log = mock.Mock(), mock.Mock(), mock.Mock()
        runner.command = mock.Mock(return_value=(True, ""))
        stopped = {"boot": "first", "seq": 0, "engine": {"running": False, "starts": 0}}
        started = {"boot": "first", "seq": 1, "engine": {"running": True, "starts": 1},
                   "downloads": {"history": {"id": "journal", "names": []}}}
        with (mock.patch.object(run, "shell", return_value="1"),
              mock.patch.object(run, "adb", return_value=(0, "")) as adb,
              mock.patch.object(device, "crash_log_cursor", return_value=(13, 0)),
              mock.patch.object(device, "probe_snapshot", side_effect=[stopped, started]) as probe,
              mock.patch.object(device, "phone_json", return_value=({"myID": "ABCD-EFGH"}, "")) as rest,
              mock.patch.object(waits.time, "sleep")):
            runner.setup_device()
        runner.logcat.start.assert_called_once_with()
        adb.assert_any_call("logcat", "-b", "crash", "-G", "1M")
        rest.assert_called_once_with("/rest/system/status")
        self.assertEqual("ABCD-EFGH", runner.phone_id)
        self.assertEqual(2, probe.call_count)
        self.assertIn("/await?", probe.call_args.args[0])

    def test_standby_setup_checks_the_framework_resource_before_the_runtime_switch(self):
        runner = run.Run.__new__(run.Run)
        runner.progress = None
        runner.w = self.w
        runner.setting, runner.trace = mock.Mock(), mock.Mock()
        with mock.patch.object(device, "field", return_value="false"):
            with self.assertRaisesRegex(run.Failure, "does not enable"):
                runner.configure_app_standby()
        runner.setting.assert_not_called()
        with mock.patch.object(device, "field", side_effect=["true", "true"]):
            runner.configure_app_standby()
        self.assertEqual(runner.setting.call_args_list, [
            mock.call("global", "adaptive_battery_management_enabled", "1"),
            mock.call("global", "app_standby_enabled", "1"),
        ])

    def test_a_round_without_a_planned_fault_fails(self):
        runner = run.Run.__new__(run.Run)
        runner.faults, runner.trace = {}, mock.Mock()
        burst = [{"op": "kill"}, {"op": "sync"}, {"op": "wifi_off"}, {"op": "wifi_on"}]
        for runner.round, extra in ((2, ()), (1, run.FIRST_ROUND_FAULTS)):
            for fault in ("kill", *extra):
                runner.injected(fault)
            with self.assertRaisesRegex(run.Failure, "did not inject its planned faults"):
                runner.require_faults(burst)
            runner.injected("network loss")
            runner.require_faults(burst)

    def kill_with_probe(self, state, shell):
        runner = run.Run.__new__(run.Run)
        runner.progress = None
        runner.w = self.w
        runner.app_pid = mock.Mock(return_value="1879")
        runner.injected = mock.Mock()
        runner.probe = device.Probe()
        runner.probe.last = {"boot": "killed", "seq": 10}
        with (mock.patch.object(run, "time", mock.Mock(**{"time.side_effect": [10, 11]})),
              mock.patch.object(run, "shell", side_effect=shell),
              mock.patch.object(device, "pid", return_value=""),
              mock.patch.object(device, "probe_snapshot", side_effect=state),
              mock.patch.object(waits.time, "sleep")):
            return runner.kill()

    def test_kill_retries_a_lost_start_inside_one_visibility_wait(self):
        starts = []

        def shell(command):
            if command.startswith("am start"):
                starts.append(command)
            return ""

        def state(_):
            return {"boot": "restarted", "seq": len(starts), "session": {"visible": len(starts) == 2}}

        self.assertEqual({"pid": "1879"}, self.kill_with_probe(state, shell))
        self.assertEqual(["am start -W -n app.avoska/.MainActivity"] * 2, starts)
        with open(self.w.log_path, encoding="utf-8") as f:
            records = [json.loads(line) for line in f]
        self.assertEqual(3, len(records))
        self.assertTrue(all(record["result"] == "ok" for record in records))
        self.assertEqual(3, records[-1]["polls"])

    def test_kill_rejects_a_second_replacement_even_when_it_is_visible(self):
        state = iter([
            {"boot": "first-replacement", "seq": 1, "session": {"visible": False}},
            {"boot": "second-replacement", "seq": 2, "session": {"visible": True}},
        ])
        shell = mock.Mock(return_value="")
        with self.assertRaises(run.Failure) as error:
            self.kill_with_probe(lambda _: next(state), shell)
        self.assertEqual("STUCK", error.exception.kind)
        for boot in ("killed", "first-replacement", "second-replacement"):
            self.assertIn(repr(boot), str(error.exception))
        self.assertEqual([mock.call("run-as app.avoska kill -9 1879"),
                          mock.call("am start -W -n app.avoska/.MainActivity")], shell.call_args_list)
        with open(self.w.log_path, encoding="utf-8") as f:
            records = [json.loads(line) for line in f]
        self.assertEqual(["ok", "ok", "error"], [record["result"] for record in records])
        self.assertEqual(2, records[-1]["polls"])


if __name__ == "__main__":
    unittest.main()
