#!/usr/bin/env python3
"""Host regression checks for the best-effort emulator memory collector."""

from pathlib import Path
import os
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch


SCRIPT = Path(__file__).with_name("emulator-memory.py")
FAKE_ADB = """#!/usr/bin/env python3
import os
from pathlib import Path
import signal
import sys

if sys.argv[-1].startswith("while "):
    sampler = Path(os.environ["SAMPLER_PID"])
    sampler.write_text(str(os.getpid()))
    if "wait-for-device" in sys.argv:
        sampler.with_suffix(".reconnected").touch()
    elif os.environ["FAKE_REBOOT"] == "1":
        sys.exit(255)
    signal.pause()
if sys.argv[2:] == ["pm", "path", "app.avoska"]:
    if os.environ["FAKE_INSTALL"] == "1" and Path(os.environ["WORKLOAD_CALLS"]).exists():
        print("package:/data/app/app.avoska/base.apk")
        sys.exit(0)
    sys.exit(1)
print("MemAvailable: 600000 kB")
"""
WORKLOAD = """
from pathlib import Path
import os
import signal
import sys
import time

calls, sampler, result = sys.argv[1:]
if result == "signal":
    while not Path(sampler).exists():
        time.sleep(0.01)
if result == "reboot":
    while not Path(sampler).with_suffix(".reconnected").exists():
        time.sleep(0.01)
    result = "0"
with Path(calls).open("a") as out:
    print("workload", file=out)
if result == "signal":
    os.kill(os.getpid(), signal.SIGTERM)
sys.exit(int(result))
"""


class EmulatorMemoryTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.out = self.root / "diagnostics"
        self.capture = self.root / "boot-logcat.txt"
        self.calls = self.root / "calls"
        self.sampler = self.root / "sampler"
        adb = self.root / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(0o700)

    def run_workload(self, result, install=False):
        opts = ["--guest-reboot"] if result == "reboot" else []
        run = subprocess.run(
            [sys.executable, "-I", SCRIPT, *opts, self.capture, self.out, sys.executable, "-c",
             WORKLOAD, self.calls, self.sampler, str(result)],
            env={
                **os.environ,
                "PATH": f"{self.root}:{os.environ['PATH']}",
                "SAMPLER_PID": str(self.sampler),
                "WORKLOAD_CALLS": str(self.calls),
                "FAKE_INSTALL": "1" if install else "0",
                "FAKE_REBOOT": "1" if result == "reboot" else "0",
            },
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(self.calls.read_text(), "workload\n")
        return run

    def test_missing_capture_warns_and_runs_the_workload_once(self):
        result = self.run_workload(0)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("::warning::Emulator memory diagnostics: open boot log", result.stderr)
        self.assertTrue((self.out / "before-test.txt").is_file())

    def test_installed_snapshot_uses_package_manager_without_a_boot_log(self):
        result = self.run_workload(0, install=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(
            (self.out / "installed.txt").read_text().startswith(
                "pm path app.avoska: package:/data/app/app.avoska/base.apk\n"
            )
        )

    def test_snapshot_write_failure_preserves_workload_failure(self):
        self.capture.touch()
        (self.out / "before-test.txt").mkdir(parents=True)
        result = self.run_workload(7)
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertIn("::warning::Emulator memory diagnostics: write before-test snapshot", result.stderr)

    def test_late_marker_is_drained_after_exit(self):
        observe = runpy.run_path(str(SCRIPT))["observe"]
        workload = Mock()
        workload.poll.return_value = None
        chunks = [b"AvoskaEngine: Syncthing started: device\n"]
        events = Mock()
        events.read.side_effect = lambda: chunks.pop(0)
        recorded = []

        def snapshot(out, phase, marker):
            recorded.append((phase, marker))
            if phase == "syncthing-start":
                # The harness writes this while the preceding snapshot is still running.
                chunks.append(
                    b"I AvoskaDiag: Download published: video, 4096 bytes, blocks reused=0, fetched=1\n"
                    b"I AvoskaDiag: Download published: document, 32 bytes, blocks reused=1, fetched=0\n"
                    b"I AvoskaDiag: Download published: video, 8192 bytes, blocks reused=0, fetched=2\n"
                )
                workload.poll.return_value = 0

        with patch.dict(observe.__globals__, {"snapshot": snapshot, "installed_package": Mock(return_value=None)}), patch("time.sleep"):
            observe(events, self.out, workload)
        self.assertEqual([phase for phase, _ in recorded], ["syncthing-start", "download-1", "download-2"])
        self.assertIn("video, 4096 bytes", recorded[1][1])
        self.assertIn("document, 32 bytes", recorded[2][1])

    def test_records_split_across_reads_are_joined(self):
        observe = runpy.run_path(str(SCRIPT))["observe"]
        events = Mock()
        events.read.side_effect = [
            b"AvoskaEngine: Syncthing sta",
            b"rted: device\r\nAvoskaDiag: Download published: trailing fragment",
        ]
        workload = Mock()
        workload.poll.side_effect = [None, 0]
        snapshot = Mock()
        with patch.dict(observe.__globals__, {"snapshot": snapshot, "installed_package": Mock(return_value=None)}), patch("time.sleep"):
            observe(events, self.out, workload)
        snapshot.assert_called_once_with(self.out, "syncthing-start", "AvoskaEngine: Syncthing started: device")

    def test_background_marker_captures_transport_for_the_end_to_end_job(self):
        observe = runpy.run_path(str(SCRIPT))["observe"]
        events = Mock()
        events.read.return_value = b"I AvoskaE2E: before the background completion\n"
        workload = Mock()
        workload.poll.return_value = 0
        with (
            patch.dict(os.environ, {"AVOSKA_ADB_TRANSPORT_IMAGE": "default"}),
            patch.dict(observe.__globals__, {"installed_package": Mock(return_value=None)}),
            patch("subprocess.run") as capture,
        ):
            observe(events, self.out, workload)
        self.assertEqual(
            capture.call_args.args[0][-2:],
            ["capture-adb-transport", self.out / "adb-transport-checkpoint.txt"],
        )

    def test_signalled_workload_returns_shell_status_and_reaps_sampler(self):
        self.capture.touch()
        result = self.run_workload("signal")
        self.assertEqual(result.returncode, 143, result.stderr)
        with self.assertRaises(ProcessLookupError):
            os.kill(int(self.sampler.read_text()), 0)

    def test_guest_reboot_restarts_and_reaps_the_sampler(self):
        self.capture.touch()
        result = self.run_workload("reboot")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Sampler disconnected with status 255", (self.out / "proc-meminfo.txt").read_text())
        self.assertNotIn("sampler exited early", result.stderr)
        with self.assertRaises(ProcessLookupError):
            os.kill(int(self.sampler.read_text()), 0)

    def test_host_logs_survive_a_kill_extraction_error(self):
        for number in (1, 2):
            capture = self.root / f"emulator-{number}" / "boot-logcat.txt"
            capture.parent.mkdir()
            capture.write_text("00:00 I lowmemorykiller: Kill 'test'\n00:00 I system: unrelated\n")
            for name in ("adb-server.log", "emulator.log"):
                (capture.parent / name).write_text(f"{name} for attempt {number}\n")
        (self.out / "attempt-1" / "lmkd-kills.txt").mkdir(parents=True)
        result = subprocess.run(
            [sys.executable, "-I", SCRIPT, "--collect-attempt-logs", self.root, self.out],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("::warning::Emulator memory diagnostics: extract kills from attempt 1", result.stderr)
        self.assertEqual(
            (self.out / "attempt-2" / "lmkd-kills.txt").read_text(),
            "00:00 I lowmemorykiller: Kill 'test'\n",
        )
        for number in (1, 2):
            for name in ("adb-server.log", "emulator.log"):
                self.assertEqual(
                    (self.out / f"attempt-{number}" / name).read_text(),
                    f"{name} for attempt {number}\n",
                )


if __name__ == "__main__":
    unittest.main()
