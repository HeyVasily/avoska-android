#!/usr/bin/env python3
"""Host tests for dev/device-wait.sh and the observers that conclude an absence.

An absence observer (process_gone, app_task_gone, syncthing_closed) may answer "no"
or "gone" only from a completed device read. Against a stalled adb, `device offline`, exit 255,
output without the sentinel and empty output it answers unknown (2), and its wait never succeeds.
A wait whose observer reaches a log function (log_source) fails the run, however it was called.
"""
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import tempfile
import unittest

DEV = Path(__file__).resolve().parent
FAKE_ADB = r"""#!/usr/bin/env python3
import json, os, re, sys, time
mode = os.environ.get("FAKE", "complete")
cmd = sys.argv[-1]
trailer = re.search(r"echo (AVOSKA-RC-[0-9a-f]{32}=)\$avoska_rc$", cmd)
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
elif mode in ("lookalike-cut", "lookalike-zero"):
    print("some output\nAVOSKA-RC=0")
    sys.exit(255 if mode == "lookalike-cut" else 0)
else:
    canned = {
        "pidof": ("", 1),
        "am stack list": ("RootTask id=1 type=home\n  taskId=1: com.android.launcher3/.Launcher\n", 0),
        "cat /proc/net/tcp": ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                              "   0: 00000000:55F0 00000000:0000 0A 00000000:00000000 00:00000000 10123 0 1 1\n", 0),
        "dumpsys activity activities": ("ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
                                        "Display #0\ntopResumedActivity=null\n", 0),
    }
    answers = {**canned, **json.loads(os.environ.get("ANSWERS", "{}"))}
    if mode == "lookalike-complete":
        answers = {"example": ("AVOSKA-RC=3\nAVOSKA-RC=0\n", 0)}
    for key, answer in answers.items():
        if cmd.startswith(key):
            out, rc, err, transport, end = (list(answer) + [None] * 5)[:5]
            print(out, end="")
            if err:
                print(err, file=sys.stderr)
            if end != "cut":
                assert trailer, cmd
                print(f"\n{trailer[1]}{rc}")
            sys.exit(transport or 0)
    sys.exit(f"unexpected command {cmd}")
"""

# (script, function, arguments, helper functions it needs)
OBSERVERS = [
    ("instrumented-tests.sh", "process_gone", "1234", []),
    ("instrumented-tests.sh", "app_task_gone", "", ["task_list", "output_has_local"]),
    ("bundle-smoke.sh", "syncthing_closed", "10123", ["loopback_listeners"]),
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
ROOT={shlex.quote(str(DEV.parent))}
SYNC_JOB=71 JOB_RUNNING_ID=710 RESULT_ID=712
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
WAIT_DEADLINE=$(($(now_us) + 300000)) {name} {args} >/dev/null 2>&1 || rc=$?
echo "direct=$rc"
if WAIT_SCALE_US=200000 wait_until 2 "{name}" {name} {args} 2>/dev/null; then echo wait=ok; else echo wait=timeout; fi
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
                self.assertIn("direct=0", result.stdout, result.stdout + result.stderr)


def run_observer(script, names, call, answers, extra=""):
    defs = "\n".join(function(script, name) for name in names.split())
    return run_bash(f"""
{defs}
{extra}
rc=0
{call} || rc=$?
printf 'direct=%s\n' "$rc"
""", {"ANSWERS": json.dumps(answers)})


class CompletedReadTest(unittest.TestCase):
    def test_payload_lookalikes_and_failed_transport(self):
        body = """
rc=0
device_sh example || rc=$?
printf 'status=%s remote=%s\n%s\n' "$rc" "$DEVICE_RC" "$DEVICE_OUT"
"""
        result = run_bash(body, {"FAKE": "lookalike-complete"})
        self.assertIn("status=0 remote=0\nAVOSKA-RC=3\nAVOSKA-RC=0", result.stdout)
        for mode in ("lookalike-cut", "lookalike-zero"):
            result = run_bash(body, {"FAKE": mode})
            self.assertIn("status=2 remote=\n", result.stdout)
        # Even the genuine trailer does not count if the transport itself failed.
        result = run_bash(body, {"ANSWERS": json.dumps({"example": ["payload", 0, None, 255]})})
        self.assertIn("status=2 remote=\n", result.stdout)

    def test_a_fresh_trailer_is_required_for_each_read(self):
        result = run_bash(r"""
timeout() {
  local trailer="$*"
  trailer="${trailer##*echo }"
  trailer="${trailer%%\$*}"
  if [ -e "$OUT/first-trailer" ]; then
    cat "$OUT/first-trailer"
  else
    printf '\n%s0\n' "$trailer" >"$OUT/first-trailer"
    cat "$OUT/first-trailer"
  fi
}
device_sh example && echo first=ok
rc=0
device_sh example || rc=$?
echo "second=$rc"
""")
        self.assertIn("first=ok\nsecond=2", result.stdout, result.stdout + result.stderr)

    def test_partial_or_malformed_process_and_job_state_is_unknown(self):
        script = "instrumented-tests.sh"
        checks = (
            ("app_running", "app_running", {"pidof": ["123", 0, None, 255]}, 2),
            ("app_running", "app_running", {"pidof": ["not a pid\n", 0]}, 2),
            ("process_gone", "process_gone 123", {"pidof": ["", 0]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["Could not find job 71", 23, None, 124, "cut"]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["Could not find job 71\n", 23]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["unknown(u0a123/jid71)\nCould not find job 71 in package app.avoska / user 0\n", 23]}, 0),
            ("job_state job_is job_active", "job_active", {"cmd jobscheduler": ["active\n ready\n\n", 0]}, 0),
            ("job_state job_is job_active", "job_active", {"cmd jobscheduler": ["active\n error\n\n", 0]}, 2),
            ("job_state job_settled", "job_settled 123", {"cmd jobscheduler": ["", 0]}, 2),
        )
        for names, call, answers, status in checks:
            with self.subTest(call=call, answers=answers):
                result = run_observer(script, names, call, answers, "restarted_from() { return 1; }")
                self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_a_child_forked_by_the_app_is_not_a_second_app_process(self):
        parent = "17667 (app.avoska) S 600 600 0 0 -1 1077952832 0 0\n"
        child = "17710 (app.avoska) R 17667 600 0 0 -1 1077952832 0 0\n"
        other = "17710 (app.avoska) S 600 600 0 0 -1 1077952832 0 0\n"
        checks = (
            ({"for p in 17667 17710": [parent + child, 0]}, "pid=17667 rc=0"),
            ({"for p in 17667 17710": [parent, 0]}, "pid=17667 rc=0"),
            ({"for p in 17667 17710": [parent + other, 0]}, "pid= rc=2"),
            ({"for p in 17667 17710": [parent + child, 0, None, 255]}, "pid= rc=2"),
        )
        for answers, expected in checks:
            with self.subTest(answers=answers):
                result = run_bash("""
rc=0
pid="$(app_pid 2>/dev/null)" || rc=$?
echo "pid=$pid rc=$rc"
""", {"ANSWERS": json.dumps({"pidof": ["17667 17710\n", 0], **answers})})
                self.assertIn(expected, result.stdout, result.stdout + result.stderr)

    def test_notification_prefix_followed_by_a_dump_error_is_unknown(self):
        helpers = "notifications app_notification output_has_local"
        error = "Error dumping service info: (Broken pipe) notification"
        for name, record in (("job_healthy", "710"), ("stop_shown", "712")):
            snapshot = ("Current Notification Manager state:\n  Notification List:\n"
                        f"    NotificationRecord(pkg=app.avoska user=0 id={record} tag=null)\n"
                        "       android.title=String (Sync stopped)\n    mArchive=Archive (0 notifications)\n")
            for output, stderr, status in ((snapshot, error, 2), (snapshot + error, None, 2),
                                           (snapshot, None, 0), (snapshot.split("mArchive")[0], None, 2)):
                with self.subTest(observer=name, output=output, stderr=stderr):
                    result = run_observer("instrumented-tests.sh", f"{helpers} {name}", f"{name} 123",
                                          {"dumpsys notification": [output, 0, stderr]},
                                          "same_process() { return 0; }\njob_active() { return 0; }")
                    self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_device_condition_rejects_missing_state_or_stderr(self):
        samples = (
            ("jobs_see_doze", "dumpsys jobscheduler", "DeviceIdleJobsController:\n  Idle mode: true\n"),
            ("battery_saver_on", "settings get", "1\n"),
            ("notifications_denied", "dumpsys package", "android.permission.POST_NOTIFICATIONS: granted=false\n"),
        )
        for observer, command, payload in samples:
            for output, stderr, status in ((payload, None, 0), (payload, "device error", 2), ("", None, 2)):
                with self.subTest(observer=observer, output=output, stderr=stderr):
                    result = run_observer("instrumented-tests.sh", observer, observer, {command: [output, 0, stderr]})
                    self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_restriction_requires_the_same_process_to_finish_and_report_the_stop(self):
        helpers = "probe_eval probe_in notifications app_notification output_has_local stop_shown restriction_reported"
        header = "Current Notification Manager state:\n  Notification List:\n"
        note = ("    NotificationRecord(pkg=app.avoska user=0 id=712 tag=null)\n"
                "       android.title=String (Sync stopped)\n")
        tail = "    mArchive=Archive (0 notifications)\n"
        for pid, ends, notification, status in (
            (123, 0, note, 1),
            (456, 1, note, 1),
            (123, 1, "", 1),
            (123, 1, note, 0),
        ):
            with self.subTest(pid=pid, ends=ends, notification=bool(notification)):
                snapshot = shlex.quote(json.dumps({"pid": pid, "job": {"ends": ends}}))
                result = run_observer("instrumented-tests.sh", helpers, "restriction_reported 123",
                                      {"dumpsys notification": [header + notification + tail, 0]},
                                      f"probe_read() {{ printf '%s\\n' {snapshot}; }}")
                self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_truncated_or_failed_health_response_cannot_save_a_listener(self):
        request = "printf 'GET /rest/noauth/health"
        body = '{"status":"OK"}\n'
        device = "-".join(["ABCDEF7"] * 8)
        named = f"HTTP/1.0 200 OK\r\nX-Syncthing-Id: {device}\r\n"
        unnamed = "HTTP/1.0 200 OK\r\nX-Syncthing-Id: not-for-logs\r\n\r\n"
        headers = f"{named}Content-Length: {len(body)}\r\n\r\n"
        table = ("sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
                 "0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 1\n")
        for response, remote, stderr, transport, status in (
            (headers + body[:-2], 0, None, 124, 2),
            (headers + body[:-2], 124, None, 0, 2),
            (headers + body[:-2], 0, None, 0, 2),
            (headers + body[:-1], 0, None, 0, 2),
            (named + "\r\n" + body[:-2], 0, None, 0, 2),
            (unnamed + body, 0, None, 0, 2),
            (unnamed + body, 124, None, 0, 2),
            (unnamed + body, 0, None, 124, 2),
            (headers + body, 0, "read failed", 0, 2),
            ("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n", 0, None, 0, 1),
            (headers + body, 0, None, 0, 0),
        ):
            with self.subTest(response=response, remote=remote, transport=transport, stderr=stderr):
                result = run_observer("bundle-smoke.sh", "loopback_listeners rest_health syncthing_ready",
                                      'syncthing_ready 10123; rc=$?; echo "listener=$REST_LISTENER $REST_DEVICE"; (exit "$rc")',
                                      {"cat /proc/net/tcp": [table, 0], request: [response, remote, stderr, transport]},
                                      "REST_LISTENER= REST_DEVICE=")
                self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)
                self.assertIn("listener=" + (f"0100007F:1F90 {device}" if status == 0 else " ") + "\n", result.stdout)
                self.assertNotIn("not-for-logs", result.stdout + result.stderr)


class LogSourceGuardTest(unittest.TestCase):
    CALLS = {
        "directly": "wait_until 2 w marked",
        "via not": "wait_until 2 w not marked",
        "quoted": 'wait_until 2 w "marked"',
        "through a subshell": "wait_until 2 w in_subshell",
        "nested": "wait_until 2 w nested",
        "nested through a subshell": "wait_until 2 w nested_subshell",
        "through a variable": 'f=marked; wait_until 2 w "$f"',
    }

    def test_a_wait_that_reaches_a_log_function_dies(self):
        for how, call in self.CALLS.items():
            with self.subTest(how=how):
                result = run_bash(f"""
marked() {{ log_source; return 1; }}
in_subshell() {{ local x; x="$(marked)"; return 1; }}
nested() {{ log_source; wait_until 2 inner true; }}
nested_subshell() {{ (wait_until 2 inner marked) || true; }}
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

    def test_transfer_progress_checks_share_the_log_guard(self):
        result = run_observer("instrumented-tests.sh", "checks_known progress_seen keeps_running",
                              "keeps_running background 123 marked", {},
                              "CHECKS_AHEAD=10\nchecks_in() { echo 3; }\nmarked() { log_source; return 0; }")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("DIE: the wait for", result.stdout)

    def test_other_harnesses_mark_reads_before_running_adb(self):
        for script, name in (("instrumented-tests.sh", "check_crashes"), ("instrumented-tests.sh", "read_crash_log"),
                             ("instrumented-tests.sh", "read_panic_log"), ("bundle-smoke.sh", "read_crash_log")):
            with self.subTest(script=script, name=name):
                result = run_observer(script, name, f"wait_until 2 w {name} 123", {},
                                      'adb() { [ -s "$OUT/log-source.mark" ] || touch "$OUT/unmarked"; return 1; }\n'
                                      'trap \'[ ! -e "$OUT/unmarked" ] || echo unmarked\' EXIT\n'
                                      'fail() { :; }\ncrash_interval_start() { :; }')
                self.assertIn("DIE: the wait for", result.stdout + result.stderr)
                self.assertNotIn("unmarked", result.stdout)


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

    def test_poll_and_adb_share_the_fractional_deadline(self):
        names = ("probe_read", "probe_eval", "probe_in", "same_process", "restriction_stop_in")
        defs = "\n".join(function("instrumented-tests.sh", name) for name in names)
        result = run_bash(defs + r"""
echo 1500000 >"$OUT/clock"
now_us() { cat "$OUT/clock"; }
sleep() { echo 3500000 >"$OUT/clock"; }
timeout() {
  shift 3
  echo "$1" >>"$OUT/limits"
  echo 1900000 >"$OUT/clock"
  shift
  "$@"
}
SECONDS=100
wait_until 2 restriction restriction_stop_in 123 0 || true
echo "limits=$(cat "$OUT/limits")"
echo "last=$WAIT_LAST"
""", {"FAKE": "offline"})
        self.assertIn("limits=2.000000\n", result.stdout)
        self.assertIn("device offline", result.stderr)
        self.assertNotIn("run out of time", result.stdout + result.stderr)


class PeerDeadlineTest(unittest.TestCase):
    def test_launcher_caps_curl_to_the_remaining_wait_budget(self):
        peer = function("e2e-emulator.sh", "peer")
        result = run_bash(peer + """
PEER_GUI=127.0.0.1:1 PEER_KEY=fake-key
curl() { printf '%s\n' "$3"; }
WAIT_DEADLINE=$(($(now_us) + 500000))
peer GET /rest/system/ping
""")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertGreater(float(result.stdout), 0)
        self.assertLessEqual(float(result.stdout), 0.5)

    def test_shared_wait_rejects_success_after_the_deadline(self):
        result = run_bash("""
slow_success() { sleep 0.25; return 0; }
WAIT_SCALE_US=100000 WAITS="$OUT/waits" wait_until 1 "late reply" slow_success
status=$?
cat "$OUT/waits"
exit "$status"
""")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(json.loads(result.stdout)["result"], "timeout")


class FrameTest(unittest.TestCase):
    def test_index_rejects_a_frame_cut_by_four_bytes(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "frame.raw"
            frame = struct.pack("<4I", 10, 4, 1, 1) + bytes((230, 0, 0, 255)) * 40
            for data, status in ((frame, 0), (frame[:-4], 1), (frame[:8], 1)):
                path.write_bytes(data)
                result = subprocess.run(["python3", "-I", DEV / "e2e-clip.py", "index", path],
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, status, result.stdout + result.stderr)
                if status == 0:
                    self.assertEqual(result.stdout.strip(), "0")

    def test_index_ignores_vlc_loading_cone(self):
        # A portrait screen with a letterboxed green picture and VLC's orange cone in the centre.
        width, height = 320, 640
        black, green, orange = bytes((0, 0, 0, 255)), bytes((0, 170, 0, 255)), bytes((255, 136, 0, 255))
        rows = []
        for y in range(height):
            row = green * width if 230 <= y < 410 else black * width
            if 285 <= y < 355:
                row = row[:125 * 4] + orange * 80 + row[205 * 4:]
            rows.append(row)
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "frame.raw"
            path.write_bytes(struct.pack("<4I", width, height, 1, 1) + b"".join(rows))
            result = subprocess.run(["python3", "-I", DEV / "e2e-clip.py", "index", path], capture_output=True, text=True)
            self.assertEqual((result.returncode, result.stdout.strip()), (0, "1"), result.stderr)

if __name__ == "__main__":
    unittest.main()
