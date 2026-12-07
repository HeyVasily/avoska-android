#!/usr/bin/env python3
"""Host regression checks for the emulator readiness gate."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("emulator-attempts.sh")
FAKE_ADB = r"""#!/usr/bin/env python3
import os
from pathlib import Path
import re
import sys

attempt = Path(os.environ["ATTEMPT"])
scenario = os.environ["SCENARIO"]
events = attempt / "events"
history = events.read_text().splitlines() if events.exists() else []
samples = sum(line == "memory" for line in history)

def record(event):
    with events.open("a") as out:
        print(event, file=out)

def lmk(kills):
    lines = ["ACTIVITY MANAGER LMK KILLS (dumpsys activity lmk)", f"  Total number of kills: {kills}"]
    return "\n".join(lines + [f"    kills at or below oom_adj {adj}: 0" for adj in (999, 900, 0)])

def device(command):
    # A dev/device-wait.sh read: (output, remote status), or None for a read without the sentinel.
    if command == "su 0 id -u 2>&1":
        return ("/system/bin/sh: su: inaccessible or not found", 127) if scenario == "no-root" else ("0", 0)
    if command == "su 0 getprop ro.runtime.firstboot":
        record("boot-property")
        return ("", 0) if scenario == "late-boot" and history.count("boot-property") < 2 else ("1796613287890", 0)
    if command == "dumpsys activity users":
        return ("  mStartedUsers:\n    User #0: state=RUNNING_UNLOCKED", 0)
    if command == "dumpsys activity lmk":
        # The read that accepts a quiet window follows another kill read without a memory sample.
        final = bool(history) and history[-1] == "heartbeat"
        record("heartbeat")
        if scenario == "delayed":
            clock = attempt / "time"
            if samples == 1:
                clock.write_text("11\n")
            record(f"heartbeat-at {clock.read_text().strip()}")
        if scenario == "header-only":
            return ("ACTIVITY MANAGER LMK KILLS (dumpsys activity lmk)", 0)
        if scenario == "truncated":
            return None
        if scenario == "stderr-diagnostic":
            print("Error dumping service info: (Broken pipe) activity", file=sys.stderr)
            return (lmk(0), 0)
        if scenario == "kill" and final and "kill" not in history:
            record("kill")
            return (lmk(1), 0)
        return (lmk(1 if "kill" in history else 0), 0)
    sys.exit(f"Unexpected device command: {command}")

args = sys.argv[1:]
if len(args) == 2 and args[0] == "shell" and "AVOSKA-RC-" in args[1]:
    answer = device(args[1].split("; avoska_rc=")[0])
    if answer is None:
        print("ACTIVITY MANAGER LMK KILLS (dumpsys activity lmk)")
    else:
        out, rc = answer
        print(out)
        print()
        trailer = re.search(r"echo (AVOSKA-RC-[0-9a-f]{32}=)\$avoska_rc$", args[1])
        assert trailer, args
        print(f"{trailer[1]}{rc}")
    sys.exit(0)
match args:
    case ["shell", "getconf", "PAGE_SIZE"]:
        print(16384)
    case ["shell", "am", "wait-for-broadcast-idle"]:
        pass
    case ["shell", "cat", "/proc/meminfo"]:
        record("memory")
        if scenario == "unknown":
            invalid = {
                2: ("MemAvailable: unreadable kB", 0),
                3: ("MemAvailable: 600000 MB", 0),
                4: ("MemAvailable: 600000 kB\nMemAvailable: 600000 kB", 0),
                5: ("MemAvailable: 600000 kB", 1),
                6: ("MemAvailable: 400000 kB", 0),
            }
            if samples in invalid:
                output, status = invalid[samples]
                print(output)
                sys.exit(status)
        print("MemAvailable: 600000 kB")
    case _:
        sys.exit(f"Unexpected adb call: {args}")
"""
RUN_GATE = """
source "$1"
readiness_seconds() { cat "$ATTEMPT/time"; }
sleep() {
    if [ "$1" = 1 ]; then
        printf '%s\n' "$(($(readiness_seconds) + 4))" > "$ATTEMPT/time"
    fi
}
ready_16kb "$ATTEMPT"
"""


class EmulatorAttemptsTest(unittest.TestCase):
    def run_gate(self, scenario):
        with tempfile.TemporaryDirectory() as directory:
            attempt = Path(directory)
            adb = attempt / "adb"
            adb.write_text(FAKE_ADB)
            adb.chmod(0o700)
            (attempt / "time").write_text("0\n")
            result = subprocess.run(
                ["bash", "-c", RUN_GATE, "test-emulator-attempts", SCRIPT],
                env={
                    **os.environ,
                    "PATH": f"{attempt}:{os.environ['PATH']}",
                    "ATTEMPT": str(attempt),
                    "SCENARIO": scenario,
                },
                text=True,
                capture_output=True,
                check=False,
                timeout=45,
            )
            events_file = attempt / "events"
            events = events_file.read_text().splitlines() if events_file.exists() else []
            return result, events

    def assert_ready(self, result):
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("16 KB emulator ready", result.stdout)

    def test_slow_first_sample_starts_the_window(self):
        result, events = self.run_gate("delayed")
        self.assert_ready(result)
        self.assertGreaterEqual(events.count("memory"), 3)
        heartbeats = [
            int(event.split()[1]) for event in events if event.startswith("heartbeat-at ")
        ]
        self.assertEqual(heartbeats[0], 11)
        self.assertGreaterEqual(heartbeats[-1] - heartbeats[0], 10)

    def test_invalid_or_failed_reads_and_pressure_reset_the_window(self):
        result, events = self.run_gate("unknown")
        self.assert_ready(result)
        self.assertGreaterEqual(events.count("memory"), 10)
        self.assertEqual(events.count("heartbeat"), events.count("memory") - 4)

    def test_kill_at_final_capture_restarts_the_window(self):
        result, events = self.run_gate("kill")
        self.assert_ready(result)
        self.assertGreaterEqual(events[events.index("kill") + 1:].count("memory"), 3)

    def assert_not_ready(self, scenario):
        result, events = self.run_gate(scenario)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Guest memory did not settle", result.stderr)
        self.assertNotIn("16 KB emulator ready", result.stdout)
        self.assertIn("heartbeat", events)

    def test_a_kill_count_without_its_total_cannot_satisfy_readiness(self):
        self.assert_not_ready("header-only")

    def test_a_truncated_kill_count_cannot_satisfy_readiness(self):
        self.assert_not_ready("truncated")

    def test_a_dump_diagnostic_with_exit_0_cannot_satisfy_readiness(self):
        self.assert_not_ready("stderr-diagnostic")

    def test_a_missing_root_shell_is_a_capability_error(self):
        result, events = self.run_gate("no-root")
        self.assertEqual(result.returncode, 1)
        self.assertIn("needs a root shell", result.stderr)
        self.assertNotIn("boot-property", events)

    def test_waits_for_the_device_to_report_boot_completed(self):
        # The fake adb fails the gate on any other device read, `dumpsys activity broadcasts` too.
        result, events = self.run_gate("late-boot")
        self.assert_ready(result)
        self.assertEqual(events.count("boot-property"), 3)
        self.assertLess(events.index("boot-property"), events.index("memory"))

    def test_post_boot_failure_keeps_logs_without_a_boot_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            attempt = Path(directory)
            out = attempt / "diagnostics"
            output = attempt / "github-output"
            (attempt / "booted").touch()
            for name in ("emulator.log", "boot-logcat.txt"):
                (attempt / name).write_text(name)
            subprocess.run(
                ["bash", SCRIPT, "diagnose", attempt, out],
                env={**os.environ, "GITHUB_OUTPUT": str(output)},
                check=True,
            )
            self.assertEqual(output.read_text(), "booted=true\n")
            for name in ("emulator.log", "boot-logcat.txt"):
                self.assertEqual((out / name).read_text(), name)


if __name__ == "__main__":
    unittest.main()
