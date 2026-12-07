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

if sys.argv[2].startswith("while "):
    Path(os.environ["SAMPLER_PID"]).write_text(str(os.getpid()))
    signal.pause()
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

    def run_workload(self, result):
        run = subprocess.run(
            [sys.executable, "-I", SCRIPT, self.capture, self.out, sys.executable, "-c",
             WORKLOAD, self.calls, self.sampler, str(result)],
            env={
                **os.environ,
                "PATH": f"{self.root}:{os.environ['PATH']}",
                "SAMPLER_PID": str(self.sampler),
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
        chunks = [b"PackageManager: installation completed for package:app.avoska.\n"]
        events = Mock()
        events.read.side_effect = lambda: chunks.pop(0)
        recorded = []

        def snapshot(out, phase, marker):
            recorded.append((phase, marker))
            if phase == "installed":
                # The harness writes this while the preceding snapshot is still running.
                chunks.append(b"AvoskaEngine: Syncthing started: device\n")
                workload.poll.return_value = 0

        with patch.dict(observe.__globals__, {"snapshot": snapshot}), patch("time.sleep"):
            observe(events, self.out, workload)
        self.assertEqual([phase for phase, _ in recorded], ["installed", "syncthing-start"])

    def test_records_split_across_reads_are_joined(self):
        observe = runpy.run_path(str(SCRIPT))["observe"]
        events = Mock()
        events.read.side_effect = [
            b"AvoskaEngine: Syncthing sta",
            b"rted: device\r\nAvoskaEngine: Download published, trailing fragment",
        ]
        workload = Mock()
        workload.poll.side_effect = [None, 0]
        snapshot = Mock()
        with patch.dict(observe.__globals__, {"snapshot": snapshot}), patch("time.sleep"):
            observe(events, self.out, workload)
        snapshot.assert_called_once_with(self.out, "syncthing-start", "AvoskaEngine: Syncthing started: device")

    def test_signalled_workload_returns_shell_status_and_reaps_sampler(self):
        self.capture.touch()
        result = self.run_workload("signal")
        self.assertEqual(result.returncode, 143, result.stderr)
        with self.assertRaises(ProcessLookupError):
            os.kill(int(self.sampler.read_text()), 0)

    def test_kill_extraction_warns_and_continues_to_next_attempt(self):
        for number in (1, 2):
            capture = self.root / f"emulator-{number}" / "boot-logcat.txt"
            capture.parent.mkdir()
            capture.write_text("00:00 I lowmemorykiller: Kill 'test'\n00:00 I system: unrelated\n")
        (self.out / "attempt-1" / "lmkd-kills.txt").mkdir(parents=True)
        result = subprocess.run(
            [sys.executable, "-I", SCRIPT, "--record-kills", self.root, self.out],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("::warning::Emulator memory diagnostics: extract kills from attempt 1", result.stderr)
        self.assertEqual(
            (self.out / "attempt-2" / "lmkd-kills.txt").read_text(),
            "00:00 I lowmemorykiller: Kill 'test'\n",
        )


if __name__ == "__main__":
    unittest.main()
