#!/usr/bin/env python3
"""Host tests for dev/device-wait.sh and the observers that conclude an absence.

An absence observer (process_gone, app_task_gone, syncthing_closed, top_activity) may answer "no"
or "gone" only from a completed device read. Against a stalled adb, `device offline`, exit 255,
output without the sentinel and empty output it answers unknown (2), and its wait never succeeds.
A wait whose observer reaches a log function (log_source) fails the run, however it was called.
"""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

DEV = Path(__file__).resolve().parent
FAKE_ADB = r"""#!/usr/bin/env python3
import os, sys, time
mode = os.environ["FAKE"]
cmd = sys.argv[-1]
if mode == "stall":
    time.sleep(30)
elif mode == "offline":
    print("error: device offline", file=sys.stderr)
    sys.exit(1)
elif mode == "exit255":
    sys.exit(255)
elif mode == "no-sentinel":
    print("partial output")
elif mode == "empty":
    pass
elif mode == "complete":
    canned = {
        "pidof": ("", 1),
        "am stack list": ("RootTask id=1 type=home\n  taskId=1: com.android.launcher3/.Launcher", 0),
        "cat /proc/net/tcp": ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                              "   0: 00000000:55F0 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 1 1", 0),
        "dumpsys activity activities": ("ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\nDisplay #0", 0),
    }
    for key, (out, rc) in canned.items():
        if cmd.startswith(key):
            print(out)
            print(f"AVOSKA-RC={rc}")
            break
    else:
        sys.exit(f"unexpected command {cmd}")
"""

# (script, function, arguments, helper functions it needs)
OBSERVERS = [
    ("instrumented-tests.sh", "process_gone", "1234", []),
    ("instrumented-tests.sh", "app_task_gone", "", ["output_has_local"]),
    ("bundle-smoke.sh", "syncthing_closed", "10123", ["loopback_listeners"]),
    ("e2e-emulator.sh", "top_activity", "", []),
]
FAILURES = ("stall", "offline", "exit255", "no-sentinel", "empty")


def function(script, name):
    """The definition of a top-level or indented function in a script, by its text."""
    text = (DEV / script).read_text()
    m = re.search(rf"^(\s*){name}\(\) \{{.*?^\1\}}$", text, re.S | re.M)
    if not m:
        m = re.search(rf"^(\s*){name}\(\) \{{[^\n]*\}}$", text, re.M)
    assert m, f"{name} not found in {script}"
    return m.group(0)


def run_bash(body, env=None, timeout=60):
    with tempfile.TemporaryDirectory() as d:
        adb = Path(d) / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(0o700)
        out = Path(d) / "out"
        out.mkdir()
        script = f"""
set -uo pipefail
OUT={out}
PKG=app.avoska
REST_LISTENER=0100007F:1F90
die() {{ echo "DIE: $*"; exit 1; }}
source {DEV / 'device-wait.sh'}
{body}
"""
        return subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=timeout,
                              env={**os.environ, "PATH": f"{d}:{os.environ['PATH']}", **(env or {})})


class AbsenceObserverTest(unittest.TestCase):
    def check(self, script, name, args, helpers, mode):
        defs = "\n".join(function(script, f) for f in helpers + [name])
        body = f"""{defs}
rc=0
WAIT_DEADLINE=$((SECONDS + 2)) {name} {args} >/dev/null 2>&1 || rc=$?
echo "direct=$rc"
if wait_until 2 "{name}" {name} {args} 2>/dev/null; then echo wait=ok; else echo wait=timeout; fi
"""
        return run_bash(body, {"FAKE": mode})

    def test_incomplete_reads_are_unknown_and_never_satisfy_the_wait(self):
        for script, name, args, helpers in OBSERVERS:
            for mode in FAILURES:
                with self.subTest(observer=name, adb=mode):
                    result = self.check(script, name, args, helpers, mode)
                    self.assertIn("direct=2", result.stdout, result.stdout + result.stderr)
                    self.assertIn("wait=timeout", result.stdout, result.stdout + result.stderr)

    def test_a_completed_read_concludes(self):
        for script, name, args, helpers in OBSERVERS:
            with self.subTest(observer=name):
                result = self.check(script, name, args, helpers, "complete")
                expected = "direct=1" if name == "top_activity" else "direct=0"
                self.assertIn(expected, result.stdout, result.stdout + result.stderr)


class LogSourceGuardTest(unittest.TestCase):
    CALLS = {
        "directly": "wait_until 2 w marked",
        "via not": "wait_until 2 w not marked",
        "quoted": 'wait_until 2 w "marked"',
        "through a subshell": "wait_until 2 w in_subshell",
        "through a variable": 'f=marked; wait_until 2 w "$f"',
    }

    def test_a_wait_that_reaches_a_log_function_dies(self):
        for how, call in self.CALLS.items():
            with self.subTest(how=how):
                result = run_bash(f"""
marked() {{ log_source; return 1; }}
in_subshell() {{ local x; x="$(marked)"; return 1; }}
{call}
echo survived
""", {"FAKE": "empty"})
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("DIE: the wait for", result.stdout)
                self.assertNotIn("survived", result.stdout)

    def test_a_log_function_outside_waits_is_allowed(self):
        result = run_bash("""
marked() { log_source; return 0; }
state() { return 0; }
marked
wait_until 2 w state && echo waited
""", {"FAKE": "empty"})
        self.assertIn("waited", result.stdout, result.stderr)


class WaitUntilTest(unittest.TestCase):
    def test_no_poll_starts_after_the_deadline_and_the_last_one_is_reported(self):
        result = run_bash("""
n=0
poll() { n=$((n + 1)); echo "poll $n"; return 2; }
wait_until 2 w poll || true
echo "polls=$n"
echo "last=$WAIT_LAST"
""", {"FAKE": "empty"})
        polls = int(re.search(r"polls=(\d+)", result.stdout).group(1))
        self.assertLessEqual(polls, 3)
        self.assertIn(f"last=unknown (status 2): poll {polls}", result.stdout)
        self.assertIn(f"last observation: unknown (status 2): poll {polls}", result.stderr)


if __name__ == "__main__":
    unittest.main()
