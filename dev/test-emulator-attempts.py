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
import sys

attempt = Path(os.environ["ATTEMPT"])
scenario = os.environ["SCENARIO"]
events = attempt / "events"
history = events.read_text().splitlines() if events.exists() else []
samples = sum(line == "memory" for line in history)

def record(event):
    with events.open("a") as out:
        print(event, file=out)

match sys.argv[1:]:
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
    case ["shell", "getprop", "sys.boot_completed"]:
        record("boot-property")
        print(0 if scenario == "late-boot" and history.count("boot-property") < 2 else 1)
    case ["shell", "dumpsys", "activity", "users"]:
        print("  mStartedUsers:\n    User #0: state=RUNNING_UNLOCKED")
    case ["shell", "dumpsys", "activity", "broadcasts"]:
        record("broadcasts")
        # A registered receiver's filter names the action without any delivery.
        print('    Receiver Resolver Table:\n        android.intent.action.BOOT_COMPLETED:')
        print('      Action: "android.intent.action.BOOT_COMPLETED"')
        pending = scenario == "late-boot" and history.count("broadcasts") < 2
        user = 10 if scenario == "other-user" else 0
        if scenario == "filter-only":
            pass
        elif pending:
            print("    Pending broadcasts:\n    Broadcast #4:")
        else:
            print("    Historical broadcasts:\n    Historical Broadcast #21:")
        if scenario != "filter-only":
            print(f"      BroadcastRecord{{9d0c688 android.intent.action.BOOT_COMPLETED/u{user}}} to user {user}")
            print("      Intent { act=android.intent.action.BOOT_COMPLETED flg=0x89000010 (has extras) }")
    case ["shell", "dumpsys", "activity", "exit-info"]:
        if scenario == "unreadable-kills":
            record("heartbeat")
            sys.exit(1)
        if scenario == "partial-kills":
            # dumpsys reports a dump timeout and still exits 0.
            record("heartbeat")
            print("ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)")
            print("          timestamp=2026-12-07 02:38:45.084 pid=456 realUid=10118 packageUid=10118 user=0")
            print("*** SERVICE 'activity' DUMP TIMEOUT (10000ms) EXPIRED ***")
            sys.exit(0)
        if scenario == "delayed":
            clock = attempt / "time"
            if samples == 1:
                clock.write_text("11\n")
            record(f"heartbeat-at {clock.read_text().strip()}")
        if scenario == "kill" and history[-1] == "heartbeat" and "kill" not in history:
            record("kill")
        print("ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)")
        print("  package: com.example")
        if "kill" in history or (scenario == "kill" and history[-1] == "heartbeat"):
            print("          timestamp=2026-12-07 02:38:45.084 pid=456 realUid=10118 packageUid=10118 user=0")
            print("          process=com.example reason=3 (LOW MEMORY) subreason=0 (UNKNOWN) status=0")
        print("          timestamp=2026-12-07 02:38:40.000 pid=123 realUid=10118 packageUid=10118 user=0")
        print("          process=com.example reason=15 (STATE CHANGE) subreason=0 (UNKNOWN) status=0")
        record("heartbeat")
    case _:
        sys.exit(f"Unexpected adb call: {sys.argv[1:]}")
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
            events = (attempt / "events").read_text().splitlines()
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

    def test_unreadable_kill_record_cannot_satisfy_readiness(self):
        result, events = self.run_gate("unreadable-kills")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Guest memory did not settle", result.stderr)
        self.assertNotIn("16 KB emulator ready", result.stdout)

    def test_a_partial_kill_record_cannot_satisfy_readiness(self):
        result, events = self.run_gate("partial-kills")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Guest memory did not settle", result.stderr)

    def test_a_receiver_filter_is_not_a_delivered_boot_broadcast(self):
        result, events = self.run_gate("filter-only")
        self.assertEqual(result.returncode, 1)
        self.assertIn("did not report BOOT_COMPLETED", result.stderr)
        self.assertNotIn("memory", events)

    def test_another_users_boot_broadcast_does_not_count(self):
        result, events = self.run_gate("other-user")
        self.assertEqual(result.returncode, 1)
        self.assertIn("did not report BOOT_COMPLETED", result.stderr)

    def test_waits_for_the_device_to_report_boot_completed(self):
        result, events = self.run_gate("late-boot")
        self.assert_ready(result)
        self.assertEqual(events.count("boot-property"), 5)
        self.assertEqual(events.count("broadcasts"), 3)
        self.assertLess(events.index("broadcasts"), events.index("memory"))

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
